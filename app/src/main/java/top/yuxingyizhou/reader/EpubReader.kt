@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package top.yuxingyizhou.reader

import android.content.Context
import android.view.View
import android.animation.ValueAnimator
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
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
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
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
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.readium.r2.navigator.epub.EpubNavigatorFactory
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.input.InputListener
import org.readium.r2.navigator.input.TapEvent
import org.readium.r2.navigator.preferences.ColumnCount
import org.readium.r2.navigator.preferences.FontFamily
import org.readium.r2.navigator.preferences.ReadingProgression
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

private enum class Tool { CONTENTS, PROGRESS, MARKS, STYLE }

@Composable
internal fun EpubReader(host: MainActivity, model: ReaderViewModel, user: SignedIn,
                        selection: ReadingSelection, close: () -> Unit) {
    val prefs = remember { host.getSharedPreferences("reading-style", Context.MODE_PRIVATE) }
    val initial = remember { TypographyOptions.read(prefs, false) }
    var style by remember { mutableStateOf(ReadingStyle(Paper.valueOf(initial.paper), initial.size, initial.spacing)) }
    val scope = rememberCoroutineScope()
    var chrome by rememberSaveable { mutableStateOf(true) }
    var curl by remember { mutableStateOf(initial.curl) }
    var gestureHost by remember { mutableStateOf<CurlGestureHost?>(null) }
    var headerSize by remember { mutableStateOf(0) }
    var footerSize by remember { mutableStateOf(0) }
    var frame by remember { mutableStateOf<CurlFrame?>(null) }
    var holding by remember { mutableStateOf(false) }
    var turning by remember { mutableStateOf(false) }
    val animation = remember { Animatable(1f) }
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

    fun turn(forward: Boolean, gesture: PageDrag? = null) {
        val reader = navigator ?: return
        val view = gestureHost ?: return
        if (turning) return
        val turnsLeft = forward != (reader.settings.value.readingProgression == ReadingProgression.RTL)
        fun move(animated: Boolean) = if (forward) reader.goForward(animated) else reader.goBackward(animated)
        if (!curl || !ValueAnimator.areAnimatorsEnabled()) {
            move(false)
            return
        }
        val pub = publication ?: return
        val href = reader.currentLocator.value.href
        val index = pub.readingOrder.indexOfFirst { pub.url(it) == href }
        val web = findBookWebView(view)
        if (web != null && index >= 0 && !web.canScrollHorizontally(if (turnsLeft) 1 else -1) &&
            (if (forward) index == pub.readingOrder.lastIndex else index == 0)) return
        turning = true
        scope.launch {
            try {
                val previous = captureReadingPage(view, if (chrome) headerSize else 0, if (chrome) footerSize else 0)
                holding = gesture != null
                if (previous != null) {
                    animation.snapTo(0f)
                    val preview = if (gesture!=null && web!=null) runCatching {
                        previewColumn(view,web,turnsLeft,if (chrome) headerSize else 0,if (chrome) footerSize else 0,previous)
                    }.getOrNull() else null
                    frame = CurlFrame(previous, turnsLeft, gesture, preview)
                }
                val commit = gesture?.release?.await() ?: true
                val start = gesture?.progress ?: 0f
                animation.snapTo(start)
                val moved = commit && move(false)
                if (moved) holding = false
                if (previous != null) {
                    val duration = if (moved) (430 * (1 - start)).toInt().coerceAtLeast(200) else 280
                    animation.animateTo(if (moved) 1f else 0f, tween(duration, easing = FastOutSlowInEasing))
                }
            } finally {
                holding = false
                frame = null
                turning = false
            }
        }
    }

    DisposableEffect(navigator, gestureHost) {
        val reader = navigator
        val view = gestureHost
        val listener = object : InputListener {
            override fun onTap(event: TapEvent): Boolean {
                if (view == null || view.width <= 0 || turning) return false
                val fraction = view.lastTapFraction ?: event.point.x * view.resources.displayMetrics.density / view.width
                if (fraction in .24f.. .76f) {
                    chrome = !chrome
                    return true
                }
                if (!curl) return false
                val forward = (fraction > .76f) !=
                    (reader?.settings?.value?.readingProgression == ReadingProgression.RTL)
                turn(forward)
                return true
            }
        }
        reader?.addInputListener(listener)
        onDispose { reader?.removeInputListener(listener) }
    }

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
                val cloud = selection.resume?.takeIf { it.hash == record.hash && it.updatedAt > (position?.updatedAt ?: 0L) }
                val localLocation = position?.locator?.let { runCatching { Locator.fromJSON(JSONObject(it)) }.getOrNull() }
                val shared=record.bookId?.let { id -> withContext(Dispatchers.IO) {
                    user.api.local?.get("epub:"+digest(id+":"+record.hash))
                } }
                val synced=shared?.takeIf { it.optLong("updatedAt")>(position?.updatedAt?:0L) &&
                    it.optDouble("progress") in 0.0..1.0 }
                val initialLocation = if(synced!=null && synced.optLong("updatedAt")>=(cloud?.updatedAt?:0L))
                    pub.locateProgression(synced.getDouble("progress")) ?: localLocation
                else cloud?.let { pub.locateProgression(it.progress) } ?: localLocation
                var jump: kotlinx.coroutines.Job? = null
                val links = object : EpubNavigatorFragment.Listener {
                    override fun onExternalLinkActivated(url: org.readium.r2.shared.util.AbsoluteUrl) {
                        if (url.toString().startsWith("https://") || url.toString().startsWith("http://")) {
                            viewOriginal(host, url.toString())
                        }
                    }

                    override fun shouldFollowInternalLink(link: Link,
                        context: org.readium.r2.navigator.HyperlinkNavigator.LinkContext?): Boolean {
                        jump?.cancel()
                        val target = pub.url(link).toString()
                        if ('#' !in target) return true
                        val reader = navigator ?: return true
                        val id = android.net.Uri.decode(target.substringAfter('#'))
                        val path = android.net.Uri.parse(target).lastPathSegment
                        val current = gestureHost?.let(::findBookWebView)
                        if (current != null && target.substringBefore('#') == reader.currentLocator.value.href.toString()) {
                            current.evaluateJavascript(anchorAlignment(id), null)
                            return false
                        }
                        jump = scope.launch {
                            kotlinx.coroutines.yield()
                            if (navigator !== reader) return@launch
                            if (!reader.go(link, false)) {
                                android.widget.Toast.makeText(host, "无法定位注释", android.widget.Toast.LENGTH_SHORT).show()
                                return@launch
                            }
                            for (wait in listOf(100L, 220L, 360L)) {
                                kotlinx.coroutines.delay(wait)
                                if (navigator !== reader || turning) break
                                val web = gestureHost?.let(::findBookWebView) ?: continue
                                if (android.net.Uri.parse(web.url.orEmpty()).lastPathSegment != path) continue
                                web.evaluateJavascript(anchorAlignment(id), null)
                            }
                        }
                        return false
                    }
                }
                val factory = EpubNavigatorFactory(pub).createFragmentFactory(initialLocation,
                    initialPreferences = style.preferences(), listener = links)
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
            error = if (failure.status == 404) "未找到云端 EPUB" else "暂时无法打开云端 EPUB"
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
            gestureHost?.let(::findBookWebView)?.evaluateJavascript(installNoteLinks, null)
            val serialized = next.toJSON().toString()
            model.store.shelf.savePosition(ReadingPosition(record.owner, record.id, record.hash, serialized,
                next.locations.totalProgression, System.currentTimeMillis()))
            val id=record.bookId ?: return@collect
            val fraction=next.locations.totalProgression ?: return@collect
            withContext(Dispatchers.IO){
                user.api.local?.save("epub:"+digest(id+":"+record.hash),JSONObject()
                    .put("bookId",id).put("hash",record.hash).put("progress",fraction)
                    .put("index",pub.readingOrder.indexOfFirst { pub.url(it)==next.href })
                    .put("fraction",next.locations.progression ?: 0.0)
                    .put("sectionHref",next.href.toString()).put("sectionLabel",next.title.orEmpty())
                    .put("updatedAt",System.currentTimeMillis()))
            }
        }
    }

    LaunchedEffect(style, navigator, curl) {
        navigator?.submitPreferences(style.preferences())

    }

    val background = Color(style.paper.background)
    Box(Modifier.fillMaxSize().background(background), contentAlignment = Alignment.Center) {
            AndroidView(factory = { context ->
                CurlGestureHost(context).apply {
                    addView(FragmentContainerView(context).apply { id = containerId },
                        android.widget.FrameLayout.LayoutParams(-1, -1))
                    gestureHost = this
                }
            }, update = { view ->
                view.curlEnabled = curl && navigator != null && ValueAnimator.areAnimatorsEnabled()
                view.begin = { drag ->
                    turn(drag.left != (navigator?.settings?.value?.readingProgression == ReadingProgression.RTL), drag)
                }
            }, modifier = Modifier.fillMaxSize())
            val density = LocalDensity.current
            frame?.let {
                val top = with(density) { if (chrome) headerSize.toDp() else 0.dp }
                val bottom = with(density) { if (chrome) footerSize.toDp() else 0.dp }
                PaperTurn(it, if (holding && it.gesture?.release?.isCompleted == false) it.gesture.progress else animation.value, background, holding, Modifier.fillMaxSize().padding(top = top, bottom = bottom))
            }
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
        if (chrome || navigator == null) {
            Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().onSizeChanged { headerSize = it.height }
                .background(background).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回书架", tint = foreground) }
                Text(record.title, Modifier.weight(1f), color = foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = { chrome = false }, enabled = navigator != null && !turning) {
                    Text("收起", color = foreground)
                }
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { footerSize = it.height }
                .background(background)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = navigator != null && !turning, onClick = { turn(false) }) {
                        Text("上一页", color = foreground)
                    }
                    progress?.let { Text("${(it * 100).roundToInt()}%", color = foreground, fontSize = 13.sp) }
                    TextButton(enabled = navigator != null && !turning, onClick = { turn(true) }) {
                        Text("下一页", color = foreground)
                    }
                }
                HorizontalDivider(color = foreground.copy(alpha = .18f))
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    Tool.entries.forEach { choice ->
                        TextButton(enabled = navigator != null && !turning, onClick = { tool = choice }) {
                            Text(when (choice) {
                                Tool.CONTENTS -> "目录"
                                Tool.PROGRESS -> "进度"
                                Tool.MARKS -> "书签笔记"
                                Tool.STYLE -> "排版"
                            }, color = foreground)
                        }
                    }
                }
            }
        }
    }

    when (tool) {
        Tool.MARKS -> {
            val pub=publication
            val here=locator
            if(pub!=null && here!=null) ReadingMarks(checkNotNull(user.api.local),record,
                here.href.toString(),pub.readingOrder.indexOfFirst { pub.url(it)==here.href },
                here.locations.progression ?: 0.0,here.title.orEmpty(),here.text.highlight.orEmpty(),
                { tool=null }) { href,fraction ->
                    val link=pub.readingOrder.firstOrNull { pub.url(it).toString()==href || it.href.toString()==href }
                    if(link==null) false else {
                        val target=pub.locatorFromLink(link)
                        target!=null && navigator?.go(target.copy(locations=target.locations.copy(progression=fraction)),true)==true
                    }
                }
        }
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
                                        if (runCatching { navigator?.go(link, true) }.getOrNull() == true) tool = null
                                        else android.widget.Toast.makeText(host, "目录位置无效", android.widget.Toast.LENGTH_SHORT).show()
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
                            val accepted = try {
                                publication?.locateProgression(value.toDouble())?.let { navigator?.go(it, true) } == true
                            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                            catch (_: Exception) { false }
                            if (accepted) tool = null else android.widget.Toast.makeText(host, "无法跳到该进度", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("跳转") }
                }, dismissButton = { TextButton(onClick = { tool = null }) { Text("取消") } })
        }
        Tool.STYLE -> DefaultTypography(false, { draft ->
            style = ReadingStyle(Paper.valueOf(draft.paper), draft.size, draft.spacing)
            curl = draft.curl
        }) { tool = null }
        null -> Unit
    }
}

