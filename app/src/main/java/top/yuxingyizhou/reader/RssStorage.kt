package top.yuxingyizhou.reader

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal fun packArticle(key: String, value: JSONObject): String {
    if (!key.startsWith("entry:") && !key.startsWith("star:")) return value.toString()
    val row = JSONObject(value.toString()).put("_cachedAt", System.currentTimeMillis())
    val article = row.optJSONObject("article") ?: row
    val bytes = article.optJSONObject("content")?.toString()?.toByteArray() ?: return row.toString()
    if (bytes.size < 256) return row.toString()
    val output = ByteArrayOutputStream()
    GZIPOutputStream(output).use { it.write(bytes) }
    val packed = Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
    if (packed.length + 16 < bytes.size) {
        article.remove("content")
        article.put("_gzip", packed)
    }
    return row.toString()
}

internal fun unpackArticle(row: JSONObject): JSONObject {
    row.remove("_cachedAt")
    val article = row.optJSONObject("article") ?: row
    val packed = article.remove("_gzip") as? String ?: return row
    val bytes = Base64.decode(packed, Base64.NO_WRAP)
    val body = GZIPInputStream(bytes.inputStream()).bufferedReader().use { it.readText() }
    article.put("content", JSONObject(body))
    return row
}

internal fun betterBody(candidate: JSONObject, current: JSONObject): Boolean {
    val a = candidate.optJSONObject("content") ?: return false
    val b = current.optJSONObject("content") ?: return true
    val length = a.optString("value").length
    val old = b.optString("value").length
    if (a.optBoolean("truncated") != b.optBoolean("truncated") && minOf(length, old) > 1200)
        return !a.optBoolean("truncated")
    return length > old
}

internal data class CacheStats(val total: Int, val pending: Int, val stars: Int, val bytes: Long)

internal fun LocalLibrary.cacheStats(): CacheStats {
    val db = readableDatabase
    val stars = db.rawQuery("""SELECT count(*) FROM records WHERE k LIKE 'rss:%' AND v LIKE '%"starred":true%'""", null)
        .use { it.moveToFirst(); it.getInt(0) }
    return db.rawQuery("""SELECT sum(k LIKE 'entry:%'),sum(k LIKE 'entry:%' AND (dirty=1 OR remote IS NOT NULL)),
        sum(length(CAST(v AS BLOB))) FROM records WHERE k LIKE 'entry:%' OR k LIKE 'star:%'""", null)
        .use { it.moveToFirst(); CacheStats(it.getInt(0), it.getInt(1), stars, it.getLong(2)) }
}

internal fun LocalLibrary.maintainCache(clear: Boolean = false): Int {
    val db = writableDatabase
    val cutoff = System.currentTimeMillis() - 90L * 86400000
    var last = 0L
    var removed = 0
    while (true) {
        val batch = db.rawQuery("""SELECT rowid,k,v FROM records WHERE rowid>? AND
            (k LIKE 'entry:%' OR k LIKE 'star:%') ORDER BY rowid LIMIT 16""", arrayOf(last.toString())).use {
            buildList { while (it.moveToNext()) add(Triple(it.getLong(0),it.getString(1),it.getString(2))) }
        }
        if (batch.isEmpty()) break
        for ((id,key,text) in batch) {
            last = id
            val row = runCatching { JSONObject(text) }.getOrNull() ?: continue
            if (!row.has("_cachedAt") && !clear) {
                db.execSQL("UPDATE records SET v=? WHERE k=? AND v=?", arrayOf(packArticle(key,row),key,text))
                continue
            }
            if (owner == DEVICE || !key.startsWith("entry:") || (!clear && row.optLong("_cachedAt") >= cutoff)) continue
            val suffix = key.removePrefix("entry:")
            val mark = "rss:" + digest(suffix)
            atomic {
                val state = get(mark)
                if (state?.optBoolean("starred") == true || (state == null && raw("star:"+suffix) != null)) return@atomic
                val deleted = db.delete("records", """k=? AND dirty=0 AND rev>0 AND remote IS NULL AND v=?
                    AND NOT EXISTS (SELECT 1 FROM records WHERE k=? AND (dirty=1 OR remote IS NOT NULL))""",
                    arrayOf(key,text,mark))
                if (deleted > 0) remove("star:"+suffix)
                removed += deleted
            }
        }
    }
    if (removed > 0) changes.value++
    return removed
}
