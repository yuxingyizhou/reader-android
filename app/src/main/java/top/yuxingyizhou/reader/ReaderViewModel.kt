package top.yuxingyizhou.reader

import android.app.Application
import android.net.ConnectivityManager
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal data class SignedIn(val account: Account, val api: ReaderApi)

internal class ReaderViewModel(application: Application) : AndroidViewModel(application) {
    val store = ReaderStore(application)
    private val active = MutableStateFlow<SignedIn?>(null)
    val session = active.asStateFlow()
    val restoring = MutableStateFlow(true)
    val busy = MutableStateFlow(false)
    val notice = MutableStateFlow<String?>(null)
    val transfer = MutableStateFlow<Float?>(null)
    private val network = application.getSystemService(ConnectivityManager::class.java)
    private var operation: Job? = null
    private var expiration: Job? = null

    private val config = application.getSharedPreferences("reader-site", 0)
    val server = MutableStateFlow(config.getString("origin", null)?.let {
        Server(it, config.getString("instance", null) ?: return@let null, config.getBoolean("registration", false))
    })
    val refreshId = MutableStateFlow(0L)
    private var background: Job? = null
    private var seriesScope: kotlinx.coroutines.CompletableJob? = null
    private var controller: SeriesController? = null
    fun series(user: SignedIn): SeriesController = controller ?: run {
        val job = kotlinx.coroutines.SupervisorJob(viewModelScope.coroutineContext[Job])
        seriesScope = job
        SeriesController(getApplication(), user.account.id, user.api,
            kotlinx.coroutines.CoroutineScope(viewModelScope.coroutineContext + job)) { rejectSession(user.api, it) }
            .also { controller = it }
    }

    fun device() {
        config.edit().putBoolean("device",true).apply()
        activate(SignedIn(Account(DEVICE,"仅保存在此设备",Long.MAX_VALUE),ReaderApi()))
    }

    fun connect(address: String) = perform {
        if (active.value != null) return@perform
        val site = withContext(Dispatchers.IO) { discover(address) }
        check(config.edit().putString("origin", site.origin).putString("instance", site.instance)
            .putBoolean("registration", site.registration).commit())
        server.value = site
    }

