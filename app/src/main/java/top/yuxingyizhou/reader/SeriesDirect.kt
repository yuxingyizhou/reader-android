package top.yuxingyizhou.reader

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class SeriesSource(val url: HttpUrl, val stamp: String?, val redirectOrigins: Set<String> = emptySet(),
                                 val localDav: Boolean = false, val progressUrl: String = url.toString()) {
    // DAV and the object store have separate validator namespaces.
    private val objectTag = java.util.concurrent.atomic.AtomicReference<String>()
    fun acceptsObjectTag(tag: String?): Boolean = tag == null ||
        objectTag.compareAndSet(null,tag) || objectTag.get()==tag
    val origin: String get() = originOf(url)
}

private fun originOf(url: HttpUrl) =
    url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().removeSuffix("/")

internal class SeriesDirect(context: Context, private val owner: String,
                            client: OkHttpClient.Builder = OkHttpClient.Builder()) {
    private val downloads = File(context.filesDir, "series-downloads/${key(owner)}")
    private val storage = context.getSharedPreferences("series-direct", Context.MODE_PRIVATE)
    private val transport = client.apply { interceptors().add(0, Interceptor(::redirectOnce)) }
        .followRedirects(false).followSslRedirects(false)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES).connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS).build()

    fun hasCredential(source: SeriesSource) = storage.contains(label(source))

    @Synchronized
    fun saveCredential(source: SeriesSource, username: String, password: String) {
        require(username.isNotBlank() && ':' !in username && password.isNotBlank())
        require(username.length <= 120 && password.length <= 400)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val secret = keys().getKey(KEY_ALIAS, null) as? SecretKey ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build())
                generateKey()
            }
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        cipher.updateAAD(label(source).encodeToByteArray())
        val cleartext = JSONObject().put("username", username).put("password", password).toString().encodeToByteArray()
        val value = Base64.encodeToString(cipher.iv + cipher.doFinal(cleartext), Base64.NO_WRAP)
        check(storage.edit().putString(label(source), value).commit())
    }

    fun authorization(source: SeriesSource): String {
        val record = credential(source) ?: throw ApiFailure(422, "SERIES_DIRECT_LOGIN")
        return Credentials.basic(record.getString("username"), record.getString("password"), Charsets.UTF_8)
    }

    fun call(source: SeriesSource, range: String? = null): Call {
        val request = Request.Builder().url(source.url).tag(SeriesSource::class.java, source)
            .header("Accept-Encoding", "identity")
            .header("Authorization", authorization(source))
        if (range != null) request.header("Range", range)
        source.stamp?.takeIf { it.startsWith('"') && it.endsWith('"') }?.let { request.header("If-Match", it) }
        return transport.newCall(request.build())
    }

    private fun redirectOnce(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        val source = request.tag(SeriesSource::class.java) ?: return response
        if (response.code !in listOf(301, 302, 303, 307, 308)) return response
        val target = response.header("Location")?.let(source.url::resolve) ?: return response
        val mobileCloud = source.localDav && target.port == 443 && target.host.endsWith(".cmecloud.cn")
        if (!target.isHttps || target.username.isNotEmpty() || target.password.isNotEmpty() || target.fragment != null ||
            (!mobileCloud && originOf(target) !in source.redirectOrigins)) return response
        response.close()
        return chain.proceed(request.newBuilder().url(target).removeHeader("Authorization")
            .removeHeader("Cookie").removeHeader("If-Match").build())
    }

    fun check(response: Response, source: SeriesSource): Response {
        val stamp = source.stamp
        val redirected = response.request.url != source.url
        val actual = if (stamp?.startsWith('"') == true || stamp?.startsWith("W/") == true) response.header("ETag")
            else response.header("Last-Modified")
        val failure = when {
            response.code in 300..399 -> "SERIES_DIRECT_REDIRECT"
            response.code == 401 || response.code == 403 -> "SERIES_DIRECT_LOGIN"
            response.code == 412 || response.code == 416 -> "SERIES_FILE_CHANGED"
            response.code == 404 -> "SERIES_FILE_MISSING"
            !response.isSuccessful -> "SERIES_DIRECT_UNAVAILABLE"
            redirected && !source.acceptsObjectTag(response.header("ETag") ?: response.header("Last-Modified")) -> "SERIES_FILE_CHANGED"
            !redirected && stamp != null && actual != null && stamp != actual -> "SERIES_FILE_CHANGED"
            else -> null
        }
        if (failure != null) {
            response.close()
            throw ApiFailure(422, failure)
        }
        return response
    }

    fun file(asset: SeriesAsset): File? = target(asset)?.takeIf { it.isFile && it.length() == asset.bytes }

    fun download(asset: SeriesAsset) {
        val source = asset.direct ?: return
        val destination = target(asset) ?: throw ApiFailure(422, "SERIES_DIRECT_NO_VERSION")
        if (file(asset) != null) return
        check(downloads.isDirectory || downloads.mkdirs())
        val temp = File.createTempFile("media-", ".part", downloads)
        try {
            check(call(source).execute(), source).use { response ->
                val body = response.body ?: throw IOException("缺少文件响应")
                if (response.code != 200 || body.contentLength() >= 0 && body.contentLength() != asset.bytes)
                    throw ApiFailure(422, "SERIES_FILE_CHANGED")
                var total = 0L
                body.byteStream().use { input ->
                    temp.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > asset.bytes) throw ApiFailure(422, "SERIES_FILE_CHANGED")
                            output.write(buffer, 0, read)
                        }
                    }
                }
                if (total != asset.bytes) throw IOException("文件下载不完整")
            }
            Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun target(asset: SeriesAsset): File? {
        val source = asset.direct ?: return null
        val stamp = source.stamp ?: return null
        val name = key("${asset.key}\n${source.url}\n$stamp\n${asset.bytes}")
        return File(downloads, "$name.${if (asset.kind == SeriesKind.PDF) "pdf" else "mp3"}")
    }

    internal fun credential(source: SeriesSource): JSONObject? = runCatching {
        val bytes = Base64.decode(storage.getString(label(source), null) ?: return null, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keys().getKey(KEY_ALIAS, null) as SecretKey, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(label(source).encodeToByteArray())
        JSONObject(cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString())
    }.getOrNull()

    private fun label(source: SeriesSource) = key("$owner\n${source.origin}")
    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    companion object {
        private const val KEY_ALIAS = "reader.series.direct.aes"
        private fun key(input: String) = MessageDigest.getInstance("SHA-256").digest(input.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
