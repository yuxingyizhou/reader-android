package top.yuxingyizhou.reader

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.suspendCancellableCoroutine

internal const val ORIGIN = "https://reader.invalid"
internal const val EPUB_LIMIT = 30L * 1024 * 1024


internal fun JSONObject.stringOrNull(name: String): String? =
    if (isNull(name)) null else getString(name).takeIf(String::isNotBlank)

internal fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }

internal data class Account(val id: String, val email: String, val expires: Long)

internal class AccountVault(context: Context) {
    private val storage = context.getSharedPreferences("reader-session", Context.MODE_PRIVATE)
    private val alias = "reader.account.aes"

    @Synchronized
    fun read(server: Server? = null): Pair<Account, List<Cookie>>? {
        return try {
            val encoded = storage.getString("sealed", null) ?: return null
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val key = keyStore().getKey(alias, null) as SecretKey
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            val record = JSONObject(cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString())
            val account = Account(record.getString("id"), record.getString("email"), record.getLong("expires"))
            if (record.optString("origin") != server?.origin.orEmpty() || record.optString("instance") != server?.instance.orEmpty()) return null
            val home = (server?.origin ?: ORIGIN).toHttpUrl()
            val cookies = record.getJSONArray("cookies")
            val active = List(cookies.length()) { Cookie.parse(home, cookies.getString(it)) }
                .filterNotNull().filter { it.expiresAt > System.currentTimeMillis() }
            if (active.isEmpty() || account.expires <= System.currentTimeMillis()) {
                clear()
                null
            } else account to active
        } catch (_: Exception) {
            clear()
            null
        }
    }

    @Synchronized
    fun save(account: Account, cookies: List<Cookie>, server: Server? = null) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = keyStore().getKey(alias, null) as? SecretKey
            ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
                generateKey()
            }
        val record = JSONObject().put("id", account.id).put("email", account.email)
            .put("expires", account.expires).put("origin", server?.origin).put("instance", server?.instance)
            .put("cookies", JSONArray(cookies.map(Cookie::toString)))
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val encoded = Base64.encodeToString(cipher.iv + cipher.doFinal(record.toString().encodeToByteArray()), Base64.NO_WRAP)
        check(storage.edit().putString("sealed", encoded).commit())
    }

    @Synchronized
    fun clear() {
        check(storage.edit().remove("sealed").commit())
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
}

internal class AccountCookies(initial: List<Cookie>, private val home: HttpUrl = ORIGIN.toHttpUrl()) : CookieJar {
    private var cookies = initial

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (url.scheme != home.scheme || url.host != home.host || url.port != home.port) return
        val allowed = cookies.filter { it.domain == home.host && it.secure == home.isHttps && it.httpOnly }
        this.cookies = (allowed + this.cookies).distinctBy { Triple(it.name, it.domain, it.path) }
            .filter { it.expiresAt > System.currentTimeMillis() }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (url.scheme != home.scheme || url.host != home.host || url.port != home.port) return emptyList()
        return cookies.filter { it.matches(url) && it.expiresAt > System.currentTimeMillis() }
    }

    @Synchronized
    fun snapshot() = cookies.toList()
}

internal class ApiFailure(val status: Int, val code: String?) : IOException(code)

internal data class RemotePage<T>(val items: List<T>, val pages: Int)
internal data class RemoteFile(val id: String, val filename: String, val bytes: Long, val hash: String)
internal data class RemoteReadingProgress(val bookId: String, val hash: String, val uploadId: String?,
                                          val progress: Double, val updatedAt: Long, val title: String = "",
                                          val author: String = "", val coverUrl: String? = null,
                                          val privateCoverUrl: String? = null)

