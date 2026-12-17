@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package top.yuxingyizhou.reader

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.withLink
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun RssList(controller: RssController, state: RssState, list: LazyListState) {
    LaunchedEffect(controller) { controller.start() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var addDialog by rememberSaveable { mutableStateOf(false) }
    var opmlDialog by rememberSaveable { mutableStateOf(false) }
    var sourcesDialog by rememberSaveable { mutableStateOf(false) }
    var address by rememberSaveable { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            opmlDialog = true
            controller.readOpml(context, uri, fileName(context, uri, "订阅清单.opml"))
        }
    }
    val entries = remember(state) { state.entries() }
    val shown = if (state.filter == RssFilter.STARRED) entries else entries.take(state.limit)
    val sources = remember(state.sources) { state.sources.associateBy(RssSource::id) }

    Column(Modifier.fillMaxSize().padding(horizontal = 22.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("订阅", Modifier.weight(1f), fontSize = 38.sp, fontWeight = FontWeight.Bold)
            controller.local?.let { LocalFeeds(it,controller,state) }
            IconButton(onClick = {
                scope.launch { list.scrollToItem(0) }
                controller.refresh()
            }, enabled = !state.loading) { Icon(Icons.Default.Refresh, "刷新订阅") }
            Box {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceVariant) {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.Add, "添加订阅") }
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("添加订阅源") }, onClick = {
                        menu = false
                        controller.clearDialog()
                        addDialog = true
                    })
                    DropdownMenuItem(text = { Text("导入 OPML") }, onClick = {
                        menu = false
                        controller.clearDialog()
                        picker.launch(arrayOf("*/*"))
                    })
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RssFilter.entries.forEach { filter ->
                FilterChip(selected = state.filter == filter, onClick = {
                    scope.launch { list.scrollToItem(0) }
                    controller.filter(filter)
                }, label = { Text(filter.label) }, shape = CircleShape)
            }
        }
        if (state.filter != RssFilter.STARRED && state.sources.isNotEmpty()) {
            TextButton(onClick = { sourcesDialog = true }, shape = RoundedCornerShape(8.dp)) {
                Text(sources[state.sourceId]?.title ?: "全部来源", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth()) {
            state.listError?.let { error ->
                item { TextButton(onClick = controller::refresh) { Text("$error · 重试") } }
            }
            if (!state.loading && state.filter != RssFilter.STARRED) {
                val failures = state.activeSources().count { it.id in state.failed || state.slices[it.id]?.stale == true }
                val recovered = state.activeSources().count { state.slices[it.id]?.supplemented == true }
                if (recovered > 0) item { Text("$recovered 个订阅源包含服务器补全的文章") }
                if (failures > 0) item {
                    TextButton(onClick = controller::retrySources) { Text(if (failures == state.activeSources().size) "全部订阅源更新失败 · 重试" else "$failures 个订阅源更新失败 · 重试") }
                }
            }
            if (shown.isEmpty() && !state.loading && state.listError == null &&
                (state.filter == RssFilter.STARRED || state.activeSources().none { it.id in state.failed || state.slices[it.id]?.stale == true })) {
                item {
                    val message = when {
                        state.filter == RssFilter.STARRED -> "还没有收藏"
                        state.sources.isEmpty() -> "添加订阅源，或通过 OPML 批量导入"
                        sources[state.sourceId]?.paused == true -> "这个订阅源已暂停"
                        state.filter == RssFilter.UNREAD -> "当前没有未读文章"
                        else -> "当前没有文章"
                    }
                    Text(message, Modifier.padding(vertical = 24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(shown, key = RssEntry::key) { entry ->
                val group = sources[entry.sourceId]?.group
                val mark = state.mark(entry)
                Column(Modifier.fillMaxWidth().clickable { controller.open(entry) }.padding(vertical = 13.dp)) {
                    group?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 5.dp)) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!mark.read && !entry.archived) {
                            Box(Modifier.padding(end = 8.dp).size(7.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                        }
                        Text(entry.article.title, fontSize = 19.sp, lineHeight = 25.sp,
                            fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    val date = articleDate(entry.article.publishedAt)
                    Text(listOfNotNull(entry.sourceTitle, date).joinToString(" · "), Modifier.padding(top = 5.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                HorizontalDivider()
            }
            val more = if (state.filter == RssFilter.STARRED) state.savedMore
                else entries.size > state.limit || state.outstanding().any { it.first !in state.failed }
            if (more) item {
                TextButton(onClick = controller::more, enabled = !state.loading, modifier = Modifier.fillMaxWidth()) {
                    Text(if (state.loading) "正在加载…" else "加载更多")
                }
            }
        }
    }

    if (sourcesDialog) {
        SourcePicker(state.sources, state.sourceId, { sourcesDialog = false }) {
            sourcesDialog = false
            scope.launch { list.scrollToItem(0) }
            controller.source(it)
        }
    }
    if (addDialog) {
        val close = { if (!state.dialogBusy) { addDialog = false; controller.clearDialog() } }
        AlertDialog(onDismissRequest = close, title = { Text("添加订阅源") }, text = {
            Column {
                OutlinedTextField(address, { address = it }, label = { Text("RSS 或 Atom 地址") },
                    singleLine = true, enabled = !state.dialogBusy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                state.dialogError?.let {
                    Text(it, Modifier.padding(top = 10.dp), color = MaterialTheme.colorScheme.error)
                }
            }
        }, confirmButton = {
            TextButton(enabled = address.isNotBlank() && !state.dialogBusy,
                onClick = { controller.add(address) { addDialog = false; address = "" } }) {
                Text(if (state.dialogBusy) "正在添加…" else "添加")
            }
        }, dismissButton = { TextButton(close, enabled = !state.dialogBusy) { Text("取消") } })
    }
    if (opmlDialog) {
        val input = state.opml
        val close = { if (!state.dialogBusy) { opmlDialog = false; controller.clearDialog() } }
        AlertDialog(onDismissRequest = close, title = { Text("导入 OPML") }, text = {
            Column {
                input?.let {
                    Text(it.filename, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(it.keepGroups, controller::keepGroups, enabled = !state.dialogBusy)
                        Text("保留原有分组")
                    }
                    if (controller.local!=null && it.text.contains("http://")) Text("HTTP 订阅地址将升级为 HTTPS。")
                    it.preview?.let { preview ->
                        Text("可导入 ${preview.valid} 个 · 跳过 ${preview.skipped} 个 · 无效 ${preview.invalid} 个")
                        if (preview.groups != 0) Text("${preview.groups} 个分组", Modifier.padding(top = 6.dp))
                        LazyColumn(Modifier.heightIn(max = 176.dp).padding(top = 8.dp)) {
                            items(preview.examples) { sample ->
                                Text(sample, Modifier.padding(vertical = 4.dp), fontSize = 13.sp)
                            }
                        }
                    }
                }
                if (state.dialogBusy) LinearProgressIndicator(Modifier.padding(top = 8.dp).fillMaxWidth())
                state.dialogError?.let {
                    Text(it, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error)
                    if (input != null && input.preview == null) TextButton(onClick = { controller.keepGroups(input.keepGroups) }) {
                        Text("重试预览")
                    }
                }
            }
        }, confirmButton = {
            TextButton(onClick = { controller.importOpml { opmlDialog = false } },
                enabled = !state.dialogBusy && (input?.preview?.valid ?: 0) > 0) { Text("确认导入") }
        }, dismissButton = { TextButton(close, enabled = !state.dialogBusy) { Text("关闭") } })
    }
}

@Composable
private fun SourcePicker(sources: List<RssSource>, selected: String?, close: () -> Unit, pick: (String?) -> Unit) {
    var search by rememberSaveable { mutableStateOf("") }
    val matches = sources.filter { it.title.contains(search, true) || it.group?.contains(search, true) == true }
    AlertDialog(onDismissRequest = close, title = { Text("订阅源") },
        text = {
            Column {
                OutlinedTextField(search, { search = it }, label = { Text("搜索来源或分组") }, singleLine = true)
                LazyColumn(Modifier.heightIn(max = 322.dp).padding(top = 6.dp)) {
                    item { SourceOption("全部来源", null, selected == null) { pick(null) } }
                    items(matches, key = RssSource::id) {
                        SourceOption(it.title, listOfNotNull(it.group, "已暂停".takeIf { _ -> it.paused })
                            .joinToString(" · ").ifBlank { null }, selected == it.id) { pick(it.id) }
                    }
                }
            }
        }, confirmButton = { TextButton(close) { Text("关闭") } })
}

@Composable
private fun SourceOption(title: String, group: String?, selected: Boolean, click: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = click).padding(vertical = 11.dp)) {
        Text(title, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
        group?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

internal enum class ArticlePaper(val label: String, val paper: Long, val ink: Long, val bar: Long) {
    WARM("暖白", 0xFFF6F3EA, 0xFF292A24, 0xFFEAE7DC),
    WHITE("白纸", 0xFFFCFCFA, 0xFF252822, 0xFFEDEFE9),
    NIGHT("夜间", 0xFF202420, 0xFFE8EADB, 0xFF30382F)
}

@Composable
internal fun RssReading(entry: RssEntry, state: RssState, controller: RssController,
                        translator: TranslationManager? = null,
                        onLinkError: (String) -> Unit) {
    BackHandler(onBack = controller::close)
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("rss-style", Context.MODE_PRIVATE) }
    var draft by remember { mutableStateOf(TypographyOptions.read(prefs, true)) }
    val size = draft.size
    val spacing = draft.spacing
    val tone = ArticlePaper.valueOf(draft.paper)
    var typography by rememberSaveable { mutableStateOf(false) }
    val palette = Color(tone.ink)
    val article = entry.article
    val original = webAddress(article.url)
    var ready by remember(article) { mutableStateOf<List<ArticleBlock>?>(null) }
    LaunchedEffect(article) { ready=withContext(Dispatchers.Default) { articleBlocks(article) } }
    val blocks=ready.orEmpty()
    var translations by remember(article) { mutableStateOf<Map<Int,String>?>(null) }
    var translating by remember(article) { mutableStateOf(false) }
    var failure by remember(article) { mutableStateOf<String?>(null) }
    LaunchedEffect(article,translating) {
        if(!translating) return@LaunchedEffect
        try {
            val manager=translator ?: withContext(Dispatchers.IO) {
                val service=TranslationVault(context).read().current
                    ?: throw TranslationFailure("请先在设置中配置 RSS 翻译服务")
                TranslationManager(service)
            }
            translations=manager.translate(article.title,blocks)
        } catch(e: kotlinx.coroutines.CancellationException) { throw e }
        catch(e: TranslationFailure) { failure=e.hint }
        catch(_: Exception) { failure="翻译失败，请检查服务配置后重试" }
        finally { translating=false }
    }
    val listState = rememberLazyListState()
    val group = state.sources.firstOrNull { it.id == entry.sourceId }?.group
    val starred = state.mark(entry).starred
    val open: (String) -> Unit = { url -> if (!viewOriginal(context, url)) onLinkError("找不到可打开原文的应用") }



    Column(Modifier.fillMaxSize().background(Color(tone.paper))) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 9.dp)) {
            IconButton(onClick = controller::close, modifier = Modifier.align(Alignment.CenterStart)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回订阅", tint = palette)
            }
            Text("阅读模式", Modifier.align(Alignment.Center), color = palette, fontSize = 15.sp)
            TextButton({failure=null; translating=true},modifier=Modifier.align(Alignment.CenterEnd),
                enabled=ready!=null && !state.detailLoading && !translating && translations==null) {
                Text(if(translations==null) "翻译" else "已翻译",color=palette.copy(alpha=if(translating) .45f else 1f))
            }
        }
        failure?.let { Text(it,Modifier.padding(horizontal=24.dp,vertical=6.dp),color=palette) }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Column(Modifier.padding(top = 28.dp, bottom = 5.dp)) {
                    group?.let { Text(it, color = palette.copy(alpha = .75f), fontSize = 13.sp,
                        modifier = Modifier.padding(bottom = 10.dp)) }
                    Text(article.title, color = palette, fontSize = 30.sp, lineHeight = 39.sp,
                        fontWeight = FontWeight.Bold, fontFamily = FontFamily.Serif)
                    translations?.get(-1)?.let {
                        Text(it, Modifier.padding(top=8.dp),color=palette.copy(alpha=.8f),
                            fontSize=24.sp,lineHeight=32.sp,fontWeight=FontWeight.SemiBold)
                    }
                    Text(listOfNotNull(entry.sourceTitle, articleDate(article.publishedAt)).joinToString(" · "),
                        Modifier.padding(top = 12.dp), color = palette.copy(alpha = .77f), fontSize = 14.sp)
                    if (state.detailLoading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 10.dp))
                    state.detailError?.let {
                        TextButton(onClick = controller::retryDetail) { Text(it, color = palette) }
                    }
                }
            }
            if (blocks.isEmpty() && !state.detailLoading) item {
                Text("此订阅源未提供正文", color = palette.copy(alpha = .77f))
            }
            itemsIndexed(blocks) { index,block ->
                when (block) {
                    is ArticleBlock.Picture -> {
                        var failed by remember(block.url) { mutableStateOf(false) }
                        var attempt by remember(block.url) { mutableStateOf(0) }
                        if (failed) TextButton({ attempt++; failed=false }) {
                            Text((block.alt?.take(45)?.plus(" · ") ?: "")+"图片未加载，点击重试",color=palette)
                        } else androidx.compose.runtime.key(attempt,block.url) {
                            AsyncImage(model=block.url, imageLoader=RssImages.loader(context),
                                contentDescription=block.alt,onError={ failed=true },
                                modifier=Modifier.fillMaxWidth().aspectRatio(1.6f),contentScale=ContentScale.Fit)
                        }
                    }
                    is ArticleBlock.Paragraph -> {
                        val text = remember(block, palette, open) {
                            buildAnnotatedString {
                                append(block.marker)
                                block.spans.forEach { span ->
                                    if (span.url == null) append(span.text)
                                    else withLink(LinkAnnotation.Clickable(span.url,
                                        TextLinkStyles(style = SpanStyle(color = palette, textDecoration = TextDecoration.Underline)),
                                        linkInteractionListener = { open(span.url) })) { append(span.text) }
                                }
                            }
                        }
                        val font = if (block.heading) size + (6-block.level).coerceAtLeast(1) else size
                        Text(text, color = palette, fontSize = font.sp, lineHeight = (font * spacing).sp,
                            fontWeight = if (block.heading) FontWeight.SemiBold else FontWeight.Normal,
                            fontFamily = if (block.code) FontFamily.Monospace else FontFamily.Serif,
                            modifier = Modifier.fillMaxWidth().then(if (block.quote || block.code)
                                Modifier.background(Color(tone.bar), RoundedCornerShape(8.dp)).padding(12.dp) else Modifier))
                        translations?.get(index)?.let {
                            Text(it,Modifier.padding(top=6.dp),color=palette.copy(alpha=.8f),
                                fontSize=font.sp,lineHeight=(font*spacing).sp,
                                fontWeight=if(block.heading) FontWeight.SemiBold else FontWeight.Normal)
                        }
                    }
                }
            }
            if (article.body?.truncated == true && original != null) item {
                TextButton(onClick = { open(original) }) { Text("到原站阅读全文", color = palette) }
            }
            item { Box(Modifier.padding(bottom = 10.dp)) }
        }
        Surface(color = Color(tone.bar), shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                ArticleAction(if (starred) "★" else "☆", if (starred) "已收藏" else "收藏",
                    palette, !state.detailLoading && !state.changing, controller::star)
                ArticleAction("Aa", "排版", palette) { typography = true }
                ArticleAction("↗", "分享", palette, original != null) {
                    original?.let {
                        if (!shareArticle(context, article.title, it)) onLinkError("找不到可分享文章的应用")
                    }
                }
                ArticleAction("◎", "原文", palette, original != null) { original?.let(open) }
            }
        }
    }

    if (typography) DefaultTypography(true, { draft = it }) { typography = false }
}

@Composable
private fun ArticleAction(icon: String, title: String, ink: Color, enabled: Boolean = true, action: () -> Unit) {
    TextButton(onClick = action, enabled = enabled, modifier = Modifier.heightIn(min = 54.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val color = ink.copy(alpha = if (enabled) 1f else .4f)
            Text(icon, color = color, fontSize = 20.sp)
            Text(title, color = color, fontSize = 12.sp)
        }
    }
}

private fun articleDate(value: String?): String? = value?.let {
    runCatching {
        Instant.parse(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy/M/d"))
    }.getOrNull()
}

internal fun viewOriginal(context: Context, url: String) = runCatching {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
}.isSuccess

private fun shareArticle(context: Context, title: String, url: String) = runCatching {
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, "$title\n$url"), "分享文章"))
}.isSuccess

