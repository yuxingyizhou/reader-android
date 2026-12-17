package top.yuxingyizhou.reader

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal enum class RssFilter(val label: String) { ALL("全部"), UNREAD("未读"), STARRED("收藏") }

internal data class RssSlice(val entries: List<RssEntry>, val next: RssCursor?, val stale: Boolean, val supplemented: Boolean = false)
internal data class RssOpml(val text: String, val filename: String, val keepGroups: Boolean,
                            val preview: RssOpmlPreview? = null)

internal data class RssState(
    val sources: List<RssSource> = emptyList(),
    val slices: Map<String, RssSlice> = emptyMap(),
    val failed: Set<String> = emptySet(),
    val filter: RssFilter = RssFilter.ALL,
    val sourceId: String? = null,
    val saved: List<RssEntry> = emptyList(),
    val savedMore: Boolean = false,
    val limit: Int = 35,
    val overrides: Map<String, RssMark> = emptyMap(),
    val selected: RssEntry? = null,
    val loading: Boolean = false,
    val detailLoading: Boolean = false,
    val changing: Boolean = false,
    val listError: String? = null,
    val detailError: String? = null,
    val dialogBusy: Boolean = false,
    val dialogError: String? = null,
    val opml: RssOpml? = null,
    val message: String? = null
) {
    fun mark(entry: RssEntry) = overrides[entry.key] ?: entry.mark
    fun activeSources() = sources.filter { !it.paused && it.url != null && (sourceId == null || it.id == sourceId) }
    fun outstanding() = activeSources().mapNotNull { slices[it.id]?.next?.let { cursor -> it.id to cursor } }
    fun entries(): List<RssEntry> {
        if (filter == RssFilter.STARRED) return saved.filter { mark(it).starred }
        val visibleSources = activeSources().mapNotNull { slices[it.id] }
        val edge = outstanding().filterNot { (id, _) -> id in failed }.maxOfOrNull { (_, cursor) -> cursor.date }
        return visibleSources.asSequence().flatMap { it.entries.asSequence() }
            .filter { edge == null || it.article.timestamp >= edge }
            .filter { filter != RssFilter.UNREAD || !mark(it).read }
            .sortedWith(compareByDescending<RssEntry> { it.article.timestamp }.thenBy(RssEntry::key))
            .take(limit + 1).toList()
    }
}

// Only confirmed writes and fresh snapshots enter this account-local store.
internal class ArticleMarks {
    private val listeners = mutableListOf<(RssEntry, RssMark) -> Unit>()
    private val revisions = mutableMapOf<String, Long>()
    var clock = 0L
        private set
    fun observe(listener: (RssEntry, RssMark) -> Unit) { listeners.add(listener) }
    fun publish(entry: RssEntry, mark: RssMark, since: Long = clock) {
        if ((revisions[entry.key] ?: 0L) > since) return
        revisions[entry.key] = ++clock
        listeners.forEach { it(entry, mark) }
    }
}

