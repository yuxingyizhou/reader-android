package top.yuxingyizhou.reader

import android.net.ConnectivityManager
import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.pager.PageSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Scale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope

import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

internal data class HomeBook(val display: DisplayBook, val reading: ReadingSelection?,
                             val progress: Double?, val lastReadAt: Long?, val addedAt: Long,
                             val cloud: RemoteReadingProgress? = null) {
    val bookId get() = display.remote?.bookId ?: display.local.firstOrNull()?.bookId
    val key get() = bookId ?: display.key
}

internal fun RemoteReadingProgress.homeShelf(owner: String) =
    ShelfBook(owner, bookId, bookId, title, author, coverUrl, privateCoverUrl, null, "")

internal fun inProgressBooks(books: List<HomeBook>, cloud: List<RemoteReadingProgress>, owner: String,
                             online: List<OnlineHistory> = emptyList()): List<HomeBook> {
    val latestCloud = cloud.sortedByDescending(RemoteReadingProgress::updatedAt)
        .distinctBy(RemoteReadingProgress::bookId).associateBy(RemoteReadingProgress::bookId)
    val known = books.mapNotNullTo(hashSetOf(), HomeBook::bookId)
    val recent = latestCloud.values.filter { it.bookId !in known && it.title.isNotBlank() }.map { saved ->
        val shelf = saved.homeShelf(owner)
        val device = online.firstOrNull { it.entryId == saved.bookId }
        HomeBook(DisplayBook(shelf, emptyList()), device?.let { ReadingSelection(shelf, it.file()) },
            device?.progression, device?.updatedAt, 0)
    }
    return (books + recent).map { book ->
        val saved = latestCloud[book.bookId]
        if (saved == null || saved.updatedAt <= (book.lastReadAt ?: 0)) book
        else {
            val offline = book.display.local.firstOrNull { it.hash == saved.hash }
            val selection = offline?.let { ReadingSelection(it.fileRecord(), resume = saved) }
                ?: book.reading?.takeIf { it.book.hash == saved.hash }?.copy(resume = saved)
            book.copy(reading = selection, progress = saved.progress, lastReadAt = saved.updatedAt, cloud = saved)
        }
    }.sortedByDescending { it.lastReadAt ?: 0L }.distinctBy(HomeBook::key)
        .filter { book -> book.progress?.let { it > 0.0 && it < 1.0 } == true }
}

@Composable
internal fun ReaderHome(books: List<HomeBook>, api: ReaderApi, store: ReaderStore,
                        total: Int, downloads: Int, busy: Boolean, openingBook: Boolean, refreshId: Long = 0, loadActivity: () -> Map<String, Int>,
                        settings: () -> Unit, showShelf: () -> Unit, open: (HomeBook, Boolean) -> Unit) {
    val context = LocalContext.current
    var cached by androidx.compose.runtime.remember(api) { androidx.compose.runtime.mutableStateOf(api.lastActivity != null) }
    val activity by produceState<Map<String, Int>?>(api.lastActivity, api, refreshId) {
        cached = api.lastActivity != null
        val network = context.getSystemService(ConnectivityManager::class.java)
        if (api.local?.owner!=DEVICE && network.activeNetwork != null) {
            value = try {
                withContext(Dispatchers.IO) { loadActivity() }.also { api.lastActivity = it; cached = false }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                api.lastActivity
            }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 17.dp, bottom = 15.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("朝生暮死", Modifier.weight(1f), fontFamily = FontFamily.Serif,
                fontSize = 31.sp, fontWeight = FontWeight.SemiBold)
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceVariant) {
                IconButton(onClick = settings) { Icon(Icons.Default.Settings, "阅读设置") }
            }
        }
        if (books.isEmpty()) {
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(26.dp),
                color = MaterialTheme.colorScheme.surfaceVariant) {
                Column(Modifier.padding(horizontal = 22.dp, vertical = 36.dp)) {
                    Text(if (busy) "正在载入书架" else "从书架开始阅读", fontSize = 23.sp,
                        fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = showShelf, modifier = Modifier.padding(top = 7.dp)) { Text("打开书架") }
                }
            }
        } else {
            HomeCovers(books, api, store, openingBook, open)
        }
        val days = activity
        if (days != null) {
            ReadingWeek(days, cached)
        } else {
            Surface(Modifier.padding(top = 19.dp, bottom = 22.dp).fillMaxWidth().heightIn(min = 136.dp),
                shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                Row(Modifier.padding(horizontal = 18.dp, vertical = 15.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("我的藏书", fontWeight = FontWeight.SemiBold)
                        Text("$total 本图书 · $downloads 本可离线阅读", modifier = Modifier.padding(top = 4.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    }
                    TextButton(onClick = showShelf) { Text("书架") }
                }
            }
        }
    }
}

