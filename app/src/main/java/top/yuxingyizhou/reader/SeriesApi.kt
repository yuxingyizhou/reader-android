package top.yuxingyizhou.reader

import android.content.Context
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException

internal enum class SeriesKind(val wire: String) { PDF("pdf"), AUDIO("audio") }
internal data class SeriesProgress(val position: Double, val complete: Boolean, val revision: Long,
                                   val pageOffset: Double? = null)
internal data class SeriesAsset(val chapter: String, val kind: SeriesKind, val bytes: Long, val available: Boolean,
                                val progress: SeriesProgress, val direct: SeriesSource? = null, val fileVersion: Long = 0) {
    val path get() = "/api/series/chapters/$chapter/media/${kind.wire}"
    val key get() = "$chapter:${kind.wire}"
}
internal data class SeriesChapter(val id: String, val title: String, val number: Int?,
                                  val pdf: SeriesAsset?, val audio: SeriesAsset?) {
    val available get() = listOfNotNull(pdf, audio).filter { it.available }
    val tag get() = number?.toString()?.padStart(3, '0') ?: "—"
}
internal data class SeriesSummary(val id: String, val title: String, val author: String,
                                  val chapters: Int, val completed: Int)
internal data class SeriesDetail(val id: String, val title: String, val author: String, val chapters: List<SeriesChapter>)
internal data class SeriesIndex(val items: List<SeriesSummary>, val message: String?)

internal fun validateSeriesId(id: String): String {
    require(id.matches(Regex("[a-f0-9]{32}")))
    return id
}

internal class SeriesApi(context: Context, private val owner: String, private val api: ReaderApi) {
    val origin get() = api.origin
    val preferences = context.getSharedPreferences("series-style", Context.MODE_PRIVATE)
    val direct = SeriesDirect(context, owner)
    val local = api.local?.let { LocalSeries(it,direct) }
    private val cache = context.getSharedPreferences("series-index", Context.MODE_PRIVATE)

    fun list(refresh: Boolean = true, force: Boolean = false): SeriesIndex {
        local?.let { return it.list(force) }
        val path = "/api/series"
        val (listed, offline) = data(path)
        val configured = listed.stringOrNull("root") != null
        val indexed = if (configured && refresh && !offline) {
            try {
                (api.json("$path/refresh", JSONObject().put("force", force)) as JSONObject)
                    .also { cache.edit().putString(owner + path, it.toString()).apply() }
            } catch (failure: IOException) {
                if (failure is ApiFailure && failure.status in listOf(401, 403)) throw failure
                return index(listed, "暂时无法刷新，已保留缓存的目录")
            }
        } else listed
        return index(indexed, if (offline) "离线目录 · 可打开已下载的讲义和音频" else null)
    }

    private fun index(value: JSONObject, status: String?): SeriesIndex {
        val items = value.getJSONArray("items").objects().map {
            SeriesSummary(validateSeriesId(it.getString("id")), it.getString("title"), it.optString("author"),
                it.getInt("chapters"), it.getInt("completed"))
        }
        val issues = value.optJSONArray("issues")?.objects().orEmpty().take(3).joinToString("\n") {
            val message = if (it.getString("code") == "SERIES_INDEX_CONFLICT") "重名或编号冲突，请在 OpenList 改名"
                else "目录暂未更新"
            "${it.optString("folder")} · $message"
        }
        return SeriesIndex(items, status ?: issues.takeIf(String::isNotBlank))
    }

    fun detail(id: String, fresh: Boolean = false): SeriesDetail {
        local?.let { return it.detail(id) }
        val result = data("/api/series/${validateSeriesId(id)}", fresh).first
        if (result.getString("id") != id) throw IOException("专栏资料已变化")
        val chapters = result.getJSONArray("chapters").objects().map {
            val chapter = validateSeriesId(it.getString("id"))
            SeriesChapter(chapter, it.getString("title"), if (it.isNull("number")) null else it.getInt("number"),
                asset(chapter, SeriesKind.PDF, it.optJSONObject("pdf")),
                asset(chapter, SeriesKind.AUDIO, it.optJSONObject("audio")))
        }
        return SeriesDetail(id, result.getString("title"), result.optString("author"), chapters)
    }

    fun save(asset: SeriesAsset, value: SeriesProgress): SeriesProgress {
        local?.let { return it.save(asset,value) }
        val request = JSONObject().put("kind", asset.kind.wire)
            .put("position", if (asset.kind == SeriesKind.PDF) value.position.toInt() else value.position)
            .put("complete", value.complete).put("revision", value.revision)
        if (asset.kind == SeriesKind.PDF) value.pageOffset?.let { request.put("pageOffset", it) }
        return progress(api.json("/api/series/chapters/${asset.chapter}/progress", request, method = "PUT") as JSONObject)
    }

