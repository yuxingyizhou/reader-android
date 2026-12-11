@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package top.yuxingyizhou.reader

import android.content.Context
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.fragment.app.FragmentContainerView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.readium.r2.navigator.epub.EpubNavigatorFactory
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.preferences.ColumnCount
import org.readium.r2.navigator.preferences.FontFamily
import org.readium.r2.navigator.preferences.Spread
import org.readium.r2.navigator.preferences.Theme
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.services.locateProgression
import kotlin.math.roundToInt

private enum class Paper(val label: String, val background: Long, val foreground: Long, val readium: Theme) {
    WARM("暖白", 0xFFF8F3E7, 0xFF2C2A23, Theme.SEPIA),
    WHITE("白纸", 0xFFFDFDFC, 0xFF282B24, Theme.LIGHT),
    NIGHT("夜间", 0xFF1E221F, 0xFFE7EADD, Theme.DARK)
}

private data class ReadingStyle(val paper: Paper, val size: Float, val spacing: Float) {
    fun preferences() = EpubPreferences(
        theme = paper.readium, fontFamily = FontFamily.SERIF, fontSize = size.toDouble(),
        lineHeight = spacing.toDouble(), publisherStyles = false, scroll = false,
        columnCount = ColumnCount.ONE, spread = Spread.NEVER, verticalText = false
    )
}

private enum class Tool { CONTENTS, PROGRESS, STYLE }

