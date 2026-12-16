package top.yuxingyizhou.reader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SeriesIcon() {
    val color = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val unit = size.width / 24
        val stroke = Stroke(1.65f * unit)
        drawRoundRect(color, Offset(3 * unit, 4 * unit), Size(18 * unit, 16 * unit),
            CornerRadius(2 * unit), style = stroke)
        drawLine(color, Offset(8 * unit, 4 * unit), Offset(8 * unit, 20 * unit), stroke.width)
        listOf(9f, 13f, 17f).forEach { y ->
            drawLine(color, Offset(11 * unit, y * unit), Offset(17 * unit, y * unit), stroke.width)
        }
    }
}

@Composable
private fun SeriesHeading(title: String, back: (() -> Unit)? = null, action: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = if (back == null) 20.dp else 4.dp, end = 12.dp, top = 8.dp,
        bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
        Text(title, Modifier.weight(1f), style = if (back == null) MaterialTheme.typography.headlineMedium
            else MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        action()
    }
}

@Composable
internal fun SeriesBrowse(state: SeriesState, audioState: SeriesAudioState, controller: SeriesController,
                          audio: SeriesAudio, list: LazyListState, query: String, onQuery: (String) -> Unit,
                          open: (String, String?, SeriesKind?) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        SeriesHeading(state.detail?.title ?: "专栏", if (state.inDirectory) ({ controller.home() }) else null) {
            if (!state.inDirectory) controller.api.local?.let { OpenListSetup(it,controller) }
            if (!state.inDirectory) TextButton({ controller.home(force = true) }, enabled = !state.loading) { Text("刷新") }
        }
        if (!state.inDirectory) state.indexMessage?.let {
            Text(it, Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        val problem = state.error
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                state.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                problem != null -> Column(Modifier.align(Alignment.Center).padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(problem)
                    TextButton(controller::retry) { Text("重试") }
                }
                state.detail == null -> SeriesCatalog(state, open)
                else -> SeriesDirectory(state, audioState, controller, audio, list, query, onQuery)
            }
        }
        audioState.chapter?.let { SeriesAudioBar(it, audioState, state, controller, audio) }
    }
}