@Composable
private fun HomeCovers(books: List<HomeBook>, api: ReaderApi, store: ReaderStore, openingBook: Boolean,
                       open: (HomeBook, Boolean) -> Unit) {
    val pager = rememberPagerState { books.size }
    val coroutine = rememberCoroutineScope()
    val activeIndex = pager.settledPage.coerceIn(books.indices)
    val active = books[activeIndex]
    val paper = MaterialTheme.colorScheme.surface
    Surface(Modifier.fillMaxWidth(), color = paper, shape = RoundedCornerShape(26.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val width = (maxWidth * .46f).coerceAtMost(160.dp)
            val pixels = with(LocalDensity.current) { width.roundToPx().coerceAtLeast(1) }
            val art = remember(api, store, pixels) { mutableStateMapOf<DisplayBook, HomeArt>() }
            val context = LocalContext.current
            val covers = remember(books) { books.map { it.display } }
            // Only a resting pager may start loads. Pager precomposition itself never requests images.
            LaunchedEffect(covers, pager, store, pixels, api) {
                val pending = mutableSetOf<DisplayBook>()
                snapshotFlow { if (pager.isScrollInProgress) null else pager.settledPage }
                    .collectLatest { center ->
                        if (center == null) return@collectLatest
                        delay(90)
                        val keep = (center-3..center+3).mapNotNull(covers::getOrNull)
                        art.keys.retainAll(keep.toSet())
                        for (index in listOf(center, center-1, center+1)) {
                            val book = covers.getOrNull(index) ?: continue
                            if (book in art || !pending.add(book)) continue
                            // Let an existing load finish across gestures, without starting a duplicate.
                            this@LaunchedEffect.launch {
                                try {
                                    val loaded = loadHomeArt(context, book, api, store, pixels) ?: return@launch
                                    if (abs(index - pager.settledPage) <= 3) {
                                        art[book] = loaded
                                        loaded.reveal.animateTo(1f, tween(150))
                                    }
                                } finally {
                                    pending.remove(book)
                                }
                            }
                        }
                    }
            }
            fun tone(index: Int): Color {
                val book = covers[index.coerceIn(covers.indices)]
                val base = fallbackCoverColor(book.title)
                val loaded = art[book] ?: return base
                return lerp(base, loaded.tone ?: base, loaded.reveal.value)
            }
            Column(Modifier.fillMaxWidth().drawBehind {
                val page = pager.currentPage
                val offset = pager.currentPageOffsetFraction
                val color = lerp(tone(page), tone(page + if (offset < 0) -1 else 1), abs(offset).coerceAtMost(1f))
                drawRect(Brush.verticalGradient(listOf(lerp(paper, color, .25f), lerp(paper, color, .13f), paper)))
            }, horizontalAlignment = Alignment.CenterHorizontally) {
                val inset = ((this@BoxWithConstraints.maxWidth - width) / 2).coerceAtMost(114.dp)
                HorizontalPager(state = pager, key = { books[it].key }, pageSize = PageSize.Fixed(width),
                    contentPadding = PaddingValues(horizontal = inset), beyondViewportPageCount = 1,
                    modifier = Modifier.width(width + inset * 2).height(254.dp)) { page ->
                    val book = books[page]
                    val binding = RoundedCornerShape(topStart = 3.dp, bottomStart = 3.dp, topEnd = 8.dp, bottomEnd = 8.dp)
                    Box(Modifier.fillMaxWidth().aspectRatio(.71f).graphicsLayer {
                        // Pager supplies the horizontal movement. Transform only the rendered layer.
                        val distance = (page - pager.currentPage - pager.currentPageOffsetFraction).coerceIn(-1f, 1f)
                        val side = abs(distance)
                        scaleX = 1f - .18f * side
                        scaleY = scaleX
                        rotationZ = 4f * distance
                        translationY = 10.dp.toPx() * side
                        alpha = 1f - .18f * side
                    }.shadow(5.dp, binding).clip(binding).background(fallbackCoverColor(book.display.title))
                        .clickable(onClickLabel = "打开书籍详情") { open(book, false) },
                        contentAlignment = Alignment.Center) {
                        val cover = art[book.display]
                        if (cover != null) {
                            Image(cover.image, contentDescription = book.display.title, modifier = Modifier.fillMaxSize().graphicsLayer { alpha = cover.reveal.value })
                        } else {
                            Text(book.display.title, Modifier.padding(7.dp), color = Color.White, textAlign = TextAlign.Center,
                                fontFamily = FontFamily.Serif, fontSize = 14.sp, maxLines = 3,
                                overflow = TextOverflow.Ellipsis, lineHeight = 17.sp)
                        }
                        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
                            0f to Color.Black.copy(alpha = .18f), .045f to Color.White.copy(alpha = .15f),
                            .095f to Color.Transparent, 1f to Color.Transparent)))
                    }
                }
                Box(Modifier.height(30.dp), contentAlignment = Alignment.Center) {
                    if (books.size in 2..6) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            books.forEachIndexed { index, target ->
                                Box(Modifier.size(33.dp, 30.dp).clickable(onClickLabel = "切换到${target.display.title}") {
                                    coroutine.launch { pager.animateScrollToPage(index) }
                                }, contentAlignment = Alignment.Center) {
                                    val selected = index == activeIndex
                                    Box(Modifier.size(if (selected) 18.dp else 6.dp, 5.dp)
                                        .background(MaterialTheme.colorScheme.primary.copy(alpha =
                                            if (selected) 1f else .35f), CircleShape))
                                }
                            }
                        }
                    } else if (books.size > 6) {
                        Text("${activeIndex + 1} / ${books.size}", style = MaterialTheme.typography.labelMedium)
                    }
                }
                val density = LocalDensity.current
                Box(Modifier.padding(horizontal = 18.dp).height(with(density) { 66.sp.toDp() }),
                    contentAlignment = Alignment.Center) {
                    Text(active.display.title, fontFamily = FontFamily.Serif, fontSize = 23.sp, lineHeight = 29.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center)
                }
                Row(Modifier.padding(horizontal = 14.dp).height(with(density) { 28.sp.toDp() }),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    val author = active.display.author
                    val color = MaterialTheme.colorScheme.onSurfaceVariant
                    if (author.isNotBlank()) Text(author, Modifier.weight(1f, fill = false), fontSize = 13.sp,
                        color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    active.progress?.let {
                        val prefix = if (author.isBlank()) "" else " · "
                        Text(prefix + "已读 ${(it * 100).roundToInt().coerceAtMost(99)}%", fontSize = 13.sp,
                            color = color, maxLines = 1)
                    }
                }
                Button(onClick = { open(active, true) }, enabled = !openingBook,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp).fillMaxWidth()) {
                    Text("继续阅读")
                }
            }
        }
    }
}