@Composable
internal fun EpubReader(host: MainActivity, model: ReaderViewModel, user: SignedIn,
                        selection: ReadingSelection, close: () -> Unit) {
    val prefs = remember { host.getSharedPreferences("reading-style", Context.MODE_PRIVATE) }
    var style by remember {
        mutableStateOf(ReadingStyle(
            Paper.entries.firstOrNull { it.name == prefs.getString("paper", null) } ?: Paper.WARM,
            prefs.getFloat("size", 1.15f).coerceIn(.8f, 2f),
            prefs.getFloat("spacing", 1.65f).coerceIn(1.2f, 2.2f)
        ))
    }
    val scope = rememberCoroutineScope()
    val record = selection.book
    var publication by remember { mutableStateOf<Publication?>(null) }
    var navigator by remember { mutableStateOf<EpubNavigatorFragment?>(null) }
    var locator by remember { mutableStateOf<Locator?>(null) }
    var tool by remember { mutableStateOf<Tool?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val transfer = remember { kotlinx.coroutines.flow.MutableStateFlow<Float?>(null) }
    val loadingProgress by transfer.collectAsStateWithLifecycle()
    var retry by remember { mutableStateOf(0) }
    val containerId = remember { View.generateViewId() }
    val fragmentTag = "epub-$containerId"
    val progress = locator?.locations?.totalProgression?.coerceIn(0.0, 1.0)
    val foreground = Color(style.paper.foreground)
    BackHandler(onBack = close)

    LaunchedEffect(selection, retry) {
        error = null
        suspend fun display(file: java.io.File) {
            var opened: Publication? = null
            var fragment: EpubNavigatorFragment? = null
            val manager = host.supportFragmentManager
            try {
                withContext(Dispatchers.IO + NonCancellable) {
                    opened = model.store.epub.open(file)
                }
                val pub = checkNotNull(opened)
                if (!model.usable(record)) return
                selection.remote?.let {
                    model.store.shelf.saveOnline(OnlineBook(record.owner, it.id, it.hash,
                        checkNotNull(record.entryId), it.filename, it.bytes))
                }
                val position = model.store.shelf.position(record.owner, record.id, record.hash)
                val initialLocation = position?.locator?.let { runCatching { Locator.fromJSON(JSONObject(it)) }.getOrNull() }
                val factory = EpubNavigatorFactory(pub).createFragmentFactory(initialLocation,
                    initialPreferences = style.preferences())
                fragment = factory.instantiate(host.classLoader, EpubNavigatorFragment::class.java.name) as EpubNavigatorFragment
                while (host.findViewById<View>(containerId) == null || manager.isStateSaved) withFrameNanos { }
                manager.beginTransaction().add(containerId, fragment, fragmentTag).commitNow()
                publication = pub
                navigator = fragment
                awaitCancellation()
            } finally {
                if (!manager.isDestroyed && fragment?.isAdded == true) {
                    manager.beginTransaction().remove(fragment).commitNowAllowingStateLoss()
                }
                withContext(Dispatchers.IO + NonCancellable) { opened?.close() }
            }
        }
        try {
            if (!model.usable(record)) throw IllegalStateException("请重新登录后阅读")
            if (selection.remote == null) display(model.store.path(record))
            else {
                transfer.value = 0f
                model.store.withOnlineBook(user.api, selection, { transfer.value = it }) {
                    transfer.value = null
                    display(it)
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: ApiFailure) {
            model.rejectSession(user.api, failure)
            error = if (failure.status == 404) "这份 EPUB 已从云端移除" else "暂时无法打开云端 EPUB"
        } catch (failure: Exception) {
            error = failure.message?.takeIf { it.any { char -> char in '一'..'龯' } }
                ?: if (selection.remote == null) "无法打开 EPUB" else "无法连接云端 EPUB，请检查网络"
        } finally {
            transfer.value = null
        }
    }

    LaunchedEffect(navigator) {
        navigator?.currentLocator?.collect { next ->
            val pub = publication ?: return@collect
            if (!model.usable(record) || pub.readingOrder.none { pub.url(it) == next.href }) return@collect
            locator = next
            val serialized = next.toJSON().toString()
            model.store.shelf.savePosition(ReadingPosition(record.owner, record.id, record.hash, serialized,
                next.locations.totalProgression, System.currentTimeMillis()))
        }
    }

    LaunchedEffect(style, navigator) {
        navigator?.submitPreferences(style.preferences())
        prefs.edit().putString("paper", style.paper.name).putFloat("size", style.size)
            .putFloat("spacing", style.spacing).apply()
    }

    Column(Modifier.fillMaxSize().background(Color(style.paper.background))) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回书架", tint = foreground) }
            Text(record.title, Modifier.weight(1f), color = foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("仅本机", color = foreground, fontSize = 12.sp, modifier = Modifier.padding(start = 10.dp, end = 5.dp))
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            AndroidView(factory = { FragmentContainerView(it).apply { id = containerId } }, modifier = Modifier.fillMaxSize())
            if (error != null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(22.dp)) {
                    Text(checkNotNull(error), color = foreground)
                    TextButton(onClick = { retry++ }) { Text("重试", color = foreground) }
                }
            } else if (navigator == null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    loadingProgress?.let {
                        Text("正在打开云端 EPUB ${(it * 100).roundToInt()}%", Modifier.padding(top = 12.dp),
                            color = foreground)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = navigator != null, onClick = { navigator?.goBackward(true) }) {
                Text("上一页", color = foreground)
            }
            progress?.let { Text("${(it * 100).roundToInt()}%", color = foreground, fontSize = 13.sp) }
            TextButton(enabled = navigator != null, onClick = { navigator?.goForward(true) }) {
                Text("下一页", color = foreground)
            }
        }
        HorizontalDivider(color = foreground.copy(alpha = .18f))
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            Tool.entries.forEach { choice ->
                TextButton(enabled = navigator != null, onClick = { tool = choice }) {
                    Text(when (choice) {
                        Tool.CONTENTS -> "目录"
                        Tool.PROGRESS -> "进度"
                        Tool.STYLE -> "排版"
                    }, color = foreground)
                }
            }
        }
    }

    when (tool) {
        Tool.CONTENTS -> {
            val pub = publication
            if (pub != null) {
                val chapters = remember(pub) { contents(pub.tableOfContents.ifEmpty { pub.readingOrder }) }
                AlertDialog(onDismissRequest = { tool = null }, title = { Text("目录") },
                    text = {
                        LazyColumn {
                            items(chapters) { (link, level) ->
                                Text(link.title ?: pub.url(link).toString(),
                                    Modifier.fillMaxWidth().clickable {
                                        navigator?.go(link, true)
                                        tool = null
                                    }.padding(start = (level.coerceAtMost(5) * 12).dp, top = 13.dp, bottom = 13.dp),
                                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }, confirmButton = { TextButton(onClick = { tool = null }) { Text("关闭") } })
            }
        }
        Tool.PROGRESS -> {
            var value by remember { mutableStateOf((progress ?: 0.0).toFloat()) }
            AlertDialog(onDismissRequest = { tool = null }, title = { Text("阅读进度") },
                text = { Column { Text("${(value * 100).roundToInt()}%"); Slider(value, { value = it }) } },
                confirmButton = {
                    TextButton(onClick = {
                        scope.launch {
                            val target = publication?.locateProgression(value.toDouble())
                            if (target != null) navigator?.go(target, true)
                            tool = null
                        }
                    }) { Text("跳转") }
                }, dismissButton = { TextButton(onClick = { tool = null }) { Text("取消") } })
        }
        Tool.STYLE -> AlertDialog(onDismissRequest = { tool = null }, title = { Text("阅读排版") },
            text = {
                Column {
                    Text("字号")
                    Slider(style.size, { style = style.copy(size = it) }, valueRange = .8f..2f)
                    Text("行距")
                    Slider(style.spacing, { style = style.copy(spacing = it) }, valueRange = 1.2f..2.2f)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Paper.entries.forEach { tone ->
                            FilterChip(selected = style.paper == tone, onClick = { style = style.copy(paper = tone) },
                                label = { Text(tone.label) })
                        }
                    }
                }
            }, confirmButton = { TextButton(onClick = { tool = null }) { Text("完成") } })
        null -> Unit
    }
}

private fun contents(links: List<Link>, depth: Int = 0): List<Pair<Link, Int>> =
    if (depth > 12) emptyList() else links.flatMap { listOf(it to depth) + contents(it.children, depth + 1) }