    fun register(email: String, password: String) = perform {
        val site = server.value?.takeIf { it.registration } ?: return@perform
        withContext(Dispatchers.IO) {
            ReaderApi(server = site).json("/api/auth/register",
                org.json.JSONObject().put("email", email.trim()).put("password", password))
        }
        notice.value = "已注册，请登录"
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            viewModelScope.launch { checkOnResume() }
        }
    }
    override fun onCleared() {
        cancelBooks()
        network.unregisterNetworkCallback(callback)
        super.onCleared()
    }

    init {
        network.registerDefaultNetworkCallback(callback)
        perform {
            try {
                withContext(Dispatchers.IO){
                    getApplication<Application>().cacheDir.listFiles()?.filter {
                        it.name.startsWith("preview-") && it.lastModified()<System.currentTimeMillis()-86400000L
                    }?.forEach { it.delete() }
                }
                if (config.getBoolean("device",false)) { device(); return@perform }
                val stored = withContext(Dispatchers.IO) {
                    store.clearTemporaryBooks()
                    server.value?.let { store.vault.read(it) }
                } ?: return@perform
                activate(SignedIn(stored.first, ReaderApi(stored.second, server = checkNotNull(server.value))))
                restoring.value = false
                checkOnResume()
            } finally {
                restoring.value = false
            }
        }
    }

    fun signIn(email: String, password: String) = perform {
        val api = ReaderApi(server = checkNotNull(server.value))
        val account = try {
            withContext(Dispatchers.IO) {
                api.signIn(email.trim(), password)
                val verified = api.session() ?: throw ApiFailure(401, null)
                check(api.cookies().isNotEmpty())
                store.vault.save(verified, api.cookies(), api.server)
                verified
            }
        } catch (error: ApiFailure) {
            notice.value = when (error.code) {
                "INSTANCE_CHANGED" -> "服务器实例已更换，请重新测试连接"
                "EMAIL_NOT_VERIFIED" -> "请先验证邮箱"
                else -> if (error.status == 429) "尝试次数过多，请稍后重试" else "登录失败，请检查邮箱和密码"
            }
            return@perform
        }
        activate(SignedIn(account, api))
        update(current())
    }

    fun signOut() {
        val old = active.value ?: return
        if (busy.value) return
        perform {
            // Lock the account before performing any network work.
            background?.cancel()
            background?.join()
            seriesScope?.cancel()
            controller = null
            SeriesPlaybackService.revoke(old.account.id)
            withContext(Dispatchers.IO) { store.vault.clear() }
            expiration?.cancel()
            active.value = null
            preview?.close()
            old.api.close()
            if (old.account.id==DEVICE) { config.edit().remove("device").apply(); return@perform }
            if (network.activeNetwork == null) return@perform
            try {
                withContext(Dispatchers.IO) { ReaderApi(old.api.cookies(), server = old.api.server).signOut() }
            } catch (_: IOException) {
                // A disconnected device still signs out locally.
            }
        }
    }

    fun refresh() = perform { if (current().account.id!=DEVICE) update(current()) else notice.value="已显示本机书架" }

    fun checkOnResume() {
        val user = active.value ?: return
        user.api.local?.schedule(true)
        if (user.account.id==DEVICE) return
        refreshId.value++
        if (network.activeNetwork == null || background?.isActive == true) return
        background = viewModelScope.launch {
            try {
                if (validate(user)) {
                    controller?.retrySync()
                    withContext(Dispatchers.IO) { store.refresh(user.account, user.api) }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: ApiFailure) { rejectSession(user.api, e) }
            catch (_: Exception) { /* retain the last successful snapshot */ }
        }
    }

    private var preview: OnlinePreview? = null

    fun canPrepareOnline() = network.activeNetwork != null && !network.isActiveNetworkMetered

    fun prepareOnline(target: ReadingSelection) {
        val user = active.value ?: return
        if (!usable(target.book) || target.remote == null || !canPrepareOnline() ||
            preview?.matches(user.api, target) == true) return
        preview?.close()
        preview = OnlinePreview(viewModelScope, store, user.api, target)
    }

    suspend fun readOnline(api: ReaderApi, target: ReadingSelection, report: (Float) -> Unit,
                           display: suspend (java.io.File) -> Unit) {
        val prepared = preview
        preview = null
        if (prepared != null && prepared.matches(api, target)) {
            prepared.consume(report, display)
        } else {
            prepared?.close()
            store.withOnlineBook(api, target, report, display)
        }
    }

    fun versions(book: ShelfBook, result: (List<RemoteFile>) -> Unit) = perform {
        val user = current()
        require(user.account.id == book.owner)
        val bookId = book.bookId
        if (bookId == null) {
            result(emptyList())
            return@perform
        }
        val files = withContext(Dispatchers.IO) {
            val found = mutableListOf<RemoteFile>()
            var page = 1
            do {
                val remote = user.api.versions(bookId, page++)
                found += remote.items
            } while (page <= remote.pages)
            found.toList()
        }
        if (active.value?.api === user.api) result(files)
    }

    fun download(book: ShelfBook, remote: RemoteFile, done: () -> Unit = {}) = perform {
        val user = current()
        preview?.close()
        transfer.value = 0f
        try {
            withContext(Dispatchers.IO) {
                store.download(user.account, user.api, book, remote) { transfer.value = it }
            }
            done()
        } finally {
            transfer.value = null
        }
    }

    val drafts=MutableStateFlow<List<BookDraft>>(emptyList())
    fun cancelBooks(){
        val old=drafts.value
        drafts.value=emptyList()
        old.forEach { it.discard() }
    }
    fun replaceDraft(book:BookDraft){
        drafts.value=drafts.value.map { if(it.file==book.file)book else it }
    }
    fun prepareBooks(uris:List<Uri>) = perform {
        val user=current()
        val app=getApplication<Application>()
        val seen=mutableSetOf<String>()
        cancelBooks()
        for(uri in uris.distinct()){
            val draft=withContext(Dispatchers.IO){
                val name=fileName(app,uri,uri.lastPathSegment ?: "book.epub")
                val file=java.io.File.createTempFile("preview-","."+name.bookExt,app.cacheDir)
                try {
                    val hash=store.epub.read(uri).use{copyEpub(it,file)}
                    require(name.substringAfterLast('.',"").lowercase() in setOf("epub","mobi","pdf","zip")){"请选择 EPUB、PDF 或 MOBI 文件"}
                    require(seen.add(hash)){"本批次已包含同一文件"}
                    val info=store.inspect(file,name)
                    val book=BookDraft(user.account.id,file,name,hash,
                        info.title.ifBlank{name.substringBeforeLast('.').ifBlank{"未命名图书"}}.take(120),
                        info.author.take(100),info.intro.take(4000),info.isbn,fallback=info.title.isBlank())
                    info.cover?.let { bmp ->book.cover.outputStream().use{bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG,85,it)} }
                    book
                } catch(e:CancellationException){file.delete();throw e}
                catch(e:Exception){
                    file.delete()
                    BookDraft(user.account.id,file,name,"",name,"","","",problem=e.message?.takeIf{it.any{c->c in '一'..'龯'}} ?: "无法解析此文件")
                }
            }
            if(active.value?.api!==user.api){draft.discard();return@perform}
            drafts.value=drafts.value+draft
        }
    }

    fun confirmBooks()=perform {
        val user=current()
        val api=user.api.takeUnless{user.account.id==DEVICE}
        var added=0
        for(b in drafts.value.filter{it.hash.isNotBlank()}){
            check(b.owner==user.account.id && active.value?.api===user.api)
            try {
                withContext(Dispatchers.IO){
                    val record=store.confirm(user.account,b,api)
                    val info=org.json.JSONObject().put("category",b.category).put("isbn",b.isbn)
                    user.api.local?.let { local ->
                        if(local.get("draftInfo:"+b.hash)==null)local.put("draftInfo:"+b.hash,info)
                        val id=record.entryId
                        if(id!=null && (b.changed || b.intro.isNotBlank()) && local.get("book:"+id)==null){
                            local.save("book:"+id,info.put("title",record.title).put("author",record.author.ifBlank{"未知作者"})
                                .put("intro",b.intro).put("tags",org.json.JSONArray()))
                        }
                    }
                }
                drafts.value=drafts.value-b
                b.discard()
                added++
            }catch(e:CancellationException){throw e}
            catch(e:Exception){
                replaceDraft(b.copy(problem=if(e is ApiFailure && b.name.bookExt!="epub")"上传失败，请检查服务端是否已支持该格式" else "添加失败，可重新确认"))
                if(e is ApiFailure && e.status==401)throw e
            }
        }
        if(added>0){
            notice.value="已添加 $added 本"
            if(api!=null)try { update(user);api.local?.schedule(true) }
            catch(e:CancellationException){throw e}
            catch(_:Exception){notice.value="已上传，书架刷新失败，请重试刷新"}
        }
    }

    fun editBook(file: OfflineBook, title: String, author: String, intro: String, category:String,tags:String, done: () -> Unit) = perform {
        val user=current()
        val owner = user.account.id
        require(file.owner == owner && title.isNotBlank())
        check(store.shelf.editBook(owner, file.id, file.hash, title.trim(), author.trim(), intro.trim()) == 1)
        if(file.entryId==null) withContext(Dispatchers.IO){
            val key="draftInfo:"+file.hash
            user.api.local?.let { db->db.put(key,(db.get(key) ?: org.json.JSONObject()).put("category",category.trim())
                .put("tags",org.json.JSONArray(tags.split(',', '，').map{it.trim()}.filter{it.isNotBlank()}))) }
        }
        if(file.entryId!=null && owner!=DEVICE)withContext(Dispatchers.IO){
            user.api.local?.save("book:"+file.entryId,org.json.JSONObject().put("title",title.trim())
                .put("author",author.trim()).put("intro",intro.trim()).put("category",category.trim())
                .put("tags",org.json.JSONArray(tags.split(',', '，').map{it.trim()}.filter{it.isNotBlank()}.distinct())))
            user.api.local?.let { it.changes.value++ }
        }
        done()
        notice.value = "资料已保存"
    }

    fun upload(book: LocalBook) = perform {
        val user = current()
        require(user.account.id == book.owner)
        withContext(Dispatchers.IO) { store.upload(user.api, book) }
        try {
            update(user)
            notice.value = "EPUB 已上传到 Reader"
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (e is ApiFailure) rejectSession(user.api, e)
            notice.value = "已上传，书架刷新失败，请在书架重试刷新"
        }
    }

    fun usable(book: LocalBook) = active.value?.account?.let {
        it.id == book.owner && it.expires > System.currentTimeMillis()
    } == true

    fun rejectSession(api: ReaderApi, error: ApiFailure) {
        if (active.value?.api !== api ||
            (error.status != 401 && error.code !in setOf("UNAUTHENTICATED", "LOGIN_REQUIRED"))) return
        operation?.cancel()
        viewModelScope.launch { if (active.value?.api === api) lock() }
    }

    private suspend fun update(user: SignedIn) {
        if (validate(user)) withContext(Dispatchers.IO) { store.refresh(user.account, user.api) }
    }

    private suspend fun validate(user: SignedIn): Boolean {
        val verified = withContext(Dispatchers.IO) { user.api.session() }
        if (active.value?.api !== user.api) return false
        if (verified?.id != user.account.id) {
            lock()
            return false
        }
        withContext(Dispatchers.IO) { store.vault.save(verified, user.api.cookies(), user.api.server) }
        if (active.value?.api !== user.api) return false
        if (verified != user.account) activate(SignedIn(verified, user.api))
        return true
    }

    private suspend fun lock() {
        preview?.close()
        seriesScope?.cancel()
        controller = null
        active.value?.let { it.api.close(); SeriesPlaybackService.revoke(it.account.id) }
        active.value = null
        withContext(Dispatchers.IO) { store.vault.clear() }
        notice.value = "会话已结束，请重新登录"
    }

    private fun activate(user: SignedIn) {
        cancelBooks()
        expiration?.cancel()
        if (user.api.local==null) user.api.local = LocalLibrary(getApplication(), user.account.id,
            user.api.takeUnless { user.account.id==DEVICE })
        user.api.local?.let(::scheduleFeeds)
        if(user.account.id==DEVICE) user.api.local?.let { db ->
            viewModelScope.launch(Dispatchers.IO) { runCatching { db.maintainCache() } }
        }
        user.api.local?.schedule(true)
        active.value = user
        series(user).retrySync()
        if (user.account.id==DEVICE) return
        expiration = viewModelScope.launch {
            delay((user.account.expires - System.currentTimeMillis()).coerceAtLeast(0))
            if (active.value == user) {
                operation?.cancel()
                lock()
            }
        }
    }

    private fun current() = checkNotNull(active.value)

    private fun perform(showErrors: Boolean = true, work: suspend () -> Unit) {
        if (operation?.isActive == true || busy.value) return
        busy.value = true
        if (showErrors) notice.value = null
        operation = viewModelScope.launch {
            try {
                work()
            } catch (error: CancellationException) {
                throw error
            } catch (error: ApiFailure) {
                if (error.status == 401 || error.code == "UNAUTHENTICATED" || error.code == "LOGIN_REQUIRED") lock()
                else if (showErrors) notice.value = when {
                    error.status == 429 -> "请求较多，请稍后重试"
                    error.status == 403 -> "Reader 暂时无法访问这项内容"
                    else -> "Reader 服务暂时不可用，请稍后重试"
                }
            } catch (error: IOException) {
                if (showErrors) notice.value = error.message?.takeIf { it.any { char -> char in '一'..'龯' } }
                    ?: "连接暂时不可用，已下载的书仍可阅读"
            } catch (_: Exception) {
                if (showErrors) notice.value = "暂时无法完成操作，请重试"
            } finally {
                busy.value = false
                restoring.value = false
            }
        }
    }
}
