package top.yuxingyizhou.reader

import android.net.ConnectivityManager
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.layout.offset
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
            if (cached) Text("上次同步的阅读统计", fontSize = 12.sp)
            ReadingWeek(days)
        } else {
            Surface(Modifier.padding(top = 19.dp, bottom = 22.dp).fillMaxWidth(),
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
    val activeIndex = pager.currentPage.coerceIn(0, books.lastIndex)
    val active = books[activeIndex]
    val colors = remember { androidx.compose.runtime.mutableStateMapOf<String, Color>() }
    val coverTone = colors[active.key] ?: fallbackCoverColor(active.display.title)
    val tone by animateColorAsState(coverTone, label = "书封颜色")
    val paper = MaterialTheme.colorScheme.surface
    val scene = RoundedCornerShape(26.dp)
    Surface(Modifier.fillMaxWidth(), color = paper, shape = scene,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.background(Brush.verticalGradient(
            listOf(lerp(paper, tone, .25f), lerp(paper, tone, .13f), paper))), horizontalAlignment = Alignment.CenterHorizontally) {
            HorizontalPager(state = pager, key = { books[it].key }, modifier = Modifier.fillMaxWidth()) { page ->
                val book = books[page]
                val neighborIndex = if (page < books.lastIndex) page + 1 else page - 1
                val neighbor = books.getOrNull(neighborIndex)
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    BoxWithConstraints(Modifier.fillMaxWidth().height(254.dp), contentAlignment = Alignment.Center) {
                        val width = (maxWidth * .46f).coerceIn(94.dp, 160.dp)
                        val binding = RoundedCornerShape(topStart = 3.dp, bottomStart = 3.dp, topEnd = 8.dp, bottomEnd = 8.dp)
                        val direction = if (neighborIndex > page) 1 else -1
                        if (neighbor != null) {
                            ShelfCover(neighbor.display, api, store, Modifier.width(width * .76f)
                                .offset(x = width * .67f * direction, y = 16.dp)
                                .graphicsLayer { rotationZ = 11f * direction; alpha = .8f }
                                .shadow(9.dp, binding))
                        }
                        Box(Modifier.shadow(18.dp, binding).clip(binding)
                            .clickable(onClickLabel = "打开书籍详情") { open(book, false) }) {
                            ShelfCover(book.display, api, store, Modifier.width(width)) { colors[book.key] = it }
                            Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
                                0f to Color.Black.copy(alpha = .18f), .045f to Color.White.copy(alpha = .15f),
                                .095f to Color.Transparent, 1f to Color.Transparent)))
                        }
                    }
                    if (books.size in 2..6) {
                        Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                            books.forEachIndexed { index, target ->
                                Box(Modifier.size(33.dp, 30.dp).clickable(onClickLabel = "切换到${target.display.title}") {
                                    coroutine.launch { pager.animateScrollToPage(index) }
                                }, contentAlignment = Alignment.Center) {
                                    Box(Modifier.size(if (index == page) 18.dp else 6.dp, 5.dp)
                                        .background(MaterialTheme.colorScheme.primary.copy(alpha =
                                            if (index == page) 1f else .35f), CircleShape))
                                }
                            }
                        }
                    } else if (books.size > 6) {
                        Text("${page + 1} / ${books.size}", style = MaterialTheme.typography.labelMedium)
                    }
                    Text(book.display.title, modifier = Modifier.padding(horizontal = 18.dp, vertical = 3.dp),
                        fontFamily = FontFamily.Serif, fontSize = 23.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                    val meta = listOfNotNull(book.display.author.takeIf(String::isNotBlank),
                        book.progress?.let { "已读 ${(it * 100).roundToInt().coerceAtMost(99)}%" })
                    if (meta.isNotEmpty()) Text(meta.joinToString(" · "), Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                    Button(onClick = { open(book, true) }, enabled = !openingBook,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp).fillMaxWidth()) {
                        Text("继续阅读")
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadingWeek(secondsByDay: Map<String, Int>) {
    val today = LocalDate.now(ZoneId.of("Asia/Shanghai"))
    val days = (6 downTo 0).map { today.minusDays(it.toLong()) }
    val seconds = days.map { secondsByDay[it.toString()] ?: 0 }
    val peak = (seconds.maxOrNull() ?: 1).coerceAtLeast(1)
    val activeDays = seconds.count { it > 0 }
    val minutes = seconds.sumOf(Int::toLong) / 60
    val labels = listOf("一", "二", "三", "四", "五", "六", "日")
    Surface(Modifier.padding(top = 19.dp, bottom = 22.dp).fillMaxWidth(),
        shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Text("近 7 天阅读", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            Row(Modifier.fillMaxWidth().padding(top = 9.dp), verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(.9f).padding(end = 5.dp)) {
                    Text(if (minutes == 0L && activeDays > 0) "不足 1 分钟" else "$minutes 分钟",
                        fontSize = 24.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold)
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