@Composable
private fun SeriesCatalog(state: SeriesState, open: (String, String?, SeriesKind?) -> Unit) {
    LazyColumn(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp)) {
        state.resume?.let { recent ->
            item {
                val asset = recent.chapter.available.first { it.kind == recent.kind }
                val value = state.progress[asset.key] ?: asset.progress
                val location = when {
                    value.position <= 0 -> "尚未开始"
                    asset.kind == SeriesKind.PDF -> "PDF 第 ${value.position.toInt()} 页"
                    else -> "音频 ${seriesTimestamp(value.position)}"
                }
                Surface(onClick = { open(recent.series, recent.chapter.id, recent.kind) },
                    color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("继续读听", style = MaterialTheme.typography.labelLarge)
                        Text(recent.chapter.title, style = MaterialTheme.typography.titleMedium)
                        Text("${recent.seriesTitle} · $location", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Spacer(Modifier.height(22.dp))
            }
        }
        if (state.items.isEmpty()) {
            item { Text("还没有专栏，点击 OpenList 添加专栏目录。", Modifier.padding(vertical = 16.dp)) }
        } else {
            item { Text("全部专栏", Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.titleMedium) }
            items(state.items, key = { it.id }) { item ->
                Row(Modifier.fillMaxWidth().clickable { open(item.id, null, null) }.padding(vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    SeriesIcon()
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(item.title, style = MaterialTheme.typography.titleMedium)
                        if (item.author.isNotBlank()) Text(item.author, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Text("已完成 ${item.completed} / ${item.chapters} 讲",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

@Composable
private fun SeriesDirectory(state: SeriesState, audioState: SeriesAudioState, controller: SeriesController,
                            audio: SeriesAudio, list: LazyListState, query: String, onQuery: (String) -> Unit) {
    val detail = checkNotNull(state.detail)
    val term = query.trim()
    val chapters = remember(detail, term) {
        val number = term.removePrefix("第").removeSuffix("讲").trim().toIntOrNull()
        detail.chapters.filter { term.isEmpty() || it.title.contains(term, ignoreCase = true) ||
            number != null && it.number == number }
    }
    Column(Modifier.fillMaxSize()) {
        if (detail.author.isNotBlank()) Text(detail.author, Modifier.padding(start = 20.dp, bottom = 4.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(query, onQuery, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
            singleLine = true, label = { Text("搜索章节编号或标题") }, leadingIcon = { Icon(Icons.Default.Search, null) },
            shape = RoundedCornerShape(14.dp))
        if (chapters.isEmpty()) Text(if (term.isEmpty()) "暂无章节" else "没有匹配的章节", Modifier.padding(20.dp))
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(12.dp, 6.dp)) {
            items(chapters, key = { it.id }) { chapter ->
                val selected = chapter.id == state.highlighted || chapter.id == audioState.chapter?.id
                val completed = chapter.available.isNotEmpty() && chapter.available.all {
                    (state.progress[it.key] ?: it.progress).complete
                }
                val hasAudio = chapter.audio?.available == true
                val playing = chapter.id == audioState.chapter?.id && audioState.playing
                Surface(shape = RoundedCornerShape(12.dp), color = if (selected) MaterialTheme.colorScheme.secondaryContainer
                    else MaterialTheme.colorScheme.surface) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 62.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).clickable(enabled = chapter.available.isNotEmpty()) {
                            controller.open(chapter)
                        }.padding(start = 10.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                            Text(chapter.tag, Modifier.width(38.dp), fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                            Text(chapter.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            if (completed) Icon(Icons.Default.Check, "已完成", Modifier.size(17.dp),
                                tint = MaterialTheme.colorScheme.primary)
                            if (chapter.pdf?.available == true) Text("PDF", style = MaterialTheme.typography.labelSmall)
                            if (chapter.available.isEmpty()) Text("文件不可用", style = MaterialTheme.typography.labelSmall)
                        }
                        if (hasAudio) IconButton({
                            controller.highlight(chapter)
                            audio.toggle(chapter)
                        }) { AudioIcon(playing, if (playing) "暂停 ${chapter.title}" else "播放 ${chapter.title}") }
                    }
                }
                HorizontalDivider(Modifier.padding(horizontal = 9.dp), color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SeriesLesson(chapter: SeriesChapter, state: SeriesState, audioState: SeriesAudioState,
                          controller: SeriesController, audio: SeriesAudio) {
    val returnToDirectory = {
        audio.checkpoint()
        controller.closeLesson()
    }
    BackHandler(onBack = returnToDirectory)
    var toolsVisible by rememberSaveable(chapter.id) { mutableStateOf(true) }
    var reviewingProgress by rememberSaveable(chapter.id) { mutableStateOf(false) }
    val pdf = chapter.pdf?.takeIf { it.available }
    val sources = chapter.available.filter { it.direct != null }
    var mediaRevision by remember(chapter.id) { mutableIntStateOf(0) }
    val pdfLoginRequired = remember(pdf, mediaRevision) {
        val direct = pdf?.direct ?: return@remember false
        controller.api.direct.file(pdf) == null && !controller.api.direct.hasCredential(direct)
    }
    Column(Modifier.fillMaxSize()) {
        if (toolsVisible) SeriesHeading(chapter.title, returnToDirectory) {
            if (pdf != null) {
                val progress = state.progress[pdf.key] ?: pdf.progress
                if (progress.position > 0 && !progress.complete) {
                    TextButton({ controller.save(pdf, progress.position, true) }) { Text("标记读完") }
                } else if (progress.complete) Icon(Icons.Default.Check, "讲义已读完", Modifier.padding(8.dp))
            }
        }
        val audioChapter = chapter.takeIf { it.audio?.available == true }
        val player = audioState.chapter ?: audioChapter
        if (pdf != null && !pdfLoginRequired) {
            key(mediaRevision) {
                SeriesPdf(chapter, pdf, state.progress[pdf.key] ?: pdf.progress, controller, Modifier.weight(1f),
                    toolsVisible = toolsVisible, toggleTools = { toolsVisible = !toolsVisible })
            }
        } else if (pdfLoginRequired) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("打开讲义前，请连接本机的 OpenList 只读账号", Modifier.padding(20.dp))
            }
        } else {
            val time = if (audioState.chapter?.id == chapter.id) audioState.position / 1000.0
                else chapter.audio?.let(controller::value)?.position ?: 0.0
            Column(Modifier.weight(1f).fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(state.detail?.title.orEmpty(), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(12.dp))
                Text(chapter.title, style = MaterialTheme.typography.headlineSmall)
                if (time > 0) Text("上次听到 ${seriesTimestamp(time)}", Modifier.padding(top = 10.dp))
                if (player?.id != chapter.id) Button({ audio.play(chapter) }, Modifier.padding(top = 18.dp)) { Text("播放本讲") }
            }
        }
        val activeConflicts = chapter.available
            .mapNotNull { asset -> state.conflicts[asset.key]?.let { asset to it } }
        if (toolsVisible && activeConflicts.isNotEmpty()) {
            TextButton({ reviewingProgress = true }, Modifier.padding(horizontal = 12.dp)) {
                Text("核对进度（${activeConflicts.size}）")
            }
        }
        if (reviewingProgress && activeConflicts.isNotEmpty()) {
            ModalBottomSheet(onDismissRequest = { reviewingProgress = false }) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((asset, conflict) in activeConflicts) {
                        SeriesProgressChoice(asset.kind, conflict, controller::retrySync) { keepLocal ->
                            if (controller.resolveConflict(asset, keepLocal) == null) return@SeriesProgressChoice
                            if (!keepLocal) {
                                if (asset.kind == SeriesKind.PDF) mediaRevision++ else audio.adoptCloud(asset)
                            }
                            if (activeConflicts.size == 1) reviewingProgress = false
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
        state.syncError?.takeIf { toolsVisible && state.conflicts.isEmpty() }?.let { error ->
            Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(error, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(controller::retrySync) { Text("重试同步") }
            }
        }
        if (toolsVisible && sources.isNotEmpty()) SeriesDirectActions(sources, controller, mediaRevision) { mediaRevision++ }
        if (toolsVisible && player != null) SeriesAudioBar(player, audioState, state, controller, audio, audioChapter)
    }
}

@Composable
private fun SeriesProgressChoice(kind: SeriesKind, conflict: SeriesConflict, retry: () -> Unit,
                                 select: (Boolean) -> Unit) {
    val format: (SeriesProgress) -> String = if (kind == SeriesKind.PDF) { progress ->
        if (progress.position < 1) "未开始" else "第 ${progress.position.toInt()} 页 · ${((progress.pageOffset ?: 0.0) * 100).toInt()}%"
    } else { progress -> seriesTimestamp(progress.position) }
    Column(Modifier.fillMaxWidth()) {
        Text(if (kind == SeriesKind.PDF) "讲义进度" else "音频进度", style = MaterialTheme.typography.titleSmall)
        Text(if (conflict.fileChanged) "原文件已替换，本机位置属于旧版本"
            else "本机 ${format(conflict.local)} · 云端 ${conflict.cloud?.let(format) ?: "待获取"}",
            style = MaterialTheme.typography.bodySmall)
        Row {
            if (!conflict.fileChanged && conflict.cloud != null) TextButton({ select(true) }) { Text("使用本机位置") }
            if (conflict.cloud != null) TextButton({ select(false) }) { Text("使用云端位置") }
            else TextButton(retry) { Text("重试同步") }
        }
    }
}

@Composable
private fun SeriesDirectActions(assets: List<SeriesAsset>, controller: SeriesController,
                                revision: Int, changed: () -> Unit) {
    val client = controller.api.direct
    val source = checkNotNull(assets.first().direct)
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    val ready = remember(revision, source) { client.hasCredential(source) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton({ settings = true }, enabled = !running) {
                Text(if (ready) "OpenList 账号" else "设置 OpenList 只读账号")
            }
            for (asset in assets) {
                val downloaded = remember(asset, revision) { client.file(asset) != null }
                val label = if (asset.kind == SeriesKind.PDF) "讲义" else "音频"
                if (downloaded) Text("$label 已下载", style = MaterialTheme.typography.labelMedium)
                else if (ready) TextButton({
                    running = true
                    notice = null
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { client.download(asset) }
                            changed()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            notice = controller.mediaError(failure, "下载失败，请检查 OpenList 连接或本机空间")
                        } finally {
                            running = false
                        }
                    }
                }, enabled = !running, contentPadding = PaddingValues(6.dp)) {
                    Text(if (running) "下载中" else "下载$label")
                }
            }
        }
        notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
    if (settings) {
        var username by remember { mutableStateOf("") }
        var password by remember { mutableStateOf("") }
        var error by remember { mutableStateOf<String?>(null) }
        AlertDialog(onDismissRequest = { if (!running) settings = false },
            title = { Text("OpenList 只读账号") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(source.origin, style = MaterialTheme.typography.labelMedium)
                    OutlinedTextField(username, { username = it }, label = { Text("用户名") }, singleLine = true)
                    OutlinedTextField(password, { password = it }, label = { Text("密码") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation())
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            dismissButton = { TextButton({ settings = false }, enabled = !running) { Text("取消") } },
            confirmButton = {
                TextButton({
                    running = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { client.saveCredential(source, username.trim(), password) }
                            settings = false
                            changed()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            error = "账号无法保存，请检查输入"
                        } finally {
                            running = false
                        }
                    }
                }, enabled = !running && username.isNotBlank() && ':' !in username && password.isNotBlank()) {
                    Text("保存")
                }
            })
    }
}

@Composable
private fun AudioIcon(playing: Boolean, label: String) {
    if (!playing) Icon(Icons.Default.PlayArrow, label)
    else {
        val color = LocalContentColor.current
        Canvas(Modifier.size(24.dp).semantics { contentDescription = label }) {
            val unit = size.width / 24
            drawRoundRect(color, Offset(unit * 6, unit * 5), Size(unit * 4, unit * 14), CornerRadius(unit))
            drawRoundRect(color, Offset(unit * 14, unit * 5), Size(unit * 4, unit * 14), CornerRadius(unit))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SeriesAudioBar(chapter: SeriesChapter, playback: SeriesAudioState, state: SeriesState,
                           controller: SeriesController, audio: SeriesAudio, currentLesson: SeriesChapter? = null) {
    var expanded by remember { mutableStateOf(false) }
    val isCurrent = playback.chapter?.id == chapter.id
    val position = if (isCurrent) playback.position else chapter.audio?.let {
        (controller.value(it).position * 1000).toLong()
    } ?: 0L
    val duration = if (isCurrent) playback.duration else 0L
    var preview by remember(chapter.id) { mutableStateOf<Float?>(null) }
    val remaining = if (preview != null) seriesTimestamp(checkNotNull(preview) * duration / 1000.0)
        else if (duration > 0) "−${seriesTimestamp((duration - position).coerceAtLeast(0) / 1000.0)}"
        else seriesTimestamp(position / 1000.0)
    val label = if (isCurrent && playback.playing) "暂停音频" else "播放音频"
    Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(end = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton({ audio.toggle(chapter) }) { AudioIcon(isCurrent && playback.playing, label) }
            Column(Modifier.weight(1f)) {
                Row(Modifier.fillMaxWidth().clickable(onClickLabel = "打开音频时间轴") { expanded = true }
                    .heightIn(min = if (duration > 0) 24.dp else 56.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (isCurrent) playback.error ?: chapter.title else chapter.title, Modifier.weight(1f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    Text(if (isCurrent && playback.loading) "缓冲中" else remaining, style = MaterialTheme.typography.labelMedium)
                    if (currentLesson == null) Icon(Icons.Default.KeyboardArrowUp, "打开音频时间轴", Modifier.size(19.dp))
                }
                if (duration > 0) {
                    Slider(value = preview ?: (position.toFloat() / duration).coerceIn(0f, 1f), enabled = playback.seekable,
                        modifier = Modifier.fillMaxWidth().height(32.dp).semantics { contentDescription = "音频进度" },
                        onValueChange = { preview = it }, onValueChangeFinished = {
                            preview?.let { audio.seek((it * duration).toLong()) }
                            preview = null
                        })
                }
            }
            if (isCurrent) {
                IconButton({ audio.stop(); expanded = false }) { Icon(Icons.Default.Close, "停止播放") }
            }
        }
    }
    if (expanded) {
        var slider by remember(chapter.id) { mutableStateOf<Float?>(null) }
        val next = state.detail?.chapters?.let { chapters ->
            chapters.indexOfFirst { it.id == chapter.id }.takeIf { it >= 0 }?.let { index ->
                chapters.drop(index + 1).firstOrNull { it.audio?.available == true }
            }
        }
        ModalBottomSheet(onDismissRequest = { expanded = false }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 22.dp, end = 22.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(chapter.title, style = MaterialTheme.typography.titleLarge)
                Slider(value = slider ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                    enabled = isCurrent && playback.seekable,
                    modifier = Modifier.semantics { contentDescription = "音频时间轴" },
                    onValueChange = { slider = it },
                    onValueChangeFinished = { slider?.let { audio.seek((it * duration).toLong()) }; slider = null })
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(seriesTimestamp(slider?.let { it * duration / 1000.0 } ?: (position / 1000.0)))
                    Text(if (duration > 0) seriesTimestamp(duration / 1000.0) else "–:––")
                }
                val seekStatus = when {
                    !isCurrent -> "播放后可查看时长"
                    playback.error != null -> playback.error
                    playback.loading && duration <= 0 -> "正在读取音频时长"
                    !playback.seekable -> "此音频暂不支持拖动定位"
                    else -> null
                }
                seekStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                val asset = chapter.audio
                val conflict = asset?.let { state.conflicts[it.key] }
                if (asset != null && conflict == null) state.failures[asset.key]?.let { problem ->
                    TextButton(onClick = controller::retrySync) { Text("$problem · 重试") }
                }
                if (asset != null && conflict != null) SeriesProgressChoice(SeriesKind.AUDIO, conflict, controller::retrySync) {
                    if (controller.resolveConflict(asset, it) != null && !it) audio.adoptCloud(asset)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ audio.seek(position - 15_000) }, enabled = playback.seekable) { Text("快退 15 秒") }
                    Button({ audio.toggle(chapter) }) { Text(if (isCurrent && playback.playing) "暂停" else "播放") }
                    if (next != null) TextButton({
                        if (state.lesson != null) controller.open(next)
                        controller.highlight(next)
                        audio.play(next)
                        expanded = false
                    }) { Text("下一讲") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    listOf(0.75f, 1f, 1.25f, 1.5f, 2f).forEach { speed ->
                        FilterChip(selected = playback.speed == speed, onClick = { audio.speed(speed) },
                            label = { Text("${speed.toString().removeSuffix(".0")}×", maxLines = 1, softWrap = false) })
                    }
                }
                if (currentLesson != null && chapter.id != currentLesson.id) TextButton({
                    audio.play(currentLesson)
                    expanded = false
                }) { Text("播放本讲") }
                if (isCurrent) TextButton({ audio.stop(); expanded = false }) { Text("停止播放") }
            }
        }
    }
}