internal class RssController(
    readerApi: ReaderApi,
    private val scope: CoroutineScope,
    private val marks: ArticleMarks = ArticleMarks(),
    private val reject: (ApiFailure) -> Unit
) {
    private val api = RssApi(readerApi)
    val local get() = api.local
    fun reload() = loadFirst(false)
    private val mutable = MutableStateFlow(RssState())
    val state = mutable.asStateFlow()
    private var started = false
    private var listJob: Job? = null
    private var articleJob: Job? = null
    private var savedPage = 0
    private val requests = Dispatchers.IO.limitedParallelism(4)

    private val current get() = mutable.value
    private fun update(change: (RssState) -> RssState) { mutable.value = change(current) }

    init { marks.observe(::applyMark) }
    private var retryAction: (() -> Unit)? = null
    fun retryDetail() { retryAction?.invoke() }

    fun start() {
        if (started) return
        started = true
        loadFirst(false)
    }

    fun refresh() { local?.syncAccount(); loadFirst(true) }

    fun reloadFavorites() {
        update { it.copy(filter = RssFilter.STARRED) }
        launchList { loadSaved(1) }
    }

    fun retrySources() = launchList {
        loadFeeds(current.activeSources().filter { it.id in current.failed || current.slices[it.id]?.stale == true },
            front = true, refresh = true)
    }

    private fun loadFirst(refresh: Boolean) = launchList {
        val sources = withContext(requests) { api.sources() }
        val existing = sources.map { it.id }.toSet()
        update {
            it.copy(sources = sources, slices = it.slices.filterKeys(existing::contains),
                failed = emptySet(), sourceId = it.sourceId?.takeIf(existing::contains))
        }
        if (current.filter == RssFilter.STARRED) loadSaved(1)
        else {
            loadFeeds(current.activeSources(), front = true, refresh = refresh)
            val db = local
            if (!refresh && db!=null) {
                val active=current.activeSources()
                val due=withContext(requests) { active.filter(db::due) }
                if (due.isNotEmpty()) loadFeeds(due,front=true,refresh=true)
            }
        }
    }

    fun filter(filter: RssFilter) {
        if (filter == current.filter) return
        update { it.copy(filter = filter, limit = 35) }
        launchList {
            if (current.sources.isEmpty() && filter != RssFilter.STARRED) {
                val sources = withContext(requests) { api.sources() }
                update { it.copy(sources = sources) }
            }
            if (filter == RssFilter.STARRED) loadSaved(1)
            else loadFeeds(current.activeSources().filter { it.id !in current.slices }, front = true)
        }
    }

    fun source(id: String?) {
        if (id == current.sourceId) return
        update { it.copy(sourceId = id, filter = RssFilter.ALL, limit = 35) }
        launchList { loadFeeds(current.activeSources().filter { it.id !in current.slices }, front = true) }
    }

    fun more() {
        if (current.loading) return
        if (current.filter == RssFilter.STARRED) {
            if (current.savedMore) launchList { loadSaved(savedPage + 1) }
            return
        }
        update { it.copy(limit = it.limit + 35) }
        launchList {
            // Each source is already date ordered. Only fetch the pages that block the merged order.
            repeat(4) {
                if (current.entries().size >= current.limit) return@launchList
                val pending = current.outstanding().filterNot { (id, _) -> id in current.failed }
                val edge = pending.maxOfOrNull { (_, cursor) -> cursor.date } ?: return@launchList
                val ids = pending.filter { (_, cursor) -> cursor.date == edge }.map { it.first }.toSet()
                loadFeeds(current.activeSources().filter { it.id in ids }, front = false)
            }
        }
    }

    private fun launchList(action: suspend () -> Unit) {
        listJob?.cancel()
        update { it.copy(loading = true, listError = null) }
        listJob = scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                update { it.copy(listError = error(failure)) }
            } finally {
                if (kotlin.coroutines.coroutineContext[Job]?.isCancelled != true) update { it.copy(loading = false) }
            }
        }
    }

    private suspend fun loadSaved(page: Int) {
        val snapshot = marks.clock
        val (saved, more) = withContext(requests) { api.saved(page) }
        savedPage = page

        update {
            it.copy(saved = if (page == 1) saved else (it.saved + saved).distinctBy(RssEntry::key),
                savedMore = more)
        }
        saved.forEach { marks.publish(it, it.mark, snapshot) }
    }

    private suspend fun loadFeeds(sources: List<RssSource>, front: Boolean, refresh: Boolean = false) = coroutineScope {
        sources.map { source -> async {
            val cursor = if (front) null else current.slices[source.id]?.next
            try {
                val snapshot = marks.clock
                val slice = withContext(requests) {
                    val page = api.feed(checkNotNull(source.url), cursor, refresh)
                    RssSlice(api.entries(source, page), page.next?.takeIf { it != cursor }, page.stale, page.supplemented)
                }
                update { before ->
                    val entries = if (front) slice.entries else
                        (before.slices[source.id]?.entries.orEmpty() + slice.entries).distinctBy(RssEntry::key)
                    before.copy(slices = before.slices + (source.id to slice.copy(entries = entries)),
                        failed = before.failed - source.id)
                }
                if (!slice.stale) slice.entries.forEach { marks.publish(it, it.mark, snapshot) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ApiFailure) reject(failure)
                update { it.copy(failed = it.failed + source.id) }
            }
        } }.awaitAll()
        Unit
    }

    fun open(entry: RssEntry) {
        retryAction = { open(entry) }
        articleJob?.cancel()
        update { it.copy(selected = entry.copy(mark = it.mark(entry)), detailLoading = true, detailError = null) }
        articleJob = scope.launch {
            var detail = entry
            var failure: String? = null
            try {
                val snapshot = marks.clock
                detail = withContext(requests) { api.detail(entry) }
                marks.publish(detail, detail.mark, snapshot)
                update { if (it.selected?.key == entry.key) it.copy(selected = detail) else it }
                if (!detail.archived) {
                    retryAction = { change(detail, null) }
                    val mark = withContext(requests) { api.change(detail, opened = true) }
                    marks.publish(detail, mark)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (problem: Exception) {
                val reason = error(problem)
                failure = if (detail !== entry) "已读状态未同步，点此重试" else reason
            } finally {
                if (current.selected?.key == entry.key && kotlin.coroutines.coroutineContext[Job]?.isCancelled != true) {
                    update { it.copy(detailLoading = false, detailError = failure) }
                }
            }
        }
    }

    fun close() {
        articleJob?.cancel()
        update { it.copy(selected = null, detailLoading = false, detailError = null) }
    }

    fun star() {
        val ref = current.selected ?: return
        if (current.changing || current.detailLoading) return
        change(ref, !current.mark(ref).starred)
    }

    private fun change(ref: RssEntry, starred: Boolean?) {
        if (current.selected?.key != ref.key || current.changing) return
        retryAction = { change(ref, starred) }
        update { it.copy(changing = true, detailError = null) }
        scope.launch {
            try {
                val mark = withContext(requests) { if (starred == null) api.change(ref, opened = true) else api.change(ref, starred = starred) }
                marks.publish(ref, mark)
                if (ref.archived && !mark.starred && current.selected?.key == ref.key) close()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val message = error(failure)
                update { if (it.selected?.key == ref.key) it.copy(detailError = if (starred == null) "已读状态未同步，点此重试" else "收藏操作失败。$message")
                    else it.copy(message = message) }
            } finally {
                update { it.copy(changing = false) }
            }
        }
    }

    private fun applyMark(entry: RssEntry, mark: RssMark) = update {
        val updated = entry.copy(mark = mark)
        val saved = if (mark.starred && it.saved.none { item -> item.key == entry.key }) listOf(updated) + it.saved
            else it.saved.map { item -> if (item.key == entry.key) item.copy(mark = mark) else item }
        it.copy(overrides = it.overrides + (entry.key to mark), saved = saved,
            selected = it.selected?.let { item -> if (item.key == entry.key) item.copy(mark = mark) else item })
    }

    fun readOpml(context: Context, uri: Uri, filename: String) = dialog {
        val text = withContext(requests) {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val bytes = ByteArray(OPML_LIMIT + 1)
                var size = 0
                while (size < bytes.size) {
                    val count = input.read(bytes, size, bytes.size - size)
                    if (count < 0) break
                    size += count
                }
                if (size > OPML_LIMIT) throw IOException("OPML 文件最多 1 MiB")
                bytes.decodeToString(0, size, throwOnInvalidSequence = true).removePrefix("\uFEFF")
            } ?: throw IOException("无法读取 OPML 文件")
        }
        update { it.copy(opml = RssOpml(text, filename, true)) }
        previewOpml(true)
    }

    fun keepGroups(keep: Boolean) = dialog { previewOpml(keep) }

    private suspend fun previewOpml(keep: Boolean) {
        val input = current.opml ?: return
        update { it.copy(opml = input.copy(keepGroups = keep, preview = null)) }
        val preview = withContext(requests) { api.opmlPreview(input.text, keep) }
        update { it.copy(opml = input.copy(keepGroups = keep, preview = preview)) }
    }

    fun importOpml(done: () -> Unit) = dialog {
        val input = current.opml ?: return@dialog
        if ((input.preview?.valid ?: 0) == 0) return@dialog
        val result = withContext(requests) { api.importOpml(input.text, input.keepGroups) }
        update { it.copy(opml = null, filter = RssFilter.ALL, sourceId = null, limit = 35,
            message = "已导入 ${result.added} 个订阅源 · 跳过 ${result.skipped} 个 · 无效 ${result.invalid} 个") }
        done()
        loadFirst(false)
    }

    fun clearDialog() { if (!current.dialogBusy) update { it.copy(opml = null, dialogError = null) } }
    fun clearMessage() { update { it.copy(message = null) } }

    fun add(address: String, done: () -> Unit) = dialog {
        val url = webAddress(address.trim())?.takeIf { it.startsWith("https://") }
            ?: throw IOException("请输入公开的 HTTPS RSS 或 Atom 地址")
        val result = withContext(requests) { api.feed(url) }
        if (current.sources.any { it.url == result.url }) throw IOException("已订阅这个来源")
        val source = withContext(requests) { api.addSource(result) }
        update { it.copy(sourceId = source.id, filter = RssFilter.ALL, limit = 35, message = "已订阅 ${source.title}") }
        done()
        loadFirst(false)
    }

    private fun dialog(action: suspend () -> Unit) {
        if (current.dialogBusy) return
        update { it.copy(dialogBusy = true, dialogError = null) }
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                update { it.copy(dialogError = error(failure)) }
            } finally {
                update { it.copy(dialogBusy = false) }
            }
        }
    }

    private fun error(problem: Exception): String {
        if (problem is ApiFailure) {
            reject(problem)
            return when (problem.code) {
                "OPML_INVALID" -> "文件不是有效的 OPML"
                "OPML_TOO_LARGE" -> "OPML 超出导入上限"
                "RSS_TIMEOUT" -> "订阅源连接超时，请重试"
                "RATE_LIMITED" -> "请求较多，请稍后重试"
                "INVALID_INPUT", "RSS_INVALID" -> "请检查订阅源地址或文件内容"
                "NOT_FOUND" -> "暂时找不到文章正文，可打开原文"
                else -> "Reader 暂时无法完成请求，请重试"
            }
        }
        return problem.message?.takeIf { it.any { char -> char in '一'..'龯' } }
            ?: "连接暂时不可用，请检查网络后重试"
    }
}
