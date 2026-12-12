package top.yuxingyizhou.reader

import okhttp3.Call
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException

internal enum class SeriesKind(val wire: String) { PDF("pdf"), AUDIO("audio") }
internal data class SeriesProgress(val position: Double, val complete: Boolean, val revision: Long,
                                   val pageOffset: Double? = null)
internal data class SeriesAsset(val chapter: String, val kind: SeriesKind, val bytes: Long, val available: Boolean,
                                val progress: SeriesProgress) {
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

internal fun validateSeriesId(id: String): String {
    require(id.matches(Regex("[a-f0-9]{32}")))
    return id
}

internal class SeriesApi(private val api: ReaderApi) {
    fun list(): List<SeriesSummary> = data("/api/series").getJSONArray("items").objects().map {
        SeriesSummary(validateSeriesId(it.getString("id")), it.getString("title"), it.optString("author"),
            it.getInt("chapters"), it.getInt("completed"))
    }

    fun detail(id: String): SeriesDetail {
        val result = data("/api/series/${validateSeriesId(id)}")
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
        val request = JSONObject().put("kind", asset.kind.wire)
            .put("position", if (asset.kind == SeriesKind.PDF) value.position.toInt() else value.position)
            .put("complete", value.complete).put("revision", value.revision)
        if (asset.kind == SeriesKind.PDF) value.pageOffset?.let { request.put("pageOffset", it) }
        return progress(api.json("/api/series/chapters/${asset.chapter}/progress", request, method = "PUT") as JSONObject)
    }

    fun range(asset: SeriesAsset, start: Long, end: Long): Call {
        require(start >= 0 && end >= start && end < asset.bytes)
        return api.seriesMedia(asset.path, start, end)
    }

    fun rangedResponse(call: Call, asset: SeriesAsset, start: Long, end: Long): Response {
        val response = api.checked(call.execute())
        val expected = "bytes $start-$end/${asset.bytes}"
        val length = response.body?.contentLength()
        if (response.code != 206 || response.header("Content-Range") != expected ||
            length == null || length >= 0 && length != end - start + 1) {
            response.close()
            throw IOException("媒体无法分段读取，请重试")
        }
        return response
    }

    private fun data(path: String) = api.json(path) as JSONObject
    private fun progress(value: JSONObject) = SeriesProgress(value.getDouble("position").coerceAtLeast(0.0),
        value.getBoolean("complete"), value.getLong("revision"),
        value.optDouble("pageOffset", Double.NaN).takeIf { it in 0.0..1.0 })

    private fun asset(chapter: String, kind: SeriesKind, json: JSONObject?): SeriesAsset? {
        json ?: return null
        return SeriesAsset(chapter, kind, json.getLong("bytes"), json.getBoolean("available"),
            progress(json.getJSONObject("progress"))).also {
            if (json.optString("url") != it.path || json.optString("kind") != kind.wire || it.bytes <= 0) {
                throw IOException("专栏媒体地址无效")
            }
        }
    }
}

internal fun seriesProblem(error: Throwable, fallback: String): String =
    when ((error as? ApiFailure)?.code) {
        "SERIES_RECONNECT" -> "请在网页端重新连接 OpenList"
        "SERIES_FILE_MISSING", "SERIES_FILE_CHANGED" -> "文件已变化，请在网页端重新扫描专栏"
        "SERIES_RANGE_UNAVAILABLE" -> "媒体无法分段读取，请检查网页端的 OpenList 配置"
        "REVISION_CONFLICT" -> "云端进度已更新，重新打开本讲后继续"
        else -> fallback
    }

internal fun seriesTimestamp(seconds: Double): String {
    val total = seconds.toLong().coerceAtLeast(0)
    val minutes = total / 60
    return if (minutes >= 60) "%d:%02d:%02d".format(java.util.Locale.ROOT, minutes / 60, minutes % 60, total % 60)
        else "%d:%02d".format(java.util.Locale.ROOT, minutes, total % 60)
}
