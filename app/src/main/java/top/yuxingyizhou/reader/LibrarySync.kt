package top.yuxingyizhou.reader

import org.json.JSONArray
import org.json.JSONObject

// Keep revisions and the pull cursor in the same transaction as incoming documents.
internal fun LocalLibrary.syncLibrary(api:ReaderApi):Int {
    val sql=writableDatabase
    var state=raw("_library")
    val restore=raw("_restoreArticles")?.optString("id")
    if(restore!=null || state?.optBoolean("rssCleanup")!=true) state?.put("cursor",0)
    val known=JSONObject()
    sql.rawQuery("SELECT k,rev,dirty FROM records WHERE k LIKE 'source:%' OR k LIKE 'catalog:%'",null).use {
        while(it.moveToNext()) known.put(it.getString(0),if(it.getInt(2)==0)it.getLong(1) else -1L)
    }
    val request=JSONObject().put("directory",known).put("cursor",0).put("updates",JSONArray())
    val members=(api.json("/api/local/library",request) as JSONObject).getJSONArray("members").objects()
    val live=members.mapTo(mutableSetOf()){it.getString("key")}
    var refreshed=false
    atomic {
        for(key in known.keys()) {
            if(key in live || raw("_new:"+key)!=null)continue
            val record=get(key) ?: continue
            put("_held:"+key,record)
            remove(key)
            refreshed=true
        }
        for(item in members){
            val key=item.getString("key")
            val value=item.optJSONObject("value") ?: continue
            val rev=item.getLong("rev")
            val old=sql.rawQuery("SELECT rev,v,dirty FROM records WHERE k=?",arrayOf(key)).use {
                if(it.moveToFirst()) Triple(it.getLong(0),it.getString(1),it.getInt(2)==1) else null
            }
            if(old!=null && old.first>=rev)continue
            if(old?.third==true)put("_held:"+key,JSONObject(old.second))
            if(key.startsWith("source:") && !value.optBoolean("deleted") && !value.optBoolean("paused") &&
                (old==null || JSONObject(old.second).optBoolean("paused") || JSONObject(old.second).optBoolean("deleted"))){
                put("feed:"+value.getString("id"),JSONObject().put("title",value.getString("title")).put("time",0))
                if(api.local===this)refreshSource(value.getString("url"))
            }
            remove("_new:"+key)
            sql.execSQL("INSERT OR REPLACE INTO records(k,v,rev) VALUES(?,?,?)",arrayOf(key,value.toString(),rev))
            refreshed=true
        }
    }
    if(refreshed)changes.value++
    val retried=mutableSetOf<String>()
    val keys=sql.rawQuery("""SELECT k FROM records WHERE dirty=1 AND remote IS NULL
        ORDER BY CASE WHEN k LIKE 'source:%' OR k LIKE 'catalog:%' THEN 0 WHEN k LIKE 'entry:%' THEN 1 ELSE 2 END,rowid""",null)
        .use { buildList { while(it.moveToNext()) add(it.getString(0)) } }.toMutableList()
    val activeMedia by lazy {
        buildSet<String> {
            for(catalog in list("catalog:")) for(row in catalog.getJSONArray("files").objects())
                for(kind in listOf("pdf","audio")) row.optJSONObject(kind)?.let {
                    add(kind+":"+digest(it.getString("url")))
                }
        }
    }
    var i=0
    var blocked=0
    val downloads=mutableSetOf<String>()
    do {
        val sent=mutableMapOf<String,String>()
        val updates=JSONArray()
        var size=0
        while(i<keys.size && updates.length()<64){
            val key=keys[i]
            if((key.startsWith("audio:") || key.startsWith("pdf:")) && key !in activeMedia){i++;continue}
            val row=sql.rawQuery("SELECT rev,v FROM records WHERE k=? AND dirty=1 AND remote IS NULL",arrayOf(key))
                .use { if(it.moveToFirst()) it.getLong(0) to it.getString(1) else null }
            if(row==null){i++;continue}
            val value=JSONObject(row.second)
            if(key.startsWith("entry:")) unpackArticle(value)
            val bytes=value.toString().toByteArray().size
            if(bytes>1500000){blocked++;i++;continue}
            if(size+bytes>1550000)break
            i++
            size+=bytes
            val entry=if(key.startsWith("rss:"))value.stringOrNull("entry") else null
            if(key.startsWith("entry:") && get("source:"+key.split(':')[1])==null ||
                entry!=null && get("source:"+entry.split(':').getOrNull(1))==null)continue
            val item=JSONObject().put("key",key).put("rev",row.first).put("value",value)
            sent[key]=row.second
            updates.put(item)
        }
        val reply=api.json("/api/local/library",JSONObject().put("updates",updates).put("accountFirst",true).put("rssCleanup",true)
            .put("subscriptions",state?.optString("subscriptions")).put("cursor",state?.optLong("cursor")?:0L).put("archive",state?.optLong("archive")?:0L)) as JSONObject
        blocked+=reply.getJSONArray("blocked").length()
        var changed=false
        atomic {
            for(item in reply.getJSONArray("results").objects()+reply.getJSONArray("changes").objects()){
                val key=item.getString("key")
                val rev=item.getLong("rev")
                val value=item.getJSONObject("value")
                val v=packArticle(key,value)
                val old=sql.rawQuery("SELECT rev,v,dirty FROM records WHERE k=?",arrayOf(key)).use {
                    if(it.moveToFirst()) Triple(it.getLong(0),it.getString(1),it.getInt(2)==1) else null
                }
                if(old!=null && old.first>=rev)continue
                if(key.startsWith("entry:") && value.optBoolean("deleted")){
                    val suffix=key.removePrefix("entry:")
                    val mark="rss:"+digest(suffix)
                    val pending=sql.rawQuery("SELECT 1 FROM records WHERE k IN (?,?) AND (dirty=1 OR remote IS NOT NULL)",
                        arrayOf(key,mark)).use { it.moveToFirst() }
                    put("_removed:"+key,JSONObject().put("rev",rev))
                    if(pending || get(mark)?.optBoolean("starred")==true){
                        sql.execSQL("UPDATE records SET remote=?,rev=? WHERE k=?",arrayOf(value.toString(),rev,key))
                    }else{
                        remove(key)
                        remove("star:"+suffix)
                    }
                    changed=true
                    continue
                }
                val directory=key.startsWith("source:") || key.startsWith("catalog:")
                if(directory)remove("_new:"+key)
                if(value.optBoolean("deleted") || (directory && !item.optBoolean("accepted") && old?.third==true)){
                    if(old?.third==true)put("_held:"+key,JSONObject(old.second))
                    sql.execSQL("INSERT OR REPLACE INTO records(k,v,rev) VALUES(?,?,?)",arrayOf(key,v,rev))
                    changed=true
                }else if(key.startsWith("entry:")){
                    val current=old?.let { unpackArticle(JSONObject(it.second)) }
                    val edited=old?.third==true && sent[key]!=old.second
                    val keep=current!=null && betterBody(current,value)
                    val retry=edited || keep
                    val merged=if(edited && current!=null) current else value
                    if(keep) merged.put("content",current!!.getJSONObject("content"))
                    else if(edited && value.has("content")) merged.put("content",value.getJSONObject("content"))
                    if(current?.has("expandedFrom")==true && !betterBody(value,current))
                        merged.put("expandedFrom",current.getString("expandedFrom"))
                    val stored=packArticle(key,merged)
                    if(old==null) sql.execSQL("INSERT INTO records(k,v,rev) VALUES(?,?,?)",arrayOf(key,stored,rev))
                    else sql.execSQL("UPDATE records SET v=?,rev=?,dirty=? WHERE k=?",
                        arrayOf(stored,rev,if(retry)1 else 0,key))
                    if(retry && retried.add(key)) keys.add(key)
                    else if(retry) blocked++
                    changed=true
                }else if(item.optBoolean("accepted")){
                    sql.execSQL("UPDATE records SET rev=?,dirty=CASE WHEN v=? THEN 0 ELSE 1 END WHERE k=?",arrayOf(rev,sent.getValue(key),key))
                }else if(old?.third==true && old.second!=v){
                    sql.execSQL("UPDATE records SET rev=?,remote=? WHERE k=?",arrayOf(rev,v,key))
                }else{
                    if(key.startsWith("source:") && (old==null || JSONObject(old.second).optBoolean("deleted")) && !value.optBoolean("paused")){
                        downloads.add(value.getString("url"))
                        put("feed:"+value.getString("id"),JSONObject().put("title",value.getString("title")).put("time",0))
                    }
                    sql.execSQL("INSERT OR REPLACE INTO records(k,v,rev) VALUES(?,?,?)",arrayOf(key,v,rev))
                    changed=true
                }
            }
            state=JSONObject().put("rssCleanup",true).put("subscriptions",reply.getString("subscriptions")).put("cursor",reply.getLong("cursor")).put("archive",reply.getLong("archive"))
            put("_library",checkNotNull(state))
        }
        if(changed)changes.value++
    }while(reply.getBoolean("more") || i<keys.size)
    if(restore!=null && raw("_restoreArticles")?.optString("id")==restore) remove("_restoreArticles")
    conflicts.value=sql.rawQuery("SELECT count(*) FROM records WHERE remote IS NOT NULL",null).use { it.moveToFirst();it.getInt(0) }
    if(api.local===this)downloads.forEach(::refreshSource)
    return blocked
}
