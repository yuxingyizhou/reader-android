package top.yuxingyizhou.reader

import android.net.Uri
import android.content.Context
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.CancellationException
import java.io.File
import kotlin.math.roundToInt

private val ink = Color(0xFF262923)
private val secondaryInk = Color(0xFF59635A)
private val paper = Color(0xFFF6F3EA)
private val panel = Color(0xFFEAE7DC)
private val line = Color(0xFFD8D8CC)
private val moss = Color(0xFF475E51)
private val tint = Color(0xFFDCE5DA)
private val coverColors = listOf(0xFF586A61, 0xFF766C54, 0xFF586679, 0xFF79564F, 0xFF685D6D)

internal class MainActivity : FragmentActivity() {
    private val state by viewModels<ReaderViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        // The EPUB's last locator lives in Room. Recreate the fragment with a live publication.
        super.onCreate(null)
        enableEdgeToEdge()
        setContent {
            ReaderTheme {
                Surface(Modifier.fillMaxSize(), color = paper) { ReaderRoot(this, state) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        state.checkOnResume()
    }
}

@Composable
private fun ReaderTheme(content: @Composable () -> Unit) {
    MaterialTheme(lightColorScheme(
        primary = moss, onPrimary = Color.White, background = paper, onBackground = ink,
        surface = paper, onSurface = ink, surfaceVariant = panel, onSurfaceVariant = secondaryInk,
        secondaryContainer = tint, onSecondaryContainer = moss, outline = Color(0xFF79867A),
        outlineVariant = line
    ), content = content)
}

@Composable
private fun ReaderRoot(host: MainActivity, state: ReaderViewModel) {
    val signedIn by state.session.collectAsStateWithLifecycle()
    val restoring by state.restoring.collectAsStateWithLifecycle()
    val busy by state.busy.collectAsStateWithLifecycle()
    val notice by state.notice.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(notice) {
        notice?.let {
            snackbar.showSnackbar(it)
            if (state.notice.value == it) state.notice.value = null
        }
    }

    Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        val user = signedIn
        when {
            restoring -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            user == null -> SignIn(busy, state::signIn)
            else -> key(user.account.id) { Library(host, state, user, busy) }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp, vertical = 8.dp))
    }
}

@Composable
private fun SignIn(busy: Boolean, submit: (String, String) -> Unit) {
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val canSignIn = !busy && email.contains('@') && password.isNotBlank()
    val signIn = {
        if (canSignIn) {
            val value = password
            password = ""
            submit(email, value)
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(26.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("朝生暮死", color = moss, fontFamily = FontFamily.Serif, fontSize = 42.sp)
        Spacer(Modifier.height(8.dp))
        Text("登录 Reader 书架", color = secondaryInk, fontSize = 17.sp)
        Spacer(Modifier.height(34.dp))
        OutlinedTextField(email, { email = it }, Modifier.fillMaxWidth(),
            label = { Text("邮箱") }, singleLine = true, enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
            shape = RoundedCornerShape(14.dp))
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(),
            label = { Text("密码") }, singleLine = true, enabled = !busy,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { signIn() }),
            shape = RoundedCornerShape(14.dp))
        Spacer(Modifier.height(24.dp))
        Button(onClick = signIn, enabled = canSignIn, modifier = Modifier.fillMaxWidth()) {
            Text(if (busy) "正在登录…" else "登录")
        }
    }
}

private data class DisplayBook(val remote: ShelfBook?, val local: List<OfflineBook>) {
    val key get() = remote?.entryId ?: local.first().id
    val title get() = remote?.title ?: local.first().title
    val author get() = remote?.author ?: local.first().author
}

private enum class LibraryTab { BOOKS, RSS, ACCOUNT }

