package top.yuxingyizhou.reader

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.jsoup.nodes.Element
import java.io.IOException
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

internal fun limitedText(response: okhttp3.Response): String {
    if (!response.isSuccessful) throw IOException("来源返回 HTTP " + response.code)
    val body = response.body ?: throw IOException("内容为空")
    if (body.source().request(6L * 1024 * 1024 + 1)) throw IOException("来源内容超过 6 MB")
    return body.string()
}

internal class LocalRss(private val db: LocalLibrary, transport: OkHttpClient.Builder = OkHttpClient.Builder()) {
    private val client = transport.connectTimeout(12,TimeUnit.SECONDS)
        .readTimeout(30,TimeUnit.SECONDS).callTimeout(45,TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()

    private fun fetch(address: String, discover: Boolean): Pair<String,String> {
        var target=address.toHttpUrl()
        var canDiscover=discover
        repeat(6) {
            require(target.isHttps && webAddress(target.toString())!=null)
            val request=Request.Builder().url(target)
                .header("User-Agent","Mozilla/5.0 (Android) Reader/0.8").build()
            client.newCall(request).execute().use { res ->
                when {
                    res.isRedirect -> {
                        val redirect = res.header("Location")?.let(target::resolve) ?: throw IOException("跳转地址为空")
                        target=redirect.newBuilder().scheme("https").apply {
                            if (!redirect.isHttps && redirect.port==80) port(443)
                        }.build()
                    }
                    canDiscover && res.code==404 -> {
                        canDiscover=false
                        val home=target.newBuilder().encodedPath("/").query(null).fragment(null).build()
                        val (html,base)=fetch(home.toString(),false)
                        val link=Jsoup.parse(html,base).select("link[rel=alternate][href]")
                            .firstOrNull { it.attr("type") in setOf("application/rss+xml","application/atom+xml") }
                            ?.absUrl("href")?.toHttpUrl()
                        if (link==null || link.host!=target.host || link==target) throw IOException("来源返回 HTTP 404")
                        target=link
                    }
                    else -> return limitedText(res) to target.toString()
                }
            }
        }
        throw IOException("来源跳转次数过多")
    }
    fun syncAccount() = db.schedule(true)
    fun sources() = db.list("source:").map {
        RssSource(it.getString("id"),it.getString("title"),it.getString("url"),it.stringOrNull("group"),it.optBoolean("paused"))
    }
    fun store(s: RssSource): RssSource {
        db.save("source:" + s.id, (db.get("source:"+s.id) ?: JSONObject()).put("paused",s.paused).put("title",s.title).put("id",s.id).put("url",s.url).put("group",s.group))
        return s
    }
    fun add(feed: RssPage) = store(RssSource(digest(feed.url),feed.title,feed.url,null,false))

    fun parse(xml: String, url: String): RssPage {
        val document = Jsoup.parse(xml,url,Parser.xmlParser())
        val channel = document.selectFirst("channel, feed") ?: throw IOException("未找到 RSS 或 Atom 频道")
        fun Element.field(vararg names: String) = children().firstOrNull { it.tagName() in names }
        fun Element.content() = if (childrenSize()>0) html() else wholeText().trim()
        val articles = document.select("item, entry").take(150).mapNotNull { item ->
            val link = item.children().firstOrNull { it.tagName()=="link" && it.attr("rel") in listOf("", "alternate") }
            val href = link?.let { it.attr("href").ifBlank { it.text() } }.orEmpty()
            val address = if (href.isBlank()) "" else webAddress(org.jsoup.internal.StringUtil.resolve(url,href)).orEmpty()
            val title = item.field("title")?.text().orEmpty()
            val id = item.field("guid","id")?.text().orEmpty().ifBlank { address.ifBlank { title } }
            if (id.isBlank()) return@mapNotNull null
            val date = item.field("pubDate","published","updated","dc:date")?.text().orEmpty()
            val stamp = runCatching { Instant.parse(date) }.getOrNull() ?:
                runCatching { ZonedDateTime.parse(date.trim().replace(Regex(" UT$")," GMT"), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
            val body = item.field("content:encoded","content")?.content().orEmpty()
                .ifBlank { item.field("description","summary")?.content().orEmpty() }
            val cover = item.children().firstOrNull { it.tagName()=="media:thumbnail" ||
                (it.tagName() in setOf("enclosure","media:content") &&
                    (it.attr("type").startsWith("image/") || it.attr("medium")=="image")) }
                ?.absUrl("url")?.let(::webAddress)?.takeIf { it.startsWith("https://") }
            val summary = Jsoup.parseBodyFragment(body.take(3000)).text().take(220)
            RssArticle(digest(id),title.ifBlank { summary.take(50).ifBlank { "无标题" } },address,stamp?.toString(),
                summary,body.takeIf { it.isNotBlank() }?.let { RssBody(true,it.take(180000),it.length>180000) },cover,id)
        }.distinctBy { it.id }
        return RssPage(channel.field("title")?.text().orEmpty().ifBlank { url },url,
            channel.field("description","subtitle")?.text().orEmpty(),articles,null,false)
    }

    fun due(source: RssSource): Boolean {
        val stamp = db.get("feed:" + source.id)?.optLong("time") ?: return false
        return System.currentTimeMillis()-stamp > 1800000
    }

    fun feed(url: String, refresh: Boolean, cursor: RssCursor?): RssPage {
        val id = digest(url)
        val cached = db.get("feed:$id")
        var stale = false
        if (cursor==null && (refresh || cached==null)) {
            try {
                require(webAddress(url)?.startsWith("https://")==true)
                val (xml,base)=fetch(url,true)
                val page=parse(xml,base)
                db.atomic {
                    page.articles.asReversed().forEach { article ->
                        val key="entry:$id:" + article.id
                        if(db.raw("_removed:"+key)!=null) return@forEach
                        val old=db.get(key)
                        if (old?.stringOrNull("expandedFrom")!=digest(article.body?.value.orEmpty()+article.url))
                            if (old==null || decodeArticle(old)!=article) {
                                val next=article.json()
                                if (old!=null && betterBody(old,next)) next.put("content",old.getJSONObject("content"))
                                if (old==null || decodeArticle(old)!=decodeArticle(next)) db.save(key,next)
                            }
                    }
                    db.put("feed:$id",JSONObject().put("time",System.currentTimeMillis()).put("title",page.title))
                }
            } catch (e: Exception) {
                if (cached==null) throw e
                stale = true
            }
        }
        val start = cursor?.sequence?.toInt() ?: 0
        var supplemented=false
        val articles = db.readableDatabase.rawQuery("SELECT v FROM records WHERE k LIKE ? ORDER BY rowid DESC LIMIT 41 OFFSET ?",
            arrayOf("entry:$id:%",start.toString())).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val row=JSONObject(rows.getString(0))
                    if (size<40 && row.has("fromDevice") && !row.optBoolean("fromDevice")) supplemented=true
                    add(decodeArticle(row).copy(body=null))
                }
            }
        }
        return RssPage(db.get("feed:$id")?.optString("title") ?: url,url,"",articles.take(40),
            if (articles.size>40) RssCursor(Long.MIN_VALUE,(start+40).toLong()) else null,stale,supplemented)
    }

