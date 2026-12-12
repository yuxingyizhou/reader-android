package top.yuxingyizhou.reader

import android.app.Application
import android.net.ConnectivityManager
import android.net.Uri
import android.os.SystemClock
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
    private var lastCheck: Long? = null

    init {
        perform {
            try {
                val stored = withContext(Dispatchers.IO) {
                    store.clearTemporaryBooks()
                    store.vault.read()
                } ?: return@perform
                activate(SignedIn(stored.first, ReaderApi(stored.second)))
                restoring.value = false
                if (network.activeNetwork != null) update(current())
            } finally {
                restoring.value = false
            }
        }
    }

    fun signIn(email: String, password: String) = perform {
        val api = ReaderApi()
        val account = try {
            withContext(Dispatchers.IO) {
                api.signIn(email.trim(), password)
                val verified = api.session() ?: throw ApiFailure(401, null)
                check(api.cookies().isNotEmpty())
                store.vault.save(verified, api.cookies())
                verified
            }
        } catch (error: ApiFailure) {
            notice.value = when (error.code) {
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
            SeriesPlaybackService.revoke(old.account.id)
            withContext(Dispatchers.IO) { store.vault.clear() }
            expiration?.cancel()
            active.value = null
            if (network.activeNetwork == null) return@perform
            try {
                withContext(Dispatchers.IO) { old.api.signOut() }
            } catch (_: IOException) {
                // A disconnected device still signs out locally.
            }
        }
    }

    fun refresh() = perform { update(current()) }

    fun checkOnResume() {
        val user = active.value ?: return
        if (busy.value) return
        if (user.account.expires <= System.currentTimeMillis()) {
            perform { lock() }
        } else if (network.activeNetwork != null &&
            (lastCheck == null || SystemClock.elapsedRealtime() - checkNotNull(lastCheck) > 120_000)) {
            perform(showErrors = false) { validate(current()) }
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

    fun download(book: ShelfBook, remote: RemoteFile) = perform {
        val user = current()
        transfer.value = 0f
        try {
            withContext(Dispatchers.IO) {
                store.download(user.account, user.api, book, remote) { transfer.value = it }
            }
        } finally {
            transfer.value = null
        }
    }

    fun import(uri: Uri, name: String) = perform {
        val user = current()
        withContext(Dispatchers.IO) { store.import(user.account, uri, name) }
        notice.value = "EPUB 已加入本机书架"
    }

    fun upload(book: LocalBook) = perform {
        val user = current()
        require(user.account.id == book.owner)
        withContext(Dispatchers.IO) { store.upload(user.api, book) }
        update(user)
        notice.value = "EPUB 已上传到 Reader"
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
        lastCheck = SystemClock.elapsedRealtime()
        val verified = withContext(Dispatchers.IO) { user.api.session() }
        if (active.value?.api !== user.api) return false
        if (verified?.id != user.account.id) {
            lock()
            return false
        }
        withContext(Dispatchers.IO) { store.vault.save(verified, user.api.cookies()) }
        if (verified != user.account) activate(SignedIn(verified, user.api))
        return true
    }

    private suspend fun lock() {
        active.value?.let { SeriesPlaybackService.revoke(it.account.id) }
        active.value = null
        withContext(Dispatchers.IO) { store.vault.clear() }
        notice.value = "会话已结束，请重新登录"
    }

    private fun activate(user: SignedIn) {
        expiration?.cancel()
        active.value = user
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
