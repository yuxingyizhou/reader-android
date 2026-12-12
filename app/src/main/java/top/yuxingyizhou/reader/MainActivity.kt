package top.yuxingyizhou.reader

import android.net.Uri
import android.content.Context
import android.net.ConnectivityManager
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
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
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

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

internal data class DisplayBook(val remote: ShelfBook?, val local: List<OfflineBook>) {
    val key get() = remote?.entryId ?: local.first().entryId ?: local.first().id
    val title get() = remote?.title ?: local.first().title
    val author get() = remote?.author ?: local.first().author
}

private enum class LibraryTab(val label: String) {
    HOME("首页"), BOOKS("书架"), SERIES("专栏"), RSS("订阅"), SEARCH("搜索"), SETTINGS("设置")
}

@Composable
private fun Library(host: MainActivity, model: ReaderViewModel, user: SignedIn, busy: Boolean) {
    val owner = user.account.id
    val remote by remember(owner) { model.store.shelf.shelf(owner) }.collectAsStateWithLifecycle(emptyList())
    val offline by remember(owner) { model.store.shelf.files(owner) }.collectAsStateWithLifecycle(emptyList())
    val online by remember(owner) { model.store.shelf.onlineHistory(owner) }.collectAsStateWithLifecycle(emptyList())
    val books = remember(remote, offline, online) {
        val files = offline.groupBy(OfflineBook::entryId)
        val history = online.groupBy(OnlineHistory::entryId)
        val entryIds = remote.mapTo(mutableSetOf(), ShelfBook::entryId)
        val booksById = remote.mapNotNullTo(hashSetOf(), ShelfBook::bookId)
        val combined = remote.map { shelf ->
            val versions = (files[shelf.entryId].orEmpty() + shelf.bookId?.let { files[it] }.orEmpty())
                .distinctBy(OfflineBook::id).sortedByDescending(OfflineBook::updatedAt)
            DisplayBook(shelf, versions)
        } + offline.filter { it.entryId !in entryIds && it.entryId !in booksById }
            .groupBy { it.entryId ?: it.id }.values.map { DisplayBook(null, it) }
        combined.map { display ->
            val local = display.local.firstOrNull()
            val addedAt = display.remote?.addedAt?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
                ?: (local?.let { model.store.path(it.fileRecord()).lastModified() } ?: 0L)
            val latestOnline = listOfNotNull(history[display.key]?.firstOrNull(),
                history[display.remote?.bookId]?.firstOrNull()).maxByOrNull(OnlineHistory::updatedAt)
                ?.takeIf { it.updatedAt > (local?.updatedAt ?: 0L) }
            if (latestOnline != null && display.remote != null) {
                val downloaded = display.local.firstOrNull { it.hash == latestOnline.hash }
                val selection = downloaded?.let { ReadingSelection(it.fileRecord()) }
                    ?: ReadingSelection(display.remote, latestOnline.file())
                HomeBook(display, selection, latestOnline.progression, latestOnline.updatedAt, addedAt)
            } else {
                HomeBook(display, local?.let { ReadingSelection(it.fileRecord()) }, local?.progression, local?.updatedAt, addedAt)
            }
        }
    }
    var tab by rememberSaveable { mutableStateOf(LibraryTab.HOME) }
    val cloudProgress by produceState<List<RemoteReadingProgress>>(emptyList(), user.api) {
        if (host.getSystemService(ConnectivityManager::class.java).activeNetwork != null) {
            try {
                value = withContext(Dispatchers.IO) { user.api.recentReading() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: ApiFailure) {
                model.rejectSession(user.api, failure)
            } catch (_: Exception) {
                // The existing local history is still available.
            }
        }
    }
    val featured = remember(books, cloudProgress, owner, online) { inProgressBooks(books, cloudProgress, owner, online) }
    var section by rememberSaveable { mutableStateOf(ShelfSection.BOOKS) }
    var query by rememberSaveable { mutableStateOf("") }
    var downloads by rememberSaveable { mutableStateOf(false) }
    var order by rememberSaveable { mutableStateOf(BookOrder.ADDED) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var reading by remember { mutableStateOf<ReadingSelection?>(null) }
    var openingBook by remember { mutableStateOf(false) }
    val grid = rememberLazyGridState()
    val savedList = rememberLazyListState()
    val rssList = rememberLazyListState()
    val job = rememberCoroutineScope()
    val rss = remember(user.api) { RssController(user.api, job) { model.rejectSession(user.api, it) } }
    val favorites = remember(user.api) { RssController(user.api, job) { model.rejectSession(user.api, it) } }
    val rssState by rss.state.collectAsStateWithLifecycle()
    val saved by favorites.state.collectAsStateWithLifecycle()
    val series = remember(user.api) {
        SeriesController(host.applicationContext, owner, user.api, job) { model.rejectSession(user.api, it) }
    }
    val audio = remember(series) {
        SeriesAudio(host.applicationContext, series, job)
    }
    val seriesState by series.state.collectAsStateWithLifecycle()
    val audioState by audio.state.collectAsStateWithLifecycle()
    val directoryList = rememberLazyListState()
    var chapterQuery by rememberSaveable { mutableStateOf("") }

    DisposableEffect(host, audio) {
        audio.connect()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> audio.checkpoint()
                Lifecycle.Event.ON_START -> series.flushAll()
                else -> Unit
            }
        }
        host.lifecycle.addObserver(observer)
        onDispose {
            host.lifecycle.removeObserver(observer)
            audio.close()
        }
    }
    LaunchedEffect(tab) {
        if (tab == LibraryTab.SERIES) series.start()
    }

    LaunchedEffect(rssState.message) {
        rssState.message?.let { model.notice.value = it; rss.clearMessage() }
    }
    LaunchedEffect(tab, section) {
        if (tab == LibraryTab.BOOKS && section == ShelfSection.FAVORITES) favorites.reloadFavorites()
        if (tab == LibraryTab.RSS && rss.state.value.filter == RssFilter.STARRED) rss.reloadFavorites()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.import(uri, fileName(host, uri, "book.epub"))
    }
    val importBook = { picker.launch(arrayOf("application/epub+zip", "application/zip", "application/octet-stream")) }
    val openBook: (DisplayBook) -> Unit = { selected = it.key }
    val showBooks = { section = ShelfSection.BOOKS; downloads = false; tab = LibraryTab.BOOKS }

    reading?.let { active ->
        EpubReader(host, model, user, active) { reading = null }
        return
    }
    val selectedBook = selected?.let { id ->
        books.firstOrNull { it.display.key == id || it.bookId == id }
            ?: featured.firstOrNull { it.display.key == id }
    }
    selectedBook?.let { detail ->
        BackHandler { selected = null }
        BookDetail(detail.display, user.api, model, busy, { selected = null }) { reading = it }
        return
    }
    val lesson = seriesState.lesson
    if (tab == LibraryTab.SERIES && lesson != null) {
        key(lesson.id) { SeriesLesson(lesson, seriesState, audioState, series, audio) }
        return
    }
    val activeArticles = if (tab == LibraryTab.RSS) rssState to rss else saved to favorites
    val article = activeArticles.first.selected
    if (article != null && (tab == LibraryTab.RSS || (tab == LibraryTab.BOOKS && section == ShelfSection.FAVORITES))) {
        key(article.key) { RssReading(article, activeArticles.first, activeArticles.second) { model.notice.value = it } }
        return
    }
    BackHandler(tab != LibraryTab.HOME) {
        if (tab == LibraryTab.SERIES && seriesState.inDirectory) series.home()
        else tab = LibraryTab.HOME
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                LibraryTab.HOME -> ReaderHome(featured, user.api, model.store, books.size,
                    books.count { it.display.local.isNotEmpty() }, busy, openingBook,
                    loadActivity = user.api::readingDays, settings = { tab = LibraryTab.SETTINGS }, showShelf = showBooks) { book, primary ->
                    val cloud = book.cloud
                    val shelf = book.display.remote ?: cloud?.homeShelf(owner)
                    when {
                        !primary -> openBook(book.display)
                        book.reading != null -> reading = book.reading
                        cloud?.uploadId != null && shelf != null && !openingBook -> {
                            openingBook = true
                            job.launch {
                                try {
                                    val matching = withContext(Dispatchers.IO) { user.api.readingVersion(cloud) }
                                    if (tab == LibraryTab.HOME && selected == null && reading == null) {
                                        if (matching != null) reading = ReadingSelection(shelf, matching).copy(resume = cloud)
                                        else openBook(book.display)
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: ApiFailure) {
                                    model.rejectSession(user.api, failure)
                                    if (tab == LibraryTab.HOME) model.notice.value = "暂时无法打开图书，请重试。"
                                } catch (_: java.io.IOException) {
                                    if (tab == LibraryTab.HOME) model.notice.value = "暂时无法打开图书，请重试。"
                                } finally {
                                    openingBook = false
                                }
                            }
                        }
                        else -> openBook(book.display)
                    }
                }
                LibraryTab.BOOKS -> Bookshelf(section, { section = it }, books, downloads,
                    { downloads = it; job.launch { grid.scrollToItem(0) } },
                    order, { order = it; job.launch { grid.scrollToItem(0) } }, grid, savedList, saved, favorites,
                    busy, model.store, user.api, { tab = LibraryTab.SEARCH }, model::refresh, importBook, openBook)
                LibraryTab.RSS -> RssList(rss, rssState, rssList)
                LibraryTab.SERIES -> SeriesBrowse(seriesState, audioState, series, audio, directoryList, chapterQuery, {
                    chapterQuery = it
                    job.launch { directoryList.scrollToItem(0) }
                }) { id, chapter, kind ->
                    chapterQuery = ""
                    job.launch { directoryList.scrollToItem(0) }
                    series.directory(id, chapter, kind)
                }
                LibraryTab.SEARCH -> LibrarySearch(query, { query = it }, books, model.store, user.api, openBook)
                LibraryTab.SETTINGS -> ReaderSettings(user.account, busy,
                    downloads = { section = ShelfSection.BOOKS; downloads = true; tab = LibraryTab.BOOKS },
                    importBook = importBook, rss = { tab = LibraryTab.RSS }, signOut = model::signOut)
            }
        }

        if (tab != LibraryTab.SERIES) audioState.chapter?.let {
            SeriesAudioBar(it, audioState, seriesState, series, audio)
        }
        NavigationBar(containerColor = panel, windowInsets = androidx.compose.foundation.layout.WindowInsets(0.dp)) {
            val colors = NavigationBarItemDefaults.colors(indicatorColor = tint, selectedIconColor = moss,
                selectedTextColor = moss, unselectedIconColor = secondaryInk, unselectedTextColor = secondaryInk)
            LibraryTab.entries.filter { it != LibraryTab.SETTINGS }.forEach { destination ->
                NavigationBarItem(selected = tab == destination, onClick = { tab = destination },
                    label = { Text(destination.label, maxLines = 1, fontSize = 12.sp) },
                    icon = {
                        when (destination) {
                            LibraryTab.HOME -> Icon(Icons.Default.Home, null)
                            LibraryTab.BOOKS -> Icon(Icons.AutoMirrored.Filled.List, null)
                            LibraryTab.RSS -> SubscriptionIcon()
                            LibraryTab.SERIES -> SeriesIcon()
                            LibraryTab.SEARCH -> Icon(Icons.Default.Search, null)
                            LibraryTab.SETTINGS -> Icon(Icons.Default.Settings, null)
                        }
                    }, colors = colors)
            }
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
internal fun ShelfCover(book: DisplayBook, api: ReaderApi, store: ReaderStore, modifier: Modifier,
                        onColor: ((Color) -> Unit)? = null) {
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
    Cover(book.title, local ?: privateImage, publicUrl, modifier, onColor)
}

internal fun fallbackCoverColor(title: String) =
    Color(coverColors[Math.floorMod(title.hashCode(), coverColors.size)])

@Composable
private fun Cover(title: String, file: File?, url: String?, modifier: Modifier, onColor: ((Color) -> Unit)? = null) {
    val context = LocalContext.current
    val image = file ?: url
    var loaded by remember(image) { mutableStateOf(false) }
    Box(modifier.aspectRatio(0.71f).clip(RoundedCornerShape(topStart = 3.dp, bottomStart = 3.dp,
        topEnd = 8.dp, bottomEnd = 8.dp)).background(fallbackCoverColor(title))) {
        if (!loaded) Box(Modifier.fillMaxSize().padding(7.dp), contentAlignment = Alignment.Center) {
            Text(title, color = Color.White, textAlign = TextAlign.Center, fontFamily = FontFamily.Serif,
                fontSize = 14.sp, maxLines = 3, overflow = TextOverflow.Ellipsis, lineHeight = 17.sp)
        }
        if (image != null) {
            val request = remember(image, onColor != null) {
                ImageRequest.Builder(context).data(image).allowHardware(onColor == null).crossfade(true).build()
            }
            AsyncImage(model = request, contentDescription = null, modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit, onSuccess = { result ->
                    loaded = true
                    if (onColor != null) (result.result.drawable as? BitmapDrawable)?.bitmap?.let { bitmap ->
                        coverSwatch(bitmap)?.let(onColor)
                    }
                })
        }
    }
}

private fun coverSwatch(bitmap: Bitmap): Color? {
    if (bitmap.config == Bitmap.Config.HARDWARE || bitmap.width == 0 || bitmap.height == 0) return null
    var red = 0f
    var green = 0f
    var blue = 0f
    var total = 0f
    for (y in 1..11) for (x in 1..8) {
        val color = Color(bitmap.getPixel(bitmap.width * x / 9, bitmap.height * y / 12))
        val max = maxOf(color.red, color.green, color.blue)
        val min = minOf(color.red, color.green, color.blue)
        if (max < .12f || min > .93f || color.alpha < .9f) continue
        val weight = .25f + max - min
        red += color.red * weight
        green += color.green * weight
        blue += color.blue * weight
        total += weight
    }
    return if (total > 0) Color(red / total, green / total, blue / total) else null
}

internal fun fileName(context: Context, uri: Uri, fallback: String): String =
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull() ?: fallback
