package top.yuxingyizhou.reader

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

internal data class RssSource(val id: String, val title: String, val url: String?, val group: String?, val paused: Boolean)
internal data class RssCursor(val date: Long, val sequence: Long)
internal data class RssBody(val html: Boolean, val value: String, val truncated: Boolean)
internal data class RssMark(val read: Boolean = false, val starred: Boolean = false)
internal data class RssArticle(val id: String, val title: String, val url: String, val publishedAt: String?,
                               val summary: String, val body: RssBody?, val image: String?, val guid: String? = null) {
    // Reader's RSS archive uses this value for articles with no usable publication date.
    val timestamp = publishedAt?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: -8640000000000001L

    fun json(): JSONObject = JSONObject().put("id", id).put("guid",guid).put("title", title).put("url", url)
        .put("publishedAt", publishedAt ?: JSONObject.NULL).put("summary", summary)
        .apply {
            body?.let {
                put("content", JSONObject().put("format", if (it.html) "html" else "text")
                    .put("value", it.value).put("truncated", it.truncated))
            }
            image?.let { put("imageUrl", it) }
        }
}

internal data class RssEntry(val sourceId: String, val sourceTitle: String, val article: RssArticle,
                             val mark: RssMark = RssMark(), val archived: Boolean = false) {
    val key get() = sourceId + ":" + article.id
}

internal data class RssPage(val title: String, val url: String, val description: String,
                            val articles: List<RssArticle>, val next: RssCursor?, val stale: Boolean, val supplemented: Boolean = false)
internal data class RssOpmlPreview(val valid: Int, val skipped: Int, val invalid: Int, val groups: Int, val examples: List<String>)
internal data class RssImportResult(val added: Int, val skipped: Int, val invalid: Int)
internal const val OPML_LIMIT = 1024 * 1024

internal fun webAddress(value: String?): String? {
    val url = value?.toHttpUrlOrNull() ?: return null
    return url.takeIf { it.username.isEmpty() && it.password.isEmpty() }?.toString()
}

internal class RssApi(private val api: ReaderApi) {
    val local get() = api.local?.rss
    fun sources(): List<RssSource> {
        local?.let { return it.sources() }
        val found = linkedMapOf<String, RssSource>()
        var page = 1
        do {
            val result = data("content", query = mapOf("kind" to "newsletter", "page" to (page++).toString()))
            result.getJSONArray("items").objects().map(::source).forEach { found[it.id] = it }
        } while (page <= result.getInt("pages"))
        return found.values.toList()
    }

    fun feed(url: String, cursor: RssCursor? = null, refresh: Boolean = false): RssPage {
        local?.let { return it.feed(url,refresh,cursor) }
        val input = JSONObject().put("url", url).put("summaries", true)
        if (cursor != null) input.put("before", JSONArray().put(cursor.date).put(cursor.sequence))
        if (refresh) input.put("refresh", true)
        val result = data("rss", input)
        val next = result.optJSONArray("nextCursor")?.let { RssCursor(it.getLong(0), it.getLong(1)) }
        return RssPage(result.getString("title"), result.getString("url"), result.optString("description"),
            result.getJSONArray("items").objects().map(::decodeArticle), next, result.optBoolean("stale"))
    }

    fun addSource(feed: RssPage): RssSource = local?.add(feed) ?: source(data("content", JSONObject()
        .put("kind", "newsletter").put("title", feed.title).put("sourceUrl", feed.url)
        .put("description", feed.description.takeIf(String::isNotBlank) ?: JSONObject.NULL)
        .put("status", "following").put("requestId", UUID.randomUUID().toString())))

    fun entries(source: RssSource, page: RssPage): List<RssEntry> {
        local?.let { db -> return page.articles.map { RssEntry(source.id, source.title, it).let { ref -> ref.copy(mark=db.mark(ref)) } } }
        if (page.articles.isEmpty()) return emptyList()
        val result = data("rss/sources/${source.id}",
            JSONObject().put("ids", JSONArray(page.articles.map { it.id })))
        val marks = result.getJSONArray("items").objects().associate { it.getString("id") to mark(it) }
        return page.articles.map { RssEntry(source.id, source.title, it, marks[it.id] ?: RssMark()) }
    }

    fun saved(page: Int): Pair<List<RssEntry>, Boolean> {
        local?.let { return it.saved(page) }
        val result = data("rss/saved", query = mapOf("mode" to "starred", "page" to page.toString()))
        return result.getJSONArray("items").objects().map(::entry) to result.optBoolean("more")
    }

    fun detail(ref: RssEntry): RssEntry = local?.open(ref) ?: entry(data("rss/sources/${ref.sourceId}", query = mapOf("article" to ref.article.id)))

    fun change(ref: RssEntry, opened: Boolean = false, starred: Boolean? = null): RssMark {
        local?.let { return it.change(ref,opened,starred) }
        val body = JSONObject().put("article", ref.article.json())
        if (opened) body.put("opened", true)
        if (starred != null) body.put("starred", starred)
        return mark(data("rss/sources/${ref.sourceId}", body, method = "PATCH"))
    }

    fun opmlPreview(text: String, keepGroups: Boolean): RssOpmlPreview {
        local?.let { return it.opml(text,keepGroups,false) }
        val result = data("rss/opml/preview", opml(text, keepGroups))
        return RssOpmlPreview(result.getInt("valid"), result.getInt("skipped"), result.getInt("invalid"),
            result.getInt("groups"), result.getJSONArray("sample").objects().map {
                val title = it.getString("title")
                it.stringOrNull("category")?.let { group -> "$title · $group" } ?: title
            })
    }

    fun importOpml(text: String, keepGroups: Boolean): RssImportResult {
        local?.opml(text,keepGroups,true)?.let { return RssImportResult(it.valid,it.skipped,it.invalid) }
        val result = data("rss/opml", opml(text, keepGroups))
        return RssImportResult(result.getInt("added"), result.getInt("skipped"), result.getInt("invalid"))
    }

    private fun opml(text: String, keepGroups: Boolean) = JSONObject().put("opml", text).put("keepGroups", keepGroups)

    private fun data(path: String, body: JSONObject? = null, query: Map<String, String> = emptyMap(),
                     method: String = if (body == null) "GET" else "POST"): JSONObject =
        api.json("/api/library/$path", body, query, method) as JSONObject

    private fun source(json: JSONObject) = RssSource(json.getString("id"), json.getString("title"),
        json.stringOrNull("sourceUrl"), json.stringOrNull("category"), json.optString("status") == "paused")

    private fun entry(json: JSONObject) = RssEntry(json.getString("sourceId"), json.getString("sourceTitle"),
        decodeArticle(json.getJSONObject("article")), mark(json.getJSONObject("mark")), json.optBoolean("archived"))

    private fun mark(json: JSONObject) = RssMark(!json.isNull("readAt"), json.optBoolean("starred"))
}

    internal fun decodeArticle(json: JSONObject) = RssArticle(json.getString("id"), json.getString("title"),
        json.optString("url", ""), json.stringOrNull("publishedAt"), json.optString("summary", ""),
        json.optJSONObject("content")?.let { RssBody(it.optString("format") == "html",
            it.getString("value"), it.optBoolean("truncated")) }, json.stringOrNull("imageUrl"),json.stringOrNull("guid"))