internal class ReaderApi(initial: List<Cookie> = emptyList(), transport: OkHttpClient.Builder = OkHttpClient.Builder(),
                         val server: Server? = null) {
    var local: LocalLibrary? = null
    val origin = server?.origin ?: ORIGIN
    private val home = origin.toHttpUrl()
    private val cookies = AccountCookies(initial, home)
    @Volatile private var checkedAt = 0L
    @Volatile private var closed = false
    fun close() { local?.shutdown(); closed = true; client.dispatcher.cancelAll() }

    @Synchronized private fun checkServer(writing: Boolean) {
        if (local?.owner == DEVICE) throw IOException("本机模式")
        if (closed) throw IOException("已退出登录")
        val endpoint = server ?: return
        if (writing || checkedAt == 0L || System.nanoTime() - checkedAt > 30_000_000_000L) {
            if (discover(origin).instance != endpoint.instance) throw ApiFailure(401, "INSTANCE_CHANGED")
            checkedAt = System.nanoTime()
        }
    }
    private val client = transport.cookieJar(cookies).addInterceptor { chain ->
            checkServer(chain.request().method in listOf("PUT","POST") && chain.request().url.encodedPath.endsWith("/progress"))
            chain.proceed(chain.request())
        }
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(12, TimeUnit.SECONDS).callTimeout(55, TimeUnit.SECONDS)
        .build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    var lastReading = emptyList<RemoteReadingProgress>()
    var lastActivity: Map<String, Int>? = null
    fun cookies() = cookies.snapshot()

    fun signIn(email: String, password: String) {
        json("/api/auth/sign-in/email", JSONObject().put("email", email).put("password", password))
    }

    fun signOut() {
        json("/api/auth/sign-out", JSONObject())
    }

    fun session(): Account? {
        val data = json("/api/session") as? JSONObject ?: return null
        val user = data.getJSONObject("user")
        if (user.optBoolean("isAnonymous")) return null
        val expiration = Instant.parse(data.getString("expiresAt")).toEpochMilli()
        return Account(server?.owner(user.getString("id")) ?: user.getString("id"), user.getString("email"), expiration)
            .takeIf { it.expires > System.currentTimeMillis() }
    }

    fun shelf(owner: String, page: Int): RemotePage<ShelfBook> {
        val data = rpc("my_personal_shelf", JSONObject().put("p_query", "").put("p_status", "all")
            .put("p_sort", "added").put("p_page", page))
        return RemotePage(data.getJSONArray("items").objects().map {
            ShelfBook(owner, it.getString("id"), it.stringOrNull("bookId"), it.getString("title"),
                it.getString("author"), it.stringOrNull("coverUrl"),
                it.stringOrNull("localCoverUrl"), it.stringOrNull("intro") ?: it.stringOrNull("epubIntro"),
                it.optString("addedAt"))
        }, data.optInt("pages", 1))
    }

    fun readingDays(): Map<String, Int> {
        val summary = try {
            rpc("reading_summary", JSONObject())
        } catch (failure: ApiFailure) {
            if (failure.code != "PROFILE_REQUIRED") throw failure
            rpc("bootstrap_profile", JSONObject())
            rpc("reading_summary", JSONObject())
        }
        return summary.getJSONArray("days").objects().associate {
            it.getString("day") to it.getInt("seconds").coerceAtLeast(0)
        }
    }

    fun recentReading(): List<RemoteReadingProgress> = buildList {
        var cursor: String? = null
        val seenCursors = mutableSetOf<String>()
        do {
            val page = json("/api/reader/recent", query = cursor?.let { mapOf("cursor" to it) }.orEmpty()) as JSONObject
            page.getJSONArray("items").objects().forEach { item ->
                val scope = item.getJSONObject("scope")
                val progress = item.getJSONObject("position").getDouble("progress")
                val cover = item.optJSONObject("cover")
                if (progress in 0.0..1.0) add(RemoteReadingProgress(scope.getString("bookId"), scope.getString("hash"),
                    item.stringOrNull("uploadId"), progress, item.getLong("updatedAt"), item.optString("title"),
                    item.optString("author"), cover?.stringOrNull("coverUrl"), cover?.stringOrNull("localCoverUrl")))
            }
            cursor = page.stringOrNull("nextCursor")?.takeIf(seenCursors::add)
        } while (cursor != null)
    }

    fun versions(bookId: String, page: Int): RemotePage<RemoteFile> {
        val data = json("/api/reader/uploads", query = mapOf("bookId" to bookId, "page" to page.toString())) as JSONObject
        return RemotePage(data.getJSONArray("items").objects().filter {
            it.optBoolean("mine") && it.optString("bookId") == bookId
        }.map {
            RemoteFile(it.getString("id"), it.getString("filename"), it.getLong("bytes"),
                it.getString("sha256"))
        }, data.optInt("pages", 1))
    }

    fun readingVersion(progress: RemoteReadingProgress): RemoteFile? {
        val uploadId = progress.uploadId ?: return null
        var page = 1
        do {
            val versions = versions(progress.bookId, page++)
            versions.items.firstOrNull { it.id == uploadId && it.hash == progress.hash }?.let { return it }
        } while (page <= versions.pages)
        return null
    }

    suspend fun download(file: RemoteFile, destination: File, onProgress: (Float) -> Unit): String =
        suspendCancellableCoroutine { transfer ->
            val request = request("/api/reader/uploads/${file.id}/content").build()
            val call = client.newCall(request)
            call.timeout().timeout(180, TimeUnit.SECONDS)
            transfer.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    transfer.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            if (!transfer.isActive) throw IOException("文件读取已取消")
                            val body = checked(it).body ?: throw IOException("文件响应为空")
                            body.byteStream().use { input -> copyEpub(input, destination, file.bytes, onProgress) }
                        }
                    }
                    transfer.resumeWith(result)
                }
            })
        }

    fun importEpub(local:LocalBook,file:File,isbn:String?=null):JSONObject {
        val info=JSONObject().put("filename",local.filename).put("hash",local.hash)
            .put("title",local.title.take(120)).put("author",local.author.ifBlank{"未知作者"}.take(100))
        if(isbn!=null && validIsbn(isbn))info.put("isbn",isbn.replace("-","").replace(" ","").uppercase())
        val metadata=android.util.Base64.encodeToString(info.toString().encodeToByteArray(),android.util.Base64.NO_WRAP)
        val mime=when(local.filename.bookExt){
            "pdf" -> "application/pdf"
            "mobi" -> "application/x-mobipocket-ebook"
            else -> "application/epub+zip"
        }
        val request=request("/api/local/epub",emptyMap()).header("Origin",origin).header("X-Reader-Book",metadata)
            .post(file.asRequestBody(mime.toMediaType())).build()
        return execute(request,180).use { JSONObject(checkNotNull(it.body).string()) }
    }

    fun privateBook(local: LocalBook): Pair<String, String> {
        val data = rpc("prepare_private_epub", JSONObject().put("p_metadata",
            JSONObject().put("title", local.title).put("author", local.author.ifBlank { "未知作者" }))
            .put("p_status", "want"))
        return data.getString("entryId") to data.getJSONObject("book").getString("id")
    }

    fun upload(bookId: String, entryId: String, local: LocalBook, file: File) {
        val query = mapOf("entry" to entryId)
        val reserved = json("/api/reader/uploads", JSONObject().put("bookId", bookId)
            .put("filename", local.filename).put("bytes", file.length())
            .put("sha256", local.hash).put("reuse", true), query) as JSONObject
        if (reserved.optBoolean("existing")) return
        val id = reserved.getString("id")
        // The reservation expires server-side. A lost response can mean the upload succeeded.
        execute(request("/api/reader/uploads/$id/body", query).header("Origin", origin)
            .put(file.asRequestBody("application/epub+zip".toMediaType())).build(),180).close()
    }

    fun privateCover(path: String): ByteArray? {
        val url = home.resolve(path) ?: return null
        if (url.scheme != home.scheme || url.host != home.host || url.port != home.port ||
            url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty() ||
            !url.encodedPath.startsWith("/api/")) return null
        return execute(Request.Builder().url(url).build()).use { response ->
            val source = response.body?.source() ?: return null
            if (source.request(2L * 1024 * 1024 + 1)) null else source.readByteArray()
        }
    }

    private fun rpc(method: String, args: JSONObject) =
        (json("/api/rpc", JSONObject().put("method", method).put("args", args)) as JSONObject)
            .getJSONObject("data")

    internal fun json(path: String, body: JSONObject? = null, query: Map<String, String> = emptyMap(),
                      method: String = if (body == null) "GET" else "POST"): Any {
        val builder = request(path, query)
        if (body != null) builder.header("Origin", origin).method(method, body.toString().toRequestBody(jsonType))
        return execute(builder.build()).use { response ->
            JSONTokener(response.body?.string() ?: throw IOException("响应为空")).nextValue()
        }
    }

    private fun request(path: String, query: Map<String, String> = emptyMap()): Request.Builder {
        require(path.startsWith("/api/") && !path.contains("..") && !path.contains('?'))
        val url = home.newBuilder().encodedPath(path)
        query.forEach { (name, value) -> url.addQueryParameter(name, value) }
        return Request.Builder().url(url.build()).header("Accept", "application/json")
    }

    private fun execute(request: Request, timeout: Long = 55): Response {
        val call = client.newCall(request)
        call.timeout().timeout(timeout, TimeUnit.SECONDS)
        return checked(call.execute())
    }

    internal fun seriesMedia(path: String, start: Long, end: Long): Call {
        require(path.matches(Regex("/api/series/chapters/[a-f0-9]{32}/media/(pdf|audio)")))
        return client.newCall(request(path).header("Accept", "*/*")
            .header("Accept-Encoding", "identity").header("Range", "bytes=$start-$end").build())
            .apply { timeout().clearTimeout() }
    }

    internal fun checked(result: Response): Response {
        if (result.isSuccessful) return result
        result.use {
            val code = try {
                val data = JSONObject(it.peekBody(8192).string())
                data.optJSONObject("error")?.stringOrNull("code") ?: data.stringOrNull("code")
            } catch (_: Exception) {
                null
            }
            throw ApiFailure(it.code, code)
        }
    }
}