    fun detail(ref: RssEntry): RssEntry {
        val full = db.get("entry:" + ref.key) ?: db.get("star:" + ref.key)?.getJSONObject("article")
        return ref.copy(article=full?.let(::decodeArticle) ?: ref.article,mark=mark(ref))
    }
    // Only expand short entries on explicit open. Offline, keep the cached text.
    fun open(ref: RssEntry): RssEntry {
        val current=detail(ref)
        val a=current.article
        if (a.url.isEmpty() || (a.body?.value?.length ?: 0)>1200 || a.summary.length>=220 &&
            (a.body?.value?.length ?: 0)>800) return current
        val key="entry:"+ref.key
        val record=db.get(key) ?: return current
        if (record.has("expandedFrom")) return current
        val site=db.get("source:"+ref.sourceId)?.stringOrNull("url")?.toHttpUrl() ?: return current
        val target=a.url.toHttpUrl()
        if (site.host.removePrefix("www.")!=target.host.removePrefix("www.")) return current
        val (html,base)=try { fetch(a.url.replaceFirst(Regex("^http://"),"https://"),false) }
            catch (_:IOException) { return current }
        val doc=Jsoup.parse(html,base)
        doc.select("script,style,form,nav,aside,footer,iframe,button,.comments,.share,.sidebar,noscript").remove()
        val main=doc.selectFirst("article,main,[role=main],.post-content,.entry-content,#content") ?: doc.body()
        if (main.text().length < maxOf(100,a.summary.length+60)) return current
        val content=main.html()
        val expanded=a.copy(body=RssBody(true,content.take(180000),content.length>180000))
        val signature=digest(a.body?.value.orEmpty()+a.url)
        db.atomic {
            val latest=db.get(key)?.let(::decodeArticle)
            if (latest==a) db.save(key,expanded.json().put("expandedFrom",signature))
            val star=db.get("star:"+ref.key)
            if (star!=null) db.put("star:"+ref.key,star.put("article",expanded.json()))
        }
        return current.copy(article=expanded)
    }
    private fun markKey(ref: RssEntry) = "rss:" + digest(ref.key)
    fun mark(ref: RssEntry): RssMark = db.get(markKey(ref))?.let {
        RssMark(it.optBoolean("read"),it.optBoolean("starred"))
    } ?: RssMark()
    fun change(ref: RssEntry, opened: Boolean, starred: Boolean?): RssMark {
        val old = mark(ref)
        val next = RssMark(old.read || opened, starred ?: old.starred)
        if (next!=old) db.atomic {
            db.save(markKey(ref),JSONObject().put("read",next.read).put("starred",next.starred).put("entry","entry:"+ref.key))
            if (next.starred) db.put("star:" + ref.key,JSONObject().put("source",ref.sourceId)
                .put("title",ref.sourceTitle).put("article",detail(ref).article.json()))
            else db.remove("star:" + ref.key)
        }
        return next
    }
    fun saved(page: Int): Pair<List<RssEntry>,Boolean> {
        val saved = mutableListOf<RssEntry>()
        val keys = db.readableDatabase.rawQuery("SELECT k FROM records WHERE k LIKE 'rss:%' AND v LIKE '%\"starred\":true%'",null)
            .use { buildSet { while(it.moveToNext()) add(it.getString(0)) } }
        if (keys.isEmpty()) return emptyList<RssEntry>() to false
        db.readableDatabase.rawQuery("SELECT v FROM records WHERE k LIKE 'star:%' ORDER BY rowid DESC",null).use {
            while(it.moveToNext()) {
                val row=JSONObject(it.getString(0))
                if(db.get("source:"+row.getString("source"))==null)continue
                saved.add(RssEntry(row.getString("source"),row.getString("title"),decodeArticle(row.getJSONObject("article")).copy(body=null)))
            }
        }
        val known = saved.map { markKey(it) }.toSet()
        if (!known.containsAll(keys)) for (s in sources()) {
            db.readableDatabase.rawQuery("SELECT k,v FROM records WHERE k LIKE ?", arrayOf("entry:"+s.id+":%")).use {
                while(it.moveToNext()) {
                    val k = "rss:" + digest(it.getString(0).removePrefix("entry:"))
                    if (k in keys && k !in known) saved.add(RssEntry(s.id,s.title,decodeArticle(JSONObject(it.getString(1))).copy(body=null)))
                }
            }
        }
        val live=sources().map { it.id }.toSet()
        val matches=saved.filter { it.sourceId in live && markKey(it) in keys }
        return matches.drop((page-1)*40).take(40).map { it.copy(mark=mark(it)) } to (matches.size>page*40)
    }