private data class HomeArt(val image: ImageBitmap, val tone: Color?, val reveal: Animatable<Float, androidx.compose.animation.core.AnimationVector1D> = Animatable(0f))

private suspend fun loadHomeArt(context: Context, book: DisplayBook, api: ReaderApi, store: ReaderStore,
                                pixels: Int): HomeArt? = withContext(Dispatchers.IO) {
    val remote = book.remote
    val local = book.local.firstNotNullOfOrNull { store.cover(it.fileRecord()) }
    val privateFile = if (local == null && remote?.privateCoverUrl != null) {
        try { store.cachedCover(remote, api) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    } else null
    val source = local ?: privateFile ?: remote?.coverUrl?.takeIf { it.startsWith("https://") }
        ?: return@withContext null
    val request = ImageRequest.Builder(context).data(source).size(pixels, (pixels / .71f).roundToInt())
        .scale(Scale.FIT).allowHardware(false).build()
    val result = context.imageLoader.execute(request) as? SuccessResult ?: return@withContext null
    val bitmap = result.drawable.toBitmap()
    HomeArt(bitmap.asImageBitmap(), coverSwatch(bitmap))
}

@Composable
private fun ReadingWeek(secondsByDay: Map<String, Int>, cached: Boolean) {
    val today = LocalDate.now(ZoneId.of("Asia/Shanghai"))
    val days = (6 downTo 0).map { today.minusDays(it.toLong()) }
    val seconds = days.map { secondsByDay[it.toString()] ?: 0 }
    val peak = (seconds.maxOrNull() ?: 1).coerceAtLeast(1)
    val activeDays = seconds.count { it > 0 }
    val minutes = seconds.sumOf(Int::toLong) / 60
    val labels = listOf("一", "二", "三", "四", "五", "六", "日")
    Surface(Modifier.padding(top = 19.dp, bottom = 22.dp).fillMaxWidth().heightIn(min = 136.dp),
        shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Text(if (cached) "近 7 天阅读 · 上次同步" else "近 7 天阅读", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            Row(Modifier.fillMaxWidth().padding(top = 9.dp), verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(.9f).padding(end = 5.dp)) {
                    Text(if (minutes == 0L && activeDays > 0) "不足 1 分钟" else "$minutes 分钟",
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 24.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold)
                    Text("阅读了 $activeDays 天", Modifier.padding(top = 3.dp), fontSize = 12.sp)
                }
                Row(Modifier.weight(1.25f), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    days.forEachIndexed { index, day ->
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.height(45.dp), contentAlignment = Alignment.BottomCenter) {
                                Box(Modifier.width(10.dp).height((3 + seconds[index].toFloat() / peak * 39).dp)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = if (seconds[index] == 0) .18f else .82f),
                                        RoundedCornerShape(3.dp)))
                            }
                            Text(labels[day.dayOfWeek.value - 1], fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                }
            }
        }
    }
}