internal data class ArticleSpan(val text: String, val url: String? = null, val literal: Boolean = false)
internal sealed interface ArticleBlock {
    data class Picture(val url: String, val alt: String?) : ArticleBlock
    data class Paragraph(val spans: List<ArticleSpan>, val heading: Boolean = false,
                         val quote: Boolean = false, val code: Boolean = false,
                         val level: Int = 0, val marker: String = "") : ArticleBlock
}

internal fun articleBlocks(article: RssArticle): List<ArticleBlock> {
    val body = article.body
    if (body?.html != true) return (body?.value ?: article.summary)
        .split(Regex("\\n\\s*\\n")).mapNotNull { value ->
            value.trim().takeIf(String::isNotEmpty)?.let { ArticleBlock.Paragraph(listOf(ArticleSpan(it))) }
        }

    val document = Jsoup.parseBodyFragment(body.value, webAddress(article.url).orEmpty())
    document.select("script, style, iframe, object, embed, svg, form, input, button, video, audio, template").remove()
    val result = mutableListOf<ArticleBlock>()
    val containerTags = setOf("main", "article", "section", "div", "figure", "ul", "ol", "table", "tbody", "thead")
    val headings = setOf("h1", "h2", "h3", "h4", "h5", "h6")
    fun picture(node: Element): ArticleBlock.Picture? {
        if (node.attr("width")=="1" || node.attr("height")=="1") return null
        val src=listOf("data-src","data-original","data-lazy-src","src").firstNotNullOfOrNull { attr ->
            if (node.attr(attr).isBlank()) null else webAddress(node.absUrl(attr))
        } ?: node.attr("srcset").substringBefore(',').trim().substringBefore(' ').takeIf(String::isNotBlank)
            ?.let { webAddress(org.jsoup.internal.StringUtil.resolve(node.baseUri(),it)) }
        return src?.replaceFirst(Regex("^http://"),"https://")
        ?.let { ArticleBlock.Picture(it, node.attr("alt").ifBlank { null }) }
    }
    fun walk(parent: Element, depth: Int) {
        if (depth > 48) return
        val spans = mutableListOf<ArticleSpan>()
        fun flush(tag: String) {
            if (spans.any { it.text.isNotBlank() }) {
                val listItem=if(tag=="li") parent else parent.parent()?.takeIf { it.normalName()=="li" && parent.elementSiblingIndex()==0 }
                val marker=when(listItem?.parent()?.normalName()) {
                    "ol" -> ((listItem.parent()?.attr("start")?.toIntOrNull() ?: 1)+listItem.elementSiblingIndex()).toString()+". "
                    "ul" -> "• "
                    else -> ""
                }
                result += ArticleBlock.Paragraph(spans.toList(), tag in headings,
                    tag=="blockquote" || parent.parents().any { it.normalName()=="blockquote" },
                    tag=="pre" || parent.hasClass("math") || parent.hasClass("katex"),
                    tag.removePrefix("h").toIntOrNull() ?: 0,marker)
            }
            spans.clear()
        }
        fun inline(node: Node, url: String?, level: Int) {
            if (level > 48) return
            when (node) {
                is TextNode -> spans += ArticleSpan(if (parent.normalName() == "pre") node.wholeText else node.text(), url)
                is Element -> when (if(node.hasClass("math") || node.hasClass("katex") || node.hasClass("MathJax")) "math" else node.normalName()) {
                    "code","kbd","samp","math","mjx-container" -> spans += ArticleSpan(node.wholeText(),url,true)
                    "td","th" -> {
                        if(spans.isNotEmpty()) spans += ArticleSpan(" │ ", literal=true)
                        node.childNodes().forEach { inline(it,url,level+1) }
                    }
                    "br" -> spans += ArticleSpan("\n", url)
                    "img" -> {
                        flush(parent.normalName())
                        picture(node)?.let(result::add)
                    }
                    "a" -> node.childNodes().forEach { inline(it, webAddress(node.absUrl("href")), level + 1) }
                    else -> node.childNodes().forEach { inline(it, url, level + 1) }
                }
            }
        }
        parent.childNodes().forEach { node ->
            if (node is Element && (node.normalName() in containerTags || node.normalName() in headings ||
                    node.normalName() in setOf("p", "blockquote", "pre", "li", "tr", "figcaption"))) {
                flush(parent.normalName())
                walk(node, depth + 1)
            } else inline(node, null, depth)
        }
        flush(parent.normalName())
    }
    walk(document.body(), 0)
    if (result.none { it is ArticleBlock.Picture }) webAddress(article.image)?.takeIf { it.startsWith("https://") }?.let { result.add(0,ArticleBlock.Picture(it,null)) }
    return result
}