@Composable
private fun Library(host: MainActivity, model: ReaderViewModel, user: SignedIn, busy: Boolean) {
    val owner = user.account.id
    val remote by remember(owner) { model.store.shelf.shelf(owner) }.collectAsStateWithLifecycle(emptyList())
    val offline by remember(owner) { model.store.shelf.files(owner) }.collectAsStateWithLifecycle(emptyList())
    val online by remember(owner) { model.store.shelf.onlineHistory(owner) }.collectAsStateWithLifecycle(emptyList())
    val merged = remember(remote, offline) {
        val byEntry = offline.groupBy(OfflineBook::entryId)
        val entryIds = remote.mapTo(mutableSetOf(), ShelfBook::entryId)
        remote.map { DisplayBook(it, byEntry[it.entryId].orEmpty()) } +
            offline.filter { it.entryId !in entryIds }.map { DisplayBook(null, listOf(it)) }
    }
    var tab by rememberSaveable { mutableStateOf(LibraryTab.BOOKS) }
    var query by rememberSaveable { mutableStateOf("") }
    var onlyOffline by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var reading by remember { mutableStateOf<ReadingSelection?>(null) }
    val gridState = rememberLazyGridState()
    val rssList = rememberLazyListState()
    val job = rememberCoroutineScope()
    val rss = remember(user.api) { RssController(user.api, job) { model.rejectSession(user.api, it) } }
    val rssState by rss.state.collectAsStateWithLifecycle()
    LaunchedEffect(rssState.message) {
        rssState.message?.let { model.notice.value = it; rss.clearMessage() }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.import(uri, fileName(host, uri, "book.epub"))
    }
    val activeBook = reading
    if (activeBook != null) {
        EpubReader(host, model, user, activeBook) { reading = null }
        return
    }

    val detail = merged.firstOrNull { it.key == selected }
    if (detail != null) {
        BackHandler { selected = null }
        BookDetail(detail, user.api, model, busy, { selected = null }) { reading = it }
        return
    }
    val article = rssState.selected
    if (tab == LibraryTab.RSS && article != null) {
        key(article.key) { RssReading(article, rssState, rss) { model.notice.value = it } }
        return
    }

    Column(Modifier.fillMaxSize()) {
        if (tab == LibraryTab.ACCOUNT) {
            Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp, vertical = 20.dp)) {
                Text("我的", fontSize = 38.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(28.dp))
                Text(user.account.email, fontSize = 18.sp)
                Text("已下载 ${offline.size} 份 EPUB", color = secondaryInk, modifier = Modifier.padding(top = 8.dp))
                HorizontalDivider(Modifier.padding(vertical = 18.dp))
                TextButton(onClick = model::signOut, enabled = !busy) { Text("退出登录") }
            }
        } else if (tab == LibraryTab.RSS) {
            Box(Modifier.weight(1f).fillMaxWidth()) { RssList(rss, rssState, rssList) }
        } else {
            val matches = remember(merged, query, onlyOffline) {
                val search = query.trim()
                merged.filter { (!onlyOffline || it.local.isNotEmpty()) &&
                    (it.title.contains(search, ignoreCase = true) || it.author.contains(search, ignoreCase = true)) }
            }
            val localRecent = offline.firstOrNull { it.updatedAt != null }
            val onlineRecent = online.firstOrNull { recent ->
                !onlyOffline && recent.updatedAt > (localRecent?.updatedAt ?: 0) &&
                    remote.any { it.entryId == recent.entryId }
            }
            val recent = onlineRecent?.let { recent ->
                val book = remote.first { it.entryId == recent.entryId }
                val downloaded = offline.firstOrNull { it.entryId == book.entryId && it.hash == recent.hash }
                downloaded?.let { ReadingSelection(it.fileRecord()) } ?: ReadingSelection(book, recent.file())
            } ?: localRecent?.let { ReadingSelection(it.fileRecord()) }
            val recentProgress = if (onlineRecent != null) onlineRecent.progression else localRecent?.progression
            LazyVerticalGrid(GridCells.Adaptive(101.dp), state = gridState,
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 22.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.padding(top = 15.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("我的书架", fontSize = 38.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            IconButton(onClick = model::refresh, enabled = !busy) {
                                Icon(Icons.Default.Refresh, contentDescription = "刷新书架")
                            }
                            IconButton(onClick = { picker.launch(arrayOf("application/epub+zip", "application/zip", "application/octet-stream")) },
                                enabled = !busy, modifier = Modifier.background(panel, CircleShape)) {
                                Icon(Icons.Default.Add, contentDescription = "导入 EPUB")
                            }
                        }
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
                        OutlinedTextField(query, { query = it }, Modifier.padding(top = 14.dp).fillMaxWidth(),
                            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                            placeholder = { Text("搜索书名或作者") },
                            singleLine = true, shape = RoundedCornerShape(17.dp))
                    }
                }
                if (query.isBlank() && recent != null) item(span = { GridItemSpan(maxLineSpan) }) {
                    Text("继续阅读", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                    Row(Modifier.padding(top = 10.dp).clip(RoundedCornerShape(20.dp)).background(tint)
                        .clickable { reading = recent }.fillMaxWidth().padding(15.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Cover(recent.book.title, model.store.cover(recent.book), null, Modifier.width(60.dp))
                        Column(Modifier.padding(start = 16.dp).weight(1f)) {
                            Text(recent.book.title, fontSize = 19.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (recent.remote != null) Text("在线阅读", fontSize = 12.sp, color = secondaryInk)
                            recentProgress?.let {
                                Text("已阅读 ${(it * 100).roundToInt()}%", color = secondaryInk, modifier = Modifier.padding(vertical = 7.dp))
                                LinearProgressIndicator(progress = { it.toFloat() }, Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (onlyOffline) "已下载" else "全部书籍", Modifier.weight(1f),
                            fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = { onlyOffline = !onlyOffline }) {
                            Text(if (onlyOffline) "查看全部" else "只看已下载")
                        }
                    }
                }
                if (matches.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(when {
                        query.isNotBlank() -> "没有找到匹配的书"
                        onlyOffline -> "还没有下载的 EPUB"
                        busy -> "正在载入书架…"
                        else -> "书架还是空的"
                    }, color = secondaryInk, modifier = Modifier.padding(bottom = 20.dp))
                }
                items(matches, key = DisplayBook::key) { book ->
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { selected = book.key }) {
                        ShelfCover(book, user.api, model.store, Modifier.fillMaxWidth())
                        Text(book.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 7.dp), lineHeight = 19.sp)
                        Text(book.author, color = secondaryInk, maxLines = 1, fontSize = 12.sp, overflow = TextOverflow.Ellipsis)
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(4.dp)) }
            }
        }

        NavigationBar(containerColor = panel, windowInsets = androidx.compose.foundation.layout.WindowInsets(0.dp)) {
            val colors = NavigationBarItemDefaults.colors(indicatorColor = tint, selectedIconColor = moss,
                selectedTextColor = moss, unselectedIconColor = secondaryInk, unselectedTextColor = secondaryInk)
            NavigationBarItem(selected = tab == LibraryTab.BOOKS, onClick = { tab = LibraryTab.BOOKS }, label = { Text("书架") },
                icon = { Icon(Icons.AutoMirrored.Filled.List, null) }, colors = colors)
            NavigationBarItem(selected = tab == LibraryTab.RSS, onClick = { tab = LibraryTab.RSS }, label = { Text("订阅") },
                icon = { SubscriptionIcon() }, colors = colors)
            NavigationBarItem(selected = tab == LibraryTab.ACCOUNT, onClick = { tab = LibraryTab.ACCOUNT }, label = { Text("我的") },
                icon = { Icon(Icons.Default.Person, null) }, colors = colors)
        }
    }
}

