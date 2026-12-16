package top.yuxingyizhou.reader

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class SeriesResume(val series: String, val seriesTitle: String, val chapter: SeriesChapter,
                                 val kind: SeriesKind)
internal data class SeriesConflict(val local: SeriesProgress, val cloud: SeriesProgress?, val fileChanged: Boolean)
internal data class SeriesState(val items: List<SeriesSummary> = emptyList(), val detail: SeriesDetail? = null,
                                val inDirectory: Boolean = false,
                                val lesson: SeriesChapter? = null, val highlighted: String? = null,
                                val resume: SeriesResume? = null, val loading: Boolean = true,
                                val indexMessage: String? = null,
                                val error: String? = null, val progress: Map<String, SeriesProgress> = emptyMap(),
                                val failures: Map<String, String> = emptyMap(), val conflicts: Map<String, SeriesConflict> = emptyMap()) {
    val syncError get() = failures.values.firstOrNull()
}

internal class SeriesController(context: Context, val owner: String, reader: ReaderApi,
                                private val scope: CoroutineScope, private val reject: (ApiFailure) -> Unit) {
    val api = SeriesApi(context, owner, reader)
    private val preferences = context.getSharedPreferences("series-progress", Context.MODE_PRIVATE)
    private val ownerKey = if (api.local==null) "$owner:" else "device:$owner:"
    private val mutable = MutableStateFlow(SeriesState())
    val state = mutable.asStateFlow()
    private var loadJob: Job? = null
    private var started = false
    private var target: Pair<String?, SeriesKind?> = null to null
    private var directoryId: String? = null
    private data class Write(var known: SeriesProgress, var pending: SeriesProgress? = null,
                             var running: Boolean = false, var conflict: Boolean = false,
                             var fileChanged: Boolean = false)
    private val writes = mutableMapOf<String, Write>()
    private val resetPdf = mutableSetOf<String>()
    fun consumePdfReset(asset: SeriesAsset) = resetPdf.remove(asset.key)

    private inline fun update(block: (SeriesState) -> SeriesState) { mutable.value = block(mutable.value) }

    fun start() {
        if (started) return
        started = true
        home()
    }

    fun home(force: Boolean = false) {
        directoryId = null
        update { it.copy(detail = null, inDirectory = false, lesson = null, highlighted = null, loading = true, error = null) }
        runLoad("无法加载专栏，请重试") {
            val index = withContext(Dispatchers.IO) { api.list(force = force) }
            val items = index.items
            update { it.copy(items = items, loading = false, indexMessage = index.message, resume = it.resume?.takeIf { recent ->
                items.any { item -> item.id == recent.series }
            }) }
            val pointer = preferences.getString(ownerKey + "recent", null)?.split(':') ?: return@runLoad
            if (pointer.size != 3 || items.none { it.id == pointer[0] }) return@runLoad
            val detail = try {
                withContext(Dispatchers.IO) { api.detail(pointer[0]) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ApiFailure) reject(failure)
                return@runLoad
            }
            val chapter = detail.chapters.firstOrNull { it.id == pointer[1] } ?: return@runLoad
            val kind = SeriesKind.entries.firstOrNull { it.wire == pointer[2] } ?: return@runLoad
            if (chapter.available.none { it.kind == kind }) return@runLoad
            mergeProgress(detail)
            update { it.copy(resume = SeriesResume(detail.id, detail.title, chapter, kind)) }
        }
    }

    fun directory(id: String, openChapter: String? = null, preferred: SeriesKind? = null) {
        directoryId = id
        target = openChapter to preferred
        update { it.copy(detail = null, inDirectory = true, lesson = null, loading = true, error = null) }
        runLoad("无法加载目录，请重试") {
            val detail = withContext(Dispatchers.IO) { api.detail(id) }
            mergeProgress(detail)
            update { it.copy(detail = detail, highlighted = openChapter ?: it.resume?.chapter?.id, loading = false) }
            detail.chapters.firstOrNull { it.id == openChapter }?.let { open(it, preferred) }
        }
    }

    fun retry() {
        val id = directoryId
        if (id == null) home() else directory(id, target.first, target.second)
    }

    fun open(chapter: SeriesChapter, preferred: SeriesKind? = null) {
        val asset = chapter.available.firstOrNull { it.kind == preferred } ?: chapter.available.firstOrNull() ?: return
        remember(chapter, asset.kind)
        update { it.copy(lesson = chapter, highlighted = chapter.id) }
    }

    fun remember(chapter: SeriesChapter, kind: SeriesKind, source: SeriesDetail? = mutable.value.detail) {
        val detail = source ?: return
        if (detail.chapters.none { it.id == chapter.id }) return
        preferences.edit().putString(ownerKey + "recent", "${detail.id}:${chapter.id}:${kind.wire}").apply()
        update { it.copy(resume = SeriesResume(detail.id, detail.title, chapter, kind)) }
    }

    fun highlight(chapter: SeriesChapter) { update { it.copy(highlighted = chapter.id) } }

    fun mediaError(failure: Exception, fallback: String): String {
        if (failure is ApiFailure) reject(failure)
        return seriesProblem(failure, fallback)
    }

    fun closeLesson() {
        flushAll()
        update { it.copy(lesson = null) }
    }

    fun value(asset: SeriesAsset) = mutable.value.progress[asset.key] ?: asset.progress

    fun save(asset: SeriesAsset, position: Double, complete: Boolean, pageOffset: Double? = null,
             syncScope: CoroutineScope = scope) {
        val slot = writes.getOrPut(asset.key) { Write(asset.progress) }
        if (slot.fileChanged || (assets[asset.key]?.fileVersion ?: asset.fileVersion) != asset.fileVersion) return
        val old = slot.pending ?: slot.known
        val offset = pageOffset ?: old.pageOffset?.takeIf { old.position == position }
        if (old.position == position && old.complete == complete && old.pageOffset == offset) return
        val pending = SeriesProgress(position, complete, if (slot.conflict) old.revision else slot.known.revision, offset)
        slot.pending = pending
        persist(asset, pending)
        publish(asset, pending)
        if (slot.conflict) {
            val conflict = mutable.value.conflicts[asset.key]
            showConflict(asset, pending, conflict?.cloud, false)
        }
        flush(asset, slot, syncScope)
    }

    private val assets = mutableMapOf<String, SeriesAsset>()
    private val catalogs = mutableMapOf<String, String>()
    fun flushAll() { assets.values.forEach { asset -> writes[asset.key]?.let { flush(asset, it) } } }

    private var replay: Job? = null

    fun retrySync() {
        flushAll()
        if (replay?.isActive == true) return
        val pending = preferences.all.mapNotNull { (key, raw) ->
            val prefix = ownerKey + "pending:"
            if (!key.startsWith(prefix)) return@mapNotNull null
            val media = key.removePrefix(prefix)
            if (writes[media]?.let { !it.conflict } == true) return@mapNotNull null
            val id = catalogs[media] ?: runCatching { JSONObject(raw as String).getString("series") }.getOrNull()
            id?.let { it to media }
        }.groupBy({ it.first }, { it.second })
        replay = scope.launch {
            for ((id, keys) in pending) {
                try {
                    val detail = withContext(Dispatchers.IO) { api.detail(id, fresh = true) }
                    mergeProgress(detail)
                    if (directoryId == id) update { it.copy(detail = detail) }
                    val available = detail.chapters.flatMap(SeriesChapter::available).map { it.key }.toSet()
                    for (key in keys - available) fail(key, "原章节已不可用，进度仍保留在本机")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    for (key in keys) fail(key, mediaError(failure, "无法同步进度，请重试"))
                }
            }
        }
    }

    private fun fail(key: String, reason: String) {
        update { it.copy(failures = it.failures + (key to reason)) }
    }

    fun resolveConflict(asset: SeriesAsset, keepLocal: Boolean): SeriesProgress? {
        val latest = assets[asset.key] ?: return null
        val slot = writes[asset.key] ?: return null
        val choice = mutable.value.conflicts[asset.key] ?: return null
        val cloud = choice.cloud ?: return null
        if (keepLocal && choice.fileChanged) return null
        slot.conflict = false
        slot.fileChanged = false
        slot.known = cloud
        slot.pending = if (keepLocal) choice.local.copy(revision = cloud.revision) else null
        update { it.copy(conflicts = it.conflicts - asset.key, failures = it.failures - asset.key) }
        val pending = slot.pending
        if (pending == null) preferences.edit().remove(ownerKey + "pending:${asset.key}").apply()
        else persist(latest, pending)
        if (!keepLocal) {
            if (asset.kind == SeriesKind.PDF) resetPdf.add(asset.key)
            update { current -> current.copy(lesson = current.lesson?.let { lesson ->
                if (lesson.id != asset.chapter) lesson
                else if (asset.kind == SeriesKind.PDF) lesson.copy(pdf = latest) else lesson.copy(audio = latest)
            }) }
        }
        publish(latest, pending ?: cloud)
        flush(latest, slot)
        return pending ?: cloud
    }

    private fun mergeProgress(detail: SeriesDetail) {
        detail.chapters.flatMap(SeriesChapter::available).forEach { item ->
            assets[item.key] = item
            catalogs[item.key] = detail.id
            val slot = writes[item.key]
            if (slot != null && item.progress.revision < slot.known.revision && !slot.conflict) return@forEach
            if (slot == null || !slot.running && (slot.conflict || slot.pending == null || item.progress.revision > slot.known.revision)) {
                val known = withLocalAnchor(item)
                val pending = savedPending(item)
                val fileChanged = pending != null && pendingFileChanged(item)
                val conflict = pending != null && (fileChanged || pending.revision != known.revision || slot?.conflict == true)
                val merged = Write(known, pending, conflict = conflict, fileChanged = fileChanged)
                writes[item.key] = merged
                publish(item, if (fileChanged) known else pending ?: known)
                if (conflict) {
                    val cloud = known.takeIf { fileChanged || pending.revision != known.revision }
                    showConflict(item, pending, cloud, fileChanged)
                } else if (pending != null) flush(item, merged)
            }
        }
    }

    private fun showConflict(asset: SeriesAsset, local: SeriesProgress, cloud: SeriesProgress?, fileChanged: Boolean) {
        update { it.copy(conflicts = it.conflicts + (asset.key to SeriesConflict(local, cloud, fileChanged))) }
    }

    private fun flush(asset: SeriesAsset, slot: Write, syncScope: CoroutineScope = scope) {
        if (slot.running || slot.conflict || slot.pending == null || syncScope.coroutineContext[Job]?.isActive == false) return
        slot.running = true
        syncScope.launch {
            try {
                while (slot.pending != null) {
                    val pending = checkNotNull(slot.pending)
                    val response = withContext(Dispatchers.IO) { api.save(asset, pending.copy(revision = slot.known.revision)) }
                    val saved = response.copy(pageOffset = response.pageOffset ?: pending.pageOffset)
                    saved.pageOffset?.let { offset ->
                        preferences.edit().putString(ownerKey + "anchor:${asset.key}",
                            "${saved.revision}:${saved.position}:$offset").apply()
                    }
                    slot.known = saved
                    if (slot.pending == pending) {
                        slot.pending = null
                        preferences.edit().remove(ownerKey + "pending:${asset.key}").apply()
                        publish(asset, saved)
                    } else {
                        slot.pending = slot.pending?.copy(revision = saved.revision)
                        slot.pending?.let { persist(asset, it) }
                    }
                }
                update { it.copy(failures = it.failures - asset.key) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ApiFailure) reject(failure)
                if (failure is ApiFailure && failure.code == "REVISION_CONFLICT") {
                    slot.conflict = true
                    slot.pending?.let { showConflict(asset, it, null, false) }
                    val catalog = catalogs[asset.key]
                    if (catalog != null) syncScope.launch {
                        try {
                            val detail = withContext(Dispatchers.IO) { api.detail(catalog, fresh = true) }
                            mergeProgress(detail)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            if (failure is ApiFailure) reject(failure)
                        }
                    }
                }
                fail(asset.key, seriesProblem(failure, "进度已暂存，联网后可重试同步"))
            } finally {
                slot.running = false
            }
        }
    }

    private fun publish(asset: SeriesAsset, value: SeriesProgress) {
        update { it.copy(progress = it.progress + (asset.key to value)) }
    }

    private fun persist(asset: SeriesAsset, value: SeriesProgress) {
        val data = JSONObject().put("series", catalogs[asset.key]).put("position", value.position).put("complete", value.complete)
            .put("revision", value.revision).put("pageOffset", value.pageOffset).put("fileVersion", asset.fileVersion)
        preferences.edit().putString(ownerKey + "pending:${asset.key}", data.toString()).apply()
    }

    private fun savedPending(asset: SeriesAsset): SeriesProgress? = runCatching {
        val data = JSONObject(preferences.getString(ownerKey + "pending:${asset.key}", null) ?: return null)
        SeriesProgress(data.getDouble("position"), data.getBoolean("complete"), data.getLong("revision"),
            data.optDouble("pageOffset", Double.NaN).takeIf { it in 0.0..1.0 })
    }.getOrNull()

    private fun pendingFileChanged(asset: SeriesAsset): Boolean {
        if (asset.fileVersion == 0L) return false
        val raw = preferences.getString(ownerKey + "pending:${asset.key}", null) ?: return false
        val version = JSONObject(raw).optLong("fileVersion")
        return version != 0L && version != asset.fileVersion
    }

    private fun withLocalAnchor(asset: SeriesAsset): SeriesProgress {
        val progress = asset.progress
        if (asset.kind != SeriesKind.PDF || progress.pageOffset != null) return progress
        val stored = preferences.getString(ownerKey + "anchor:${asset.key}", null)?.split(':') ?: return progress
        if (stored.size != 3 || stored[0].toLongOrNull() != progress.revision ||
            stored[1].toDoubleOrNull() != progress.position) return progress
        return progress.copy(pageOffset = stored[2].toDoubleOrNull()?.takeIf { it in 0.0..1.0 })
    }

    private fun runLoad(fallback: String, block: suspend () -> Unit) {
        loadJob?.cancel()
        loadJob = scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ApiFailure) reject(failure)
                update { it.copy(loading = false, error = seriesProblem(failure, fallback)) }
            }
        }
    }
}
