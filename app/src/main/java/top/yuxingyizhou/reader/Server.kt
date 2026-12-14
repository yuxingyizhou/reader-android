package top.yuxingyizhou.reader

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

internal data class Server(val origin: String, val instance: String, val registration: Boolean = false) {
    fun owner(id: String) = UUID.nameUUIDFromBytes(listOf(origin, instance, id).joinToString("\u0000").encodeToByteArray()).toString()
}

internal fun canonicalServer(input: String): String {
    val raw = input.trim().removeSuffix("/")
    val address = if ("://" in raw) raw else "https://$raw"
    require(address.substringAfter("://").none { it in "/@?#\\" || it.isWhitespace() })
    val url = address.toHttpUrl()
    require(url.port > 0)
    if (!url.isHttps) {
        val parts = url.host.split('.')
        require(parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 && it.toInt().toString() == it })
        require(parts.first().toInt() in 1..223 && parts.first() != "127")
        require(address.substringAfter("://").matches(Regex(Regex.escape(url.host) + "(?::[0-9]{1,5})?")))
    }
    return url.toString().removeSuffix("/")
}

private val probe = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
    .callTimeout(12, TimeUnit.SECONDS).build()

internal fun discover(input: String): Server {
    val origin = try { canonicalServer(input) } catch (_: Exception) {
        throw IOException("请填写 HTTPS 域名或 http://数字IP:端口")
    }
    return probe.newCall(Request.Builder().url("$origin/api/instance").build()).execute().use { response ->
        val source = response.body?.source() ?: throw IOException("实例信息为空")
        if (response.code != 200 || source.request(16385)) throw IOException("无法验证 Reader 实例，请检查地址或服务版本")
        val d = try { JSONObject(source.readUtf8()) } catch (_: Exception) { throw IOException("无效的实例信息") }
        val secure = origin.startsWith("https://")
        val id = d.optString("instanceId")
        if (d.optString("product") != "reader" || d.optInt("apiVersion") != 1 ||
            d.optString("auth") != "email-password-cookie" || d.optString("origin") != origin ||
            runCatching { UUID.fromString(id).toString() }.getOrNull() != id ||
            (if (secure) d.optString("transport") != "https" else
                d.optString("transport") !in setOf("lan-http", "public-http") || d.optString("warning") != "CLEARTEXT_HTTP"))
            throw IOException("服务器地址或 Reader 协议不匹配")
        if (d.optBoolean("setupRequired", true)) throw IOException("请先在网页完成服务器初始化")
        Server(origin, id, d.optBoolean("registrationEnabled"))
    }
}