@Composable
private fun SubscriptionIcon() {
    val color = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val unit = size.width / 24f
        val origin = Offset(5f * unit, 19f * unit)
        drawCircle(color, 1.7f * unit, origin)
        for (radius in listOf(7f * unit, 13f * unit)) {
            drawArc(color, -90f, 90f, false, topLeft = origin - Offset(radius, radius),
                size = Size(radius * 2, radius * 2), style = Stroke(2f * unit, cap = StrokeCap.Round))
        }
    }
}

@Composable
private fun BookDetail(book: DisplayBook, api: ReaderApi, model: ReaderViewModel, busy: Boolean,
                       back: () -> Unit, read: (ReadingSelection) -> Unit) {
    var versions by remember(book.key) { mutableStateOf<List<RemoteFile>?>(null) }
    var requested by remember(book.key) { mutableStateOf(false) }
    val remote = book.remote
    LaunchedEffect(book.key, busy) {
        if (remote?.bookId != null && book.local.isEmpty() && !requested && !busy) {
            requested = true
            model.versions(remote) { versions = it }
        }
    }
    val transfer by model.transfer.collectAsState()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回书架") }
            Text("书籍详情", fontWeight = FontWeight.Medium)
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(22.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ShelfCover(book, api, model.store, Modifier.width(101.dp))
                Column(Modifier.weight(1f).padding(start = 18.dp)) {
                    Text(book.title, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 30.sp)
                    if (book.author.isNotBlank()) Text(book.author, color = secondaryInk, modifier = Modifier.padding(top = 8.dp))
                }
            }
            book.remote?.intro?.let { Text(it, Modifier.padding(top = 22.dp), color = secondaryInk, lineHeight = 24.sp) }
            HorizontalDivider(Modifier.padding(vertical = 22.dp))
            for (file in book.local) {
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(file.filename, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("可离线阅读", fontSize = 12.sp, color = secondaryInk)
                    }
                    Button(onClick = { read(ReadingSelection(file.fileRecord())) }) { Text("阅读") }
                }
                if (file.imported) {
                    TextButton(onClick = { model.upload(file.fileRecord()) }, enabled = !busy) { Text("上传到 Reader") }
                }
            }
            if (remote?.bookId != null) {
                TextButton(onClick = { model.versions(remote) { versions = it } }, enabled = !busy) {
                    Text(if (versions == null) "查找云端 EPUB" else "重新查找")
                }
                versions?.let { list ->
                    if (list.isEmpty() && book.local.isEmpty()) Text("这本书暂无云端 EPUB", color = secondaryInk)
                    list.filterNot { cloud -> book.local.any { it.hash == cloud.hash } }.forEach { file ->
                        Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                            Text(file.filename, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { read(ReadingSelection(remote, file)) }, enabled = !busy) { Text("在线阅读") }
                                TextButton(onClick = { model.download(remote, file) }, enabled = !busy) { Text("下载到本机") }
                            }
                        }
                    }
                }
            } else if (book.local.isEmpty()) {
                Text("这本书暂无可下载的 EPUB", color = secondaryInk)
            }
            transfer?.let { value ->
                LinearProgressIndicator(progress = { value }, modifier = Modifier.padding(vertical = 12.dp).fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ShelfCover(book: DisplayBook, api: ReaderApi, store: ReaderStore, modifier: Modifier) {
    val local = book.local.firstNotNullOfOrNull { store.cover(it.fileRecord()) }
    val remote = book.remote
    val privateImage by produceState<File?>(null, local, remote?.privateCoverUrl, remote?.owner) {
        value = null
        if (local == null && remote?.privateCoverUrl != null) {
            value = try {
                store.cachedCover(remote, api)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
        }
    }
    val publicUrl = remote?.coverUrl?.takeIf { Uri.parse(it).scheme == "https" }
    Cover(book.title, local ?: privateImage, publicUrl, modifier)
}

@Composable
private fun Cover(title: String, file: File?, url: String?, modifier: Modifier) {
    val context = LocalContext.current
    val hue = coverColors[Math.floorMod(title.hashCode(), coverColors.size)]
    val image = file ?: url
    var loaded by remember(image) { mutableStateOf(false) }
    Box(modifier.aspectRatio(0.71f).clip(RoundedCornerShape(topStart = 3.dp, bottomStart = 3.dp,
        topEnd = 8.dp, bottomEnd = 8.dp)).background(Color(hue))) {
        if (!loaded) Box(Modifier.fillMaxSize().padding(7.dp), contentAlignment = Alignment.Center) {
            Text(title, color = Color.White, textAlign = TextAlign.Center, fontFamily = FontFamily.Serif,
                fontSize = 14.sp, maxLines = 3, overflow = TextOverflow.Ellipsis, lineHeight = 17.sp)
        }
        if (image != null) {
            val request = remember(image) { ImageRequest.Builder(context).data(image).crossfade(true).build() }
            AsyncImage(model = request, contentDescription = null, modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit, onSuccess = { loaded = true })
        }
    }
}

internal fun fileName(context: Context, uri: Uri, fallback: String): String =
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull() ?: fallback