    fun opml(text: String, groups: Boolean, apply: Boolean): RssOpmlPreview {
        val doc = Jsoup.parse(text,"",Parser.xmlParser())
        if (doc.selectFirst("opml > body")==null) throw IOException("无效的 OPML")
        val seen = sources().map { it.url }.toMutableSet()
        var invalid = 0
        var skipped = 0
        val items = doc.select("outline[xmlUrl]").mapNotNull { node ->
            val url = webAddress(node.attr("xmlUrl").trim())?.replaceFirst(Regex("^http://"),"https://")
            if (url==null || !url.startsWith("https://")) { invalid++; return@mapNotNull null }
            if (!seen.add(url)) { skipped++; return@mapNotNull null }
            val group = node.parent()?.takeIf { groups && it.tagName()=="outline" }?.attr("text")?.ifBlank { null }
            RssSource(digest(url),node.attr("text").ifBlank { node.attr("title").ifBlank { url } },url,group,false)
        }
        if (apply) db.atomic { items.forEach { store(it) } }
        return RssOpmlPreview(items.size,skipped,invalid,items.mapNotNull { it.group }.distinct().size,items.take(5).map { it.title })
    }
    fun export(): String {
        val out = java.io.StringWriter()
        val xml = android.util.Xml.newSerializer()
        xml.setOutput(out)
        xml.startDocument("UTF-8",true)
        xml.startTag(null,"opml").attribute(null,"version","2.0").startTag(null,"body")
        for ((group,items) in sources().groupBy { it.group }) {
            if (group!=null) xml.startTag(null,"outline").attribute(null,"text",group)
            for (item in items) xml.startTag(null,"outline").attribute(null,"text",item.title)
                .attribute(null,"type","rss").attribute(null,"xmlUrl",item.url).endTag(null,"outline")
            if (group!=null) xml.endTag(null,"outline")
        }
        xml.endTag(null,"body").endTag(null,"opml").endDocument()
        return out.toString()
    }
}
