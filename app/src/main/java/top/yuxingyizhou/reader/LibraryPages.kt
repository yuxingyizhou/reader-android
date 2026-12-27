package top.yuxingyizhou.reader

import android.content.Context
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import kotlin.math.roundToInt
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class BookOrder(val label: String) { ADDED("最近添加"), TITLE("书名"), RECENT("最近阅读") }
internal enum class ShelfSection { BOOKS, FAVORITES }

@Composable
internal fun Bookshelf(section: ShelfSection, changeSection: (ShelfSection) -> Unit,
                       books: List<HomeBook>, downloads: Boolean, changeDownloads: (Boolean) -> Unit,
                       order: BookOrder, changeOrder: (BookOrder) -> Unit, grid: LazyGridState,
                       savedList: LazyListState, saved: RssState, favorites: RssController,
                       busy: Boolean, store: ReaderStore, api: ReaderApi,
                       search: () -> Unit, refresh: () -> Unit, importBook: () -> Unit, open: (DisplayBook) -> Unit) {
    val palette = MaterialTheme.colorScheme
    val booksTab = section == ShelfSection.BOOKS
    val scale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val tablet = booksTab && maxWidth >= 600.dp
        val margin = when {
            !booksTab -> 20.dp
            !tablet -> 16.dp
            maxWidth >= 1200.dp -> 40.dp
            maxWidth >= 840.dp -> 32.dp
            else -> 24.dp
        }
        val compactToolbar = tablet && maxWidth >= 580.dp * scale.coerceAtLeast(1f)
        var hidden by rememberSaveable { mutableStateOf(false) }
        val compact = booksTab && hidden
        val threshold = with(LocalDensity.current) { 36.dp.toPx() }
        val folding = remember(grid, threshold) {
            object : NestedScrollConnection {
                var distance = 0f
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    val dy = available.y
                    if (source == NestedScrollSource.UserInput && (dy > 0 || grid.canScrollForward)) {
                        if (distance * dy < 0) distance = 0f
                        distance += dy
                        if (kotlin.math.abs(distance) >= threshold) {
                            hidden = dy < 0
                            distance = 0f
                        }
                    }
                    return Offset.Zero
                }
            }
        }
        val atStart by remember(grid) { derivedStateOf { !grid.canScrollBackward && !grid.isScrollInProgress } }
        LaunchedEffect(atStart, downloads, order) { if (atStart) hidden = false }
        Column(Modifier.fillMaxWidth().padding(horizontal = margin)) {
            if (compact) {
                var more by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { ShelfTabs(section, changeSection) }
                    IconButton(search) { Icon(Icons.Default.Search, "搜索图书") }
                    IconButton(importBook, enabled = !busy) { Icon(Icons.Default.Add, "添加图书") }
                    Box {
                        IconButton({ more = true }) { Icon(Icons.Default.MoreVert, "更多书架操作") }
                        DropdownMenu(more, { more = false }) {
                            DropdownMenuItem({ Text(if(downloads) "全部图书" else "离线下载") }, { more=false; changeDownloads(!downloads) })
                            BookOrder.entries.forEach { choice ->
                                DropdownMenuItem({ Text(choice.label) }, { more=false; changeOrder(choice) })
                            }
                            DropdownMenuItem({ Text("刷新书架") }, { more=false; refresh() }, enabled=!busy)
                        }
                    }
                }
            } else {
            Row(Modifier.fillMaxWidth().padding(top = if (booksTab) 4.dp else 15.dp, bottom = if (booksTab) 0.dp else 7.dp), verticalAlignment = Alignment.CenterVertically) {
                PageTitle("我的书架", Modifier.weight(1f))
                IconButton(search) { Icon(Icons.Default.Search, "搜索图书") }
                if (section == ShelfSection.BOOKS) {
                    IconButton(importBook, enabled = !busy) { Icon(Icons.Default.Add, "添加图书") }
                }
            }
            if (!compactToolbar) ShelfTabs(section, changeSection)
            }

            if (section == ShelfSection.FAVORITES) {
                LazyColumn(state = savedList, modifier = Modifier.weight(1f).fillMaxWidth()) {
                    if (saved.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    saved.listError?.let { error ->
                        item { TextButton(onClick = favorites::reloadFavorites) { Text("$error · 重试") } }
                    }
                    val entries = saved.entries()
                    if (entries.isEmpty() && !saved.loading && saved.listError == null) item {
                        Text("还没有收藏的 RSS 文章", Modifier.padding(vertical = 24.dp), color = palette.onSurfaceVariant)
                    }
                    items(entries, key = RssEntry::key) { entry ->
                        Column(Modifier.fillMaxWidth().clickable { favorites.open(entry) }.padding(vertical = 14.dp)) {
                            Text(entry.article.title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                                maxLines = 3, overflow = TextOverflow.Ellipsis)
                            Text(entry.sourceTitle, Modifier.padding(top = 5.dp), fontSize = 13.sp, color = palette.onSurfaceVariant)
                        }
                        HorizontalDivider()
                    }
                    if (saved.savedMore) item {
                        TextButton(onClick = favorites::more, enabled = !saved.loading) { Text("加载更多") }
                    }
                }
            } else {
                val visible = remember(books, downloads, order) {
                    val candidates = if (downloads) books.filter { it.display.local.isNotEmpty() } else books
                    when (order) {
                        BookOrder.ADDED -> candidates.sortedByDescending(HomeBook::addedAt)
                        BookOrder.TITLE -> candidates.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.display.title })
                        BookOrder.RECENT -> candidates.sortedByDescending { it.lastReadAt ?: 0L }
                    }
                }
                val inlineCount = this@BoxWithConstraints.maxWidth >= (if (compactToolbar) 620.dp else 360.dp) * scale.coerceAtLeast(1f)
                val countLabel: @Composable () -> Unit = {
                    Row {
                        Text(if (downloads) "本机图书" else "全部图书", fontSize = 13.sp, color = palette.onSurfaceVariant)
                        Text(" · ${visible.size} 本", fontSize = 13.sp, color = palette.onSurfaceVariant)
                    }
                }
                var sortMenu by remember { mutableStateOf(false) }
                if (!compact) Row(Modifier.fillMaxWidth(), horizontalArrangement = if (compactToolbar) Arrangement.spacedBy(16.dp) else Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    if (compactToolbar) {
                        ShelfTabs(section, changeSection)
                        Box(Modifier.weight(1f))
                    }
                    if (inlineCount) countLabel()
                    TextButton(onClick = { changeDownloads(!downloads) }) {
                        Text("离线下载", fontWeight = if (downloads) FontWeight.Bold else FontWeight.Normal)
                    }
                    Box {
                        TextButton(onClick = { sortMenu = true }) { Text(order.label + " ▾") }
                        DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                            BookOrder.entries.forEach { choice ->
                                DropdownMenuItem(text = { Text(choice.label) }, onClick = {
                                    changeOrder(choice)
                                    sortMenu = false
                                })
                            }
                        }
                    }
                    IconButton(refresh, enabled = !busy) { Icon(Icons.Default.Refresh, "刷新书架") }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!compact && !inlineCount) Box(Modifier.padding(bottom=10.dp)) { countLabel() }
                val available = this@BoxWithConstraints.maxWidth - margin * 2
                val gap = if (tablet) 20.dp else 15.dp
                val columns = when {
                    available < 288.dp || (scale >= 1.35f && available < 400.dp) -> 2
                    !tablet -> 3
                    else -> ((available + gap) / (158.dp * scale.coerceIn(1f, 1.4f))).roundToInt().coerceIn(4, 12)
                }
                val slotHeight = ((available - gap * (columns - 1)) / columns) * 4f / 3f
                LazyVerticalGrid(columns = GridCells.Fixed(columns), state = grid,
                    modifier = Modifier.nestedScroll(folding).weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(if (tablet) 24.dp else 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(gap)) {
                    if (visible.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(if (downloads) "还没有下载的 EPUB" else if (busy) "正在载入书架…" else "书架还是空的",
                            color = palette.onSurfaceVariant)
                    }
                    items(visible, key = { it.display.key }) { item ->
                        val book = item.display
                        Column(Modifier.fillMaxWidth().clickable { open(book) }) {
                            GridBookCover(item, api, store, slotHeight)
                            Text(book.title, Modifier.padding(top = 6.dp), fontSize = if (tablet) 15.sp else 14.sp, lineHeight = if (tablet) 20.sp else 18.sp,
                                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(book.author, Modifier.padding(top = 2.dp), color = palette.onSurfaceVariant.copy(alpha=.84f),
                                maxLines = 1, minLines = 1, fontSize = if (tablet) 13.sp else 12.sp, lineHeight = if (tablet) 18.sp else 16.sp,
                                fontWeight = FontWeight.Normal, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    item(span = { GridItemSpan(maxLineSpan) }) { Box(Modifier.padding(bottom = 6.dp)) }
                }
            }
        }
    }
}

@Composable
private fun ShelfTabs(section: ShelfSection, changeSection: (ShelfSection) -> Unit) {
    Row(Modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(section == ShelfSection.BOOKS, { changeSection(ShelfSection.BOOKS) }, { Text("图书") })
        FilterChip(section == ShelfSection.FAVORITES, { changeSection(ShelfSection.FAVORITES) }, { Text("RSS 收藏") })
    }
}

@Composable
internal fun LibrarySearch(query: String, change: (String) -> Unit, books: List<HomeBook>, store: ReaderStore,
                           api: ReaderApi, open: (DisplayBook) -> Unit) {
    val palette = MaterialTheme.colorScheme
    val results = remember(books, query) {
        val term = query.trim()
        if (term.isBlank()) emptyList() else books.filter {
            it.display.title.contains(term, true) || it.display.author.contains(term, true)
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        PageTitle("搜索", Modifier.padding(top = 20.dp, bottom = 15.dp))
        OutlinedTextField(query, change, Modifier.fillMaxWidth(), singleLine = true,
            leadingIcon = { Icon(Icons.Default.Search, null) },
            label = { Text("书名或作者") }, shape = RoundedCornerShape(14.dp))
        LazyColumn(Modifier.padding(top = 12.dp).weight(1f)) {
            if (query.isNotBlank() && results.isEmpty()) item {
                Text("没有找到匹配的图书", Modifier.padding(vertical = 14.dp), color = palette.onSurfaceVariant)
            }
            items(results, key = { it.display.key }) { result ->
                val book = result.display
                Row(Modifier.fillMaxWidth().clickable { open(book) }.padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    ShelfCover(book, api, store, Modifier.width(40.dp))
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(book.title, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (book.author.isNotBlank()) Text(book.author, color = palette.onSurfaceVariant, fontSize = 13.sp)
                    }
                }
                HorizontalDivider()
            }
        }
    }
}

@Composable
internal fun ReaderSettings(account: Account, local: LocalLibrary?, busy: Boolean, downloads: () -> Unit, importBook: () -> Unit,
                            rss: () -> Unit, signOut: () -> Unit) {
    val palette = MaterialTheme.colorScheme
    val context = LocalContext.current
    var translationOpen by remember { mutableStateOf(false) }
    if (translationOpen) TranslationDialog { translationOpen=false }
    val settings = remember { context.getSharedPreferences("series-style", 0) }
    var speed by remember { mutableFloatStateOf(settings.getFloat("speed", 1f)) }
    var zoom by remember { mutableFloatStateOf(settings.getFloat("zoom", 1f)) }
    var width by remember { mutableStateOf(settings.getBoolean("crop", false)) }
    var night by remember { mutableStateOf(settings.getBoolean("night", false)) }
    var defaults by rememberSaveable { mutableStateOf<Boolean?>(null) }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
        PageTitle("设置", Modifier.padding(top = 20.dp, bottom = 15.dp))
        SectionCard {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(46.dp).background(palette.secondaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                    Text(account.email.firstOrNull()?.uppercase() ?: "读", fontSize = 20.sp, fontWeight = FontWeight.Bold,
                        color = palette.onSecondaryContainer)
                }
                Column(Modifier.weight(1f).padding(start = 13.dp)) {
                    Text(if (account.id==DEVICE) "本机书架" else context.getSharedPreferences("reader-site", 0).getString("origin", null) ?: "Reader 账户", fontWeight = FontWeight.SemiBold)
                    Text(account.email, color = palette.onSurfaceVariant, fontSize = 13.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            HorizontalDivider(Modifier.padding(horizontal = 15.dp))
            TextButton(onClick = signOut, enabled = !busy, modifier = Modifier.padding(start = 8.dp)) {
                Text(if (account.id==DEVICE) "返回登录页" else "退出登录")
            }
            local?.let { LocalSettings(it) }
            Text("本机和各站账号的数据独立保留", Modifier.padding(12.dp), fontSize = 12.sp)

        }
        SettingsHeading("阅读偏好")
        SectionCard {
            SettingRow("图书排版", "字号、行距、纸色与翻页") { defaults = false }
            HorizontalDivider(Modifier.padding(horizontal = 15.dp))
            SettingRow("文章排版", "字号、行距与纸色") { defaults = true }
            HorizontalDivider(Modifier.padding(horizontal = 15.dp))
            SettingRow("RSS 翻译服务", "配置密钥和默认翻译服务") { translationOpen=true }
        }
        SettingsHeading("专栏与外观")
        SectionCard {
            SettingRow("音频倍速", "$speed × · 下次播放生效") {
                speed = listOf(0.75f, 1f, 1.25f, 1.5f, 2f).firstOrNull { it > speed } ?: 0.75f
                settings.edit().putFloat("speed", speed).apply()
            }
            SettingRow("讲义默认缩放", "$zoom ×") {
                zoom = if (zoom >= 2f) 1f else zoom + 0.25f
                settings.edit().putFloat("zoom", zoom).apply()
            }
            SettingRow("单页讲义宽度", if (width) "正文宽度" else "完整纸面") {
                width = !width
                settings.edit().putBoolean("crop", width).apply()
            }
            SettingRow("应用主题", if (night) "深色" else "浅色") {
                night = !night
                settings.edit().putBoolean("night", night).apply()
            }
        }
        SettingsHeading("书库与订阅")
        SectionCard {
            SettingRow("离线下载", "查看本机图书", action = downloads)
            HorizontalDivider(Modifier.padding(horizontal = 15.dp))
            SettingRow("添加图书", "从手机选择文件", enabled = !busy, action = importBook)
            HorizontalDivider(Modifier.padding(horizontal = 15.dp))
            SettingRow("RSS 订阅", "订阅源和 OPML 导入", action = rss)
        }
        Box(Modifier.padding(bottom = 20.dp))
    }
    defaults?.let { article -> DefaultTypography(article) { defaults = null } }
}

@Composable
internal fun DefaultTypography(article: Boolean, preview: ((TypographyOptions) -> Unit)? = null, close: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(if (article) "rss-style" else "reading-style", Context.MODE_PRIVATE) }
    val original = remember { TypographyOptions.read(prefs, article) }
    val scale = if (article) 1f else 16f
    var size by remember { mutableFloatStateOf(original.size) }
    var spacing by remember { mutableFloatStateOf(original.spacing) }
    var paper by remember { mutableStateOf(original.paper) }
    var curl by remember { mutableStateOf(original.curl) }
    val draft = TypographyOptions(article, size, spacing, paper, curl)
    androidx.compose.runtime.LaunchedEffect(draft) { preview?.invoke(draft) }
    val cancel = { preview?.invoke(original); close() }
    AlertDialog(onDismissRequest = cancel, title = { Text(if (article) "文章排版" else "图书排版") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                NumberSetting("字号", (size * scale).roundToInt(),
                    if (article) 15..27 else 13..32, { if (article) "$it sp" else "$it 号" }) {
                    size = it / scale
                }
                NumberSetting("行距", (spacing * 20).roundToInt(), if (article) 26..42 else 24..44,
                    { String.format(java.util.Locale.ROOT, "%.2f 倍", it / 20f) }) { spacing = it / 20f }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("WARM" to "暖白", "WHITE" to "白纸", "NIGHT" to "夜间").forEach { (value, label) ->
                        FilterChip(paper == value, { paper = value }, { Text(label) })
                    }
                }
                if (!article) Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(curl, { curl = it })
                    Text("仿真翻页")
                }
            }
        }, confirmButton = {
            TextButton(onClick = {
                draft.save(prefs)
                preview?.invoke(draft)
                close()
            }) { Text(if (preview == null) "保存" else "完成") }
        }, dismissButton = { TextButton(cancel) { Text("取消") } })
}

@Composable
private fun SettingsHeading(text: String) {
    Text(text, Modifier.padding(top = 19.dp, bottom = 7.dp), fontSize = 13.sp,
        color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun SectionCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(17.dp), color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(content = content)
    }
}

@Composable
private fun SettingRow(title: String, subtitle: String, enabled: Boolean = true, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = action).padding(horizontal = 15.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, Modifier.padding(top = 3.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        Text("›", Modifier.padding(start = 12.dp), color = MaterialTheme.colorScheme.primary, fontSize = 21.sp)
    }
}

@Composable
private fun PageTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, fontSize = 30.sp, fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun NumberSetting(label: String, value: Int, range: IntRange, format: (Int) -> String, change: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        TextButton({ change(value - 1) }, enabled = value > range.first) { Text("−", fontSize = 22.sp) }
        Text(format(value), fontWeight = FontWeight.SemiBold)
        TextButton({ change(value + 1) }, enabled = value < range.last) { Text("+", fontSize = 22.sp) }
    }
}