    fun range(asset: SeriesAsset, start: Long, end: Long): Call {
        require(start >= 0 && end >= start && end < asset.bytes)
        asset.direct?.let { return direct.call(it, "bytes=$start-$end") }
        return api.seriesMedia(asset.path, start, end)
    }

    fun rangedResponse(call: Call, asset: SeriesAsset, start: Long, end: Long): Response {
        val upstream = call.execute()
        val media = asset.direct
        val response = if (media == null) api.checked(upstream) else direct.check(upstream, media)
        val expected = "bytes $start-$end/${asset.bytes}"
        val length = response.body?.contentLength()
        if (response.code != 206 || response.header("Content-Range") != expected ||
            length == null || length >= 0 && length != end - start + 1) {
            response.close()
            if (media != null) throw ApiFailure(422, "SERIES_DIRECT_RANGE")
            throw IOException("媒体无法分段读取，请重试")
        }
        return response
    }

    private fun data(path: String, fresh: Boolean = false): Pair<JSONObject, Boolean> {
        val key = owner + path
        return try {
            val json = api.json(path) as JSONObject
            cache.edit().putString(key, json.toString()).apply()
            json to false
        } catch (failure: IOException) {
            if (failure is ApiFailure && failure.status < 500) throw failure
            if (fresh) throw failure
            val cached = cache.getString(key, null) ?: throw failure
            JSONObject(cached) to true
        }
    }
    private fun progress(value: JSONObject) = SeriesProgress(value.getDouble("position").coerceAtLeast(0.0),
        value.getBoolean("complete"), value.getLong("revision"),
        value.optDouble("pageOffset", Double.NaN).takeIf { it in 0.0..1.0 })

    private fun asset(chapter: String, kind: SeriesKind, json: JSONObject?): SeriesAsset? {
        json ?: return null
        val source = json.optJSONObject("direct")?.let {
            val url = it.optString("url").toHttpUrlOrNull()
                ?.takeIf { link -> link.isHttps && link.username.isEmpty() && link.password.isEmpty() &&
                    link.query == null && link.fragment == null && link.encodedPath.startsWith("/dav/") }
                ?: throw IOException("OpenList 媒体地址无效")
            val allowed = it.optJSONArray("redirectOrigins")
            val origins = if (allowed == null) emptySet() else (0 until allowed.length()).map { index ->
                allowed.getString(index)
            }.toSet()
            SeriesSource(url, it.stringOrNull("stamp"), origins)
        }
        return SeriesAsset(chapter, kind, json.getLong("bytes"), json.getBoolean("available"),
            progress(json.getJSONObject("progress")), source, json.optLong("fileVersion")).also {
            if (json.optString("url") != it.path || json.optString("kind") != kind.wire || it.bytes <= 0) {
                throw IOException("专栏媒体地址无效")
            }
        }
    }
}

internal fun seriesProblem(error: Throwable, fallback: String): String =
    when ((error as? ApiFailure)?.code) {
        "SERIES_RECONNECT" -> "请在网页端重新连接 OpenList"
        "SERIES_FILE_MISSING", "SERIES_FILE_CHANGED" -> "文件已变化，请返回专栏列表刷新"
        "SERIES_RANGE_UNAVAILABLE" -> "媒体无法分段读取，请检查 OpenList 配置"
        "SERIES_DIRECT_RANGE" -> "OpenList 不支持分段读取，可以先下载文件"
        "SERIES_DIRECT_LOGIN" -> "请检查本机保存的 OpenList 只读账号"
        "SERIES_DIRECT_REDIRECT" -> "OpenList 重定向了文件，请检查 WebDAV 直出设置"
        "SERIES_DIRECT_NO_VERSION" -> "文件缺少版本标记，暂时无法离线保存"
        "REVISION_CONFLICT" -> "云端进度已更新，重新打开本讲后继续"
        else -> fallback
    }

internal fun seriesTimestamp(seconds: Double): String {
    val total = seconds.toLong().coerceAtLeast(0)
    val minutes = total / 60
    return if (minutes >= 60) "%d:%02d:%02d".format(java.util.Locale.ROOT, minutes / 60, minutes % 60, total % 60)
        else "%d:%02d".format(java.util.Locale.ROOT, minutes, total % 60)
}