private fun contents(links: List<Link>, depth: Int = 0): List<Pair<Link, Int>> =
    if (depth > 12) emptyList() else links.flatMap { listOf(it to depth) + contents(it.children, depth + 1) }


// Use the first line box so a multi-column note doesn't resolve to its bounding-box centre.
private val alignNote = """
    (id => {
      const anchor = document.getElementById(id) || document.getElementsByName(id)[0];
      const width = window.innerWidth;
      if (!anchor || !width || !anchor.getClientRects().length) return false;
      const x = anchor.getClientRects()[0].left + window.scrollX;
      const target = Math.floor((x + 0.5) / width) * width;
      if (Math.abs(window.scrollX - target) > 1)
        window.scrollTo({left: target, top: 0, behavior: 'instant'});
      return true;
    })
""".trimIndent()

private fun anchorAlignment(id: String) = "$alignNote(${JSONObject.quote(id)})"

// WebView may handle same-document fragment links before the navigator sees them.
private val installNoteLinks = """
    (() => {
      if (window.__readerNotes) return;
      window.__readerNotes = true;
      window.addEventListener('click', e => {
        const link = e.target.closest && e.target.closest('a[href]');
        if (!link) return;
        const url = new URL(link.getAttribute('href'), document.baseURI);
        if (!url.hash || url.href.split('#')[0] !== location.href.split('#')[0]) return;
        if ($alignNote(decodeURIComponent(url.hash.substring(1)))) {
          e.preventDefault();
          e.stopImmediatePropagation();
        }
      }, true);
    })()
""".trimIndent()
