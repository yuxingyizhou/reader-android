package top.yuxingyizhou.reader

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Credentials
import okhttp3.Request
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONArray
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class LocalSeries(private val db: LocalLibrary, private val direct: SeriesDirect, client: OkHttpClient.Builder = OkHttpClient.Builder()) {
    private val http = client.followRedirects(false).callTimeout(28,TimeUnit.SECONDS).build()
    data class FileInfo(val url: HttpUrl, val name: String, val directory: Boolean, val size: Long, val stamp: String?)
    fun root(address: String,path: String): HttpUrl {
        val raw=address.trim().let { if ("://" in it) it else "https://$it" }
        require('\\' !in raw && raw.substringAfter("://").split('/').none {
            it.replace("%2e",".",ignoreCase=true) in setOf(".","..")
        })
        val site=raw.toHttpUrl()
        require(site.isHttps && site.username.isEmpty() && site.password.isEmpty() &&
            site.query==null && site.fragment==null)
        val segments=site.pathSegments.filter(String::isNotEmpty)
        require(segments.isEmpty() || segments.first()=="dav")
        val pasted=segments.drop(1)
        val extra=path.trim().split('/').filter(String::isNotBlank)
        val parts=if(extra.take(pasted.size)==pasted)extra else pasted+extra
        return site.newBuilder().encodedPath("/dav/").apply {
            parts.forEach {
                require(it!=".." && it!="." && '/' !in it && '\\' !in it && it.none(Char::isISOControl))
                addPathSegment(it)
            }
            addPathSegment("")
        }.build()
    }

    fun endpoint(item: JSONObject): HttpUrl =
        (db.get("_dav:"+item.getString("id"))?.getString("base") ?: item.getString("base")).toHttpUrl()

    fun folder(base: HttpUrl)="/"+base.pathSegments.drop(1).filter(String::isNotEmpty).joinToString("/")

    fun parseListing(base: HttpUrl, xml: String): List<FileInfo> {
        val doc = Jsoup.parse(xml,"",Parser.xmlParser())
        fun org.jsoup.nodes.Element.tag(name: String) = getAllElements().firstOrNull {
            it.tagName().substringAfterLast(':').equals(name,true)
        }
        if (doc.tag("multistatus")==null) throw IOException("请确认地址和 WebDAV 读取权限")
        val prefix = base.pathSegments.dropLastWhile { it.isEmpty() }
        return doc.getAllElements().filter { it.tagName().substringAfterLast(':')=="response" }.mapNotNull { row ->
            val href = row.tag("href")?.text() ?: return@mapNotNull null
            val child = base.resolve(href) ?: return@mapNotNull null
            val segments = child.pathSegments.dropLastWhile { it.isEmpty() }
            if (segments.size!=prefix.size+1 || segments.dropLast(1)!=prefix ||
                child.host!=base.host || child.port!=base.port || child.scheme!=base.scheme) return@mapNotNull null
            val name = segments.last()
            if (name.startsWith('.') || '/' in name || '\\' in name) return@mapNotNull null
            val dir = row.tag("collection")!=null
            val url = base.newBuilder().addPathSegment(name).apply { if (dir) addPathSegment("") }.build()
            FileInfo(url,name,dir,row.tag("getcontentlength")?.text()?.toLongOrNull() ?: 0,
                row.tag("getetag")?.text()?.ifBlank { null } ?: row.tag("getlastmodified")?.text())
        }
    }

    private fun listing(url: HttpUrl, login: String): List<FileInfo> {
        val req = Request.Builder().url(url).header("Authorization",login).header("Depth","1")
            .method("PROPFIND",ByteArray(0).toRequestBody()).build()
        return http.newCall(req).execute().use {
            if (it.code==401 || it.code==403) throw IOException("请检查 OpenList 账号、密码及 WebDAV 读取权限")
            if (it.code==404) throw IOException("目录不存在，请从根目录选择专栏")
            parseListing(url,limitedText(it))
        }
    }

    private fun credentials(user: String,password: String): String {
        require(user.isNotBlank() && ':' !in user && user.length<=120 && password.isNotBlank() && password.length<=400)
        return Credentials.basic(user.trim(),password,Charsets.UTF_8)
    }

    fun folders(base: HttpUrl,user: String,password: String): List<String> =
        listing(base,credentials(user,password)).filter { it.directory }.map { it.name }.distinct().sorted()

    fun scan(base: HttpUrl, user: String? = null, password: String? = null, reconnect: String? = null) {
        val login = if (user!=null) credentials(user,checkNotNull(password))
            else direct.authorization(SeriesSource(base,null))
        val first = listing(base,login)
        val files = first.filterNot { it.directory }.toMutableList()
        val queue = java.util.ArrayDeque(first.filter { it.directory })
        var count = 0
        while (queue.isNotEmpty()) {
            if (++count>64) throw IOException("子目录过多，请选择单个专栏的目录")
            for (item in listing(queue.removeFirst().url,login)) if (item.directory) queue.add(item) else files.add(item)
        }
        val entries = pair(files)
        if (entries.length()==0) throw IOException("未找到 PDF 或音频，请检查专栏路径")
        if (user!=null) direct.saveCredential(SeriesSource(base,null),user.trim(),checkNotNull(password))
        val id = reconnect ?: digest(base.toString())
        if (reconnect!=null) {
            val item=db.get("catalog:$id") ?: throw IOException("专栏已变更，请重新选择")
            val suffixes=files.map { it.url.pathSegments.drop(base.pathSegments.size-1) }.toSet()
            val original=item.getString("base").toHttpUrl()
            require(item.getJSONArray("files").objects().any { row ->
                listOf("audio","pdf").any { kind ->
                    row.optJSONObject(kind)?.getString("url")?.toHttpUrl()?.pathSegments?.drop(original.pathSegments.size-1) in suffixes
                }
            }) { "目录与专栏不匹配，请重新选择" }
            db.put("_dav:$id",JSONObject().put("base",base.toString()))
            return
        }
        if(db.owner!=DEVICE && db.get("catalog:$id")!=null)return
        db.save("catalog:$id",JSONObject().put("id",id).put("base",base.toString()).put("title",
            base.pathSegments.lastOrNull { it.isNotBlank() && it!="dav" } ?: base.host).put("files",entries))
    }

    fun pair(files: List<FileInfo>): JSONArray {
        val entries = JSONArray()
        val rows = mutableListOf<JSONObject>()
        val number = Regex("""(?:^|[^0-9])(\d{1,3})(?!\d)""")
        val selected = files.filter { it.size>0 && it.name.substringAfterLast('.').lowercase() in listOf("pdf","mp3","m4a","aac","ogg","flac","wav") }
        val counts = selected.groupingBy { (it.name.endsWith(".pdf",true)) to number.find(it.name)?.groupValues?.get(1)?.toInt() }.eachCount()
        for (item in selected.sortedBy { it.url.toString() }) {
            val pdf = item.name.endsWith(".pdf",true)
            val field = if (pdf) "pdf" else "audio"
            val title = item.name.substringBeforeLast('.').trim()
            val n = number.find(title)?.groupValues?.get(1)?.toInt()
            val row = rows.firstOrNull { !it.has(field) && (it.getString("title")==title ||
                n!=null && it.optInt("number",-1)==n && counts[true to n]==1 && counts[false to n]==1) }
                ?: JSONObject().put("title",title).put("number",n).also { rows.add(it) }
            row.put(field, JSONObject().put("url",item.url.toString()).put("bytes",item.size).put("stamp",item.stamp))
        }
        rows.sortedWith(compareBy({ it.optInt("number",Int.MAX_VALUE) },{ it.getString("title") })).forEach { entries.put(it) }
        return entries
    }

    fun catalogs() = db.list("catalog:")
    fun list(force: Boolean): SeriesIndex {
        val problems = mutableListOf<String>()
        if (force) db.schedule(true)
        if (force && db.owner==DEVICE) for (item in catalogs()) try { scan(item.getString("base").toHttpUrl()) }
            catch (_: Exception) { problems.add(item.getString("title")) }
        val items = catalogs().map { item ->
            val detail = detail(item.getString("id"))
            SeriesSummary(detail.id,detail.title,"",detail.chapters.size,detail.chapters.count { c -> c.available.all { it.progress.complete } })
        }
        return SeriesIndex(items,if (problems.isEmpty()) null else "刷新失败，保留本机目录 · " + problems.joinToString())
    }

    fun detail(id: String): SeriesDetail {
        val item = db.get("catalog:" + validateSeriesId(id)) ?: throw IOException("未找到专栏")
        val original=item.getString("base").toHttpUrl()
        val target=endpoint(item)
        val chapters = item.getJSONArray("files").objects().map { row ->
            val chapter = digest(id + (row.optJSONObject("pdf") ?: row.getJSONObject("audio")).getString("url"))
            fun asset(kind: SeriesKind): SeriesAsset? {
                val file = row.optJSONObject(kind.wire) ?: return null
                val canonical=file.getString("url")
                val source=canonical.toHttpUrl()
                require(source.host==original.host && source.port==original.port && source.scheme==original.scheme &&
                    source.encodedPath.startsWith(original.encodedPath))
                val url=target.newBuilder().encodedPath(target.encodedPath+source.encodedPath.removePrefix(original.encodedPath)).build()
                val stamp = file.stringOrNull("stamp")
                val p = db.get(kind.wire + ":" + digest(canonical))
                val progress = SeriesProgress(p?.optDouble("position",0.0) ?: 0.0,p?.optBoolean("complete") ?: false,0,
                    p?.optDouble("pageOffset")?.takeIf { it in 0.0..1.0 })
                return SeriesAsset(chapter,kind,file.getLong("bytes"),true,progress,SeriesSource(url,stamp,localDav=true,progressUrl=canonical),
                    digest("$stamp:" + file.getLong("bytes")).take(15).toLong(16))
            }
            SeriesChapter(chapter,row.getString("title"),row.optInt("number",-1).takeIf { it>=0 },
                asset(SeriesKind.PDF),asset(SeriesKind.AUDIO))
        }
        return SeriesDetail(id,item.getString("title"),"",chapters)
    }
    fun save(asset: SeriesAsset,value: SeriesProgress): SeriesProgress {
        db.save(asset.kind.wire + ":" + digest(checkNotNull(asset.direct).progressUrl),JSONObject()
            .put("position",value.position).put("complete",value.complete).put("pageOffset",value.pageOffset))
        return value
    }
}
