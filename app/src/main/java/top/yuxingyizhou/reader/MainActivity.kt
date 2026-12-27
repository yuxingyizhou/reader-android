package top.yuxingyizhou.reader

import android.net.Uri
import android.content.Context
import android.net.ConnectivityManager
import android.graphics.Bitmap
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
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
    companion object {
        init {
            // Allow WebView to draw the next paginated column without navigating to it.
            android.webkit.WebView.enableSlowWholeDocumentDraw()
        }
    }
    private val state by viewModels<ReaderViewModel>()

    var target by mutableStateOf<ReadingSelection?>(null)
    var returnBook: String? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        target?.let { selection ->
            val book = selection.book
            outState.putStringArray("reader", arrayOf(book.owner, book.id, book.entryId, book.bookId, book.hash,
                book.filename, book.title, book.author, book.imported.toString(), selection.remote?.bytes?.toString(), returnBook))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The EPUB's last locator lives in Room. Recreate the fragment with a live publication.
        super.onCreate(null)
        savedInstanceState?.getStringArray("reader")?.takeIf { it.size == 11 }?.let { raw ->
            val v: Array<out String?> = raw
            val book = LocalBook(raw[0], raw[1], v[2], v[3], raw[4], raw[5], raw[6], raw[7], raw[8].toBoolean())
            target = ReadingSelection(book, v[9]?.toLongOrNull()?.let { RemoteFile(book.id, book.filename, it, book.hash) })
            returnBook = v[10]
        }
        enableEdgeToEdge()
        setContent {
            ReaderTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { ReaderRoot(this, state) }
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
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("series-style", 0) }
    var dark by remember { mutableStateOf(prefs.getBoolean("night", false)) }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "night") dark = prefs.getBoolean("night", false)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    MaterialTheme(if (dark) androidx.compose.material3.darkColorScheme(
        primary = Color(0xFFB5D5B6), background = Color(0xFF191D1A), surface = Color(0xFF191D1A),
        surfaceVariant = Color(0xFF29302B), secondaryContainer = Color(0xFF374C39)
    ) else lightColorScheme(
        primary = moss, onPrimary = Color.White, background = paper, onBackground = ink,
        surface = paper, onSurface = ink, surfaceVariant = panel, onSurfaceVariant = secondaryInk,
        secondaryContainer = tint, onSecondaryContainer = moss, outline = Color(0xFF79867A),
        outlineVariant = line
    ), content = content)
}

@Composable
private fun ReaderRoot(host: MainActivity, state: ReaderViewModel) {
    val site by state.server.collectAsStateWithLifecycle()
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

    val owner = signedIn?.account?.id
    val readingState = remember(owner) { mutableStateOf(host.target?.takeIf { it.book.owner == owner }) }
    val safe = WindowInsets.safeDrawing
    val insets = if (!restoring && readingState.value?.book?.filename?.bookExt == "epub")
        safe.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom) else safe
    Box(Modifier.fillMaxSize().windowInsetsPadding(insets).imePadding()) {
        val user = signedIn
        when {
            restoring -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            user == null -> key(site) { SignIn(busy, state::signIn, site, state) }
            else -> key(user.account.id) { Library(host, state, user, busy, readingState) }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp, vertical = 8.dp))
    }
}

@Composable
private fun SignIn(busy: Boolean, submit: (String, String) -> Unit, site: Server?, model: ReaderViewModel) {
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
        Text("朝生暮死", color = MaterialTheme.colorScheme.primary, fontFamily = FontFamily.Serif, fontSize = 42.sp)
        Spacer(Modifier.height(8.dp))
        Text("登录 Reader 书架", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 17.sp)
        TextButton(model::device,enabled = !busy) { Text("仅在本机使用 · 无需登录") }
        var address by remember { mutableStateOf(site?.origin.orEmpty()) }
        var editing by remember { mutableStateOf(site == null) }
        var accepted by remember(address) { mutableStateOf(false) }
        val numeric = address.trim().matches(Regex("""(?:[0-9]{1,3}\.){3}[0-9]{1,3}:[0-9]{1,5}"""))
        val http = numeric || address.trim().startsWith("http://", ignoreCase = true)
        Spacer(Modifier.height(18.dp))
        if (editing || site == null) {
            OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(), enabled = !busy,
                label = { Text("Reader 服务器地址") }, singleLine = true)
            Text("HTTPS 域名或 http://192.168.1.20:17840")
            if (http) Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Checkbox(accepted, { accepted = it })
                Text("我了解 HTTP 明文传输可能泄露密码、会话和阅读内容", color = MaterialTheme.colorScheme.error)
            }
            Button({ model.connect(if (numeric) "http://" + address.trim() else address); if (address == site?.origin) editing = false },
                enabled = !busy && address.isNotBlank() && (!http || accepted)) { Text("测试并连接") }
            return@Column
        }
        Text(site.origin)
        if (site.origin.startsWith("http:")) Text("HTTP 明文连接", color = MaterialTheme.colorScheme.error)
        TextButton({ editing = true; password = ""; email = "" }, enabled = !busy) { Text("切换服务器") }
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
        if (site.registration) TextButton({ model.register(email, password); password = "" }, enabled = canSignIn) { Text("注册账号") }
    }
}

internal data class DisplayBook(val remote: ShelfBook?, val local: List<OfflineBook>, val cloudFilename:String?=null) {
    val key get() = remote?.entryId ?: local.first().entryId ?: local.first().id
    private val edited get() = local.firstOrNull { it.edited }
    val intro get() = edited?.intro ?: remote?.intro ?: local.firstOrNull()?.intro
    val title get() = edited?.title ?: remote?.title ?: local.first().title
    val author get() = edited?.author ?: remote?.author ?: local.first().author
}

private enum class LibraryTab(val label: String) {
    HOME("首页"), BOOKS("书架"), SERIES("专栏"), RSS("订阅"), SEARCH("搜索"), SETTINGS("设置")
}

@Composable
private fun Library(host: MainActivity, model: ReaderViewModel, user: SignedIn, busy: Boolean, readingState: androidx.compose.runtime.MutableState<ReadingSelection?>) {
    val owner = user.account.id
    val remote by remember(owner) { model.store.shelf.shelf(owner) }.collectAsStateWithLifecycle(emptyList())
    val storedFiles by remember(owner) { model.store.shelf.files(owner) }.collectAsStateWithLifecycle(emptyList())
    val db=checkNotNull(user.api.local)
    val epoch by db.changes.collectAsStateWithLifecycle()
    val details by produceState<Map<String,org.json.JSONObject>>(emptyMap(),owner,epoch,storedFiles,remote) {
        value=withContext(Dispatchers.IO) {
            (storedFiles.mapNotNull { it.entryId }+remote.map { it.entryId }).distinct().mapNotNull { id->db.get("book:"+id)?.let { id to it } }.toMap()
        }
    }
    val offline=storedFiles.map { file ->
        val d=details[file.entryId]
        if(d==null)file else file.copy(title=d.optString("title",file.title),author=d.stringOrNull("author")?:file.author,
            intro=d.stringOrNull("intro")?:file.intro,edited=true)
    }
    val online by remember(owner) { model.store.shelf.onlineHistory(owner) }.collectAsStateWithLifecycle(emptyList())
    val books = remember(remote, offline, online, details) {
        val files = offline.groupBy(OfflineBook::entryId)
        val history = online.groupBy(OnlineHistory::entryId)
        val entryIds = remote.mapTo(mutableSetOf(), ShelfBook::entryId)
        val booksById = remote.mapNotNullTo(hashSetOf(), ShelfBook::bookId)
        val combined = remote.map { shelf ->
            val versions = (files[shelf.entryId].orEmpty() + shelf.bookId?.let { files[it] }.orEmpty())
                .distinctBy(OfflineBook::id).sortedByDescending(OfflineBook::updatedAt)
            DisplayBook(shelf, versions, details[shelf.entryId]?.stringOrNull("filename"))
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
    val refreshId by model.refreshId.collectAsStateWithLifecycle()
    val cloudProgress by produceState<List<RemoteReadingProgress>>(user.api.lastReading, user.api, refreshId, tab) {
        if (owner == DEVICE || tab != LibraryTab.HOME) return@produceState
        if (host.getSystemService(ConnectivityManager::class.java).activeNetwork != null) {
            try {
                value = withContext(Dispatchers.IO) { user.api.recentReading() }.also { user.api.lastReading = it }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: ApiFailure) {
                model.rejectSession(user.api, failure)
            } catch (_: Exception) {
                // The existing local history is still available.
            }
        }
    }
    val featured = remember(books, cloudProgress, owner, online,remote) {
        val activeIds=remote.mapNotNull { it.bookId }.toSet()
        inProgressBooks(books, cloudProgress.filter { it.bookId in activeIds }, owner, online)
    }
    val nextOnline = featured.firstOrNull()?.takeIf { it.reading?.remote != null || (it.reading == null && it.cloud?.uploadId != null) }
    var section by rememberSaveable { mutableStateOf(ShelfSection.BOOKS) }
    var query by rememberSaveable { mutableStateOf("") }
    var downloads by rememberSaveable { mutableStateOf(false) }
    var order by rememberSaveable { mutableStateOf(BookOrder.ADDED) }
    var selected by rememberSaveable { mutableStateOf(host.returnBook?.takeIf { host.target?.book?.owner == owner }) }
    var reading by readingState
    var preparedVersion by remember(user.api, nextOnline?.cloud) { mutableStateOf<RemoteFile?>(null) }
    LaunchedEffect(nextOnline, tab, selected, reading) {
        if (nextOnline != null && reading == null && selected == null && tab == LibraryTab.HOME) {
            kotlinx.coroutines.delay(400)
            if (!model.canPrepareOnline()) return@LaunchedEffect
            val target = nextOnline.reading ?: nextOnline.cloud?.let { cloud ->
                val version = try {
                    withContext(Dispatchers.IO) { user.api.readingVersion(cloud) }
                } catch (failure: ApiFailure) {
                    model.rejectSession(user.api, failure)
                    null
                } catch (_: java.io.IOException) { null } ?: return@LaunchedEffect
                preparedVersion = version
                ReadingSelection(nextOnline.display.remote ?: cloud.homeShelf(owner), version)
            }
            if (target != null) model.prepareOnline(target)
        }
    }
    androidx.compose.runtime.SideEffect {
        host.target = reading
        host.returnBook = selected
    }
    var openingBook by remember { mutableStateOf(false) }
    val grid = rememberLazyGridState()
    val savedList = rememberLazyListState()
    val rssList = rememberLazyListState()
    val job = rememberCoroutineScope()
    val marks = remember(user.api) { ArticleMarks() }
    val rss = remember(user.api) { RssController(user.api, job, marks) { model.rejectSession(user.api, it) } }
    val favorites = remember(user.api) { RssController(user.api, job, marks) { model.rejectSession(user.api, it) } }
    val rssState by rss.state.collectAsStateWithLifecycle()
    val saved by favorites.state.collectAsStateWithLifecycle()
    val series = model.series(user)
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

    LaunchedEffect(tab, epoch) {
        if (tab == LibraryTab.RSS && epoch>0 && rssState.selected==null) rss.reload()
        if (tab == LibraryTab.SERIES) {
            series.start()
            if (epoch>0 && !seriesState.inDirectory) series.home()
        }
    }

    LaunchedEffect(rssState.message) {
        rssState.message?.let { model.notice.value = it; rss.clearMessage() }
    }
    LaunchedEffect(tab, section) {
        if (tab == LibraryTab.BOOKS && section == ShelfSection.FAVORITES) favorites.reloadFavorites()
        if (tab == LibraryTab.RSS && rss.state.value.filter == RssFilter.STARRED) rss.reloadFavorites()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if(uris.isNotEmpty()) model.prepareBooks(uris)
    }
    val importBook = { picker.launch(arrayOf("*/*")) }
    val pending by model.drafts.collectAsStateWithLifecycle()
    if(pending.isNotEmpty() && pending.first().owner==owner){
        ImportPreview(model,user,pending,busy)
        return
    }
    val openBook: (DisplayBook) -> Unit = { selected = it.key }
    val showBooks = { section = ShelfSection.BOOKS; downloads = false; tab = LibraryTab.BOOKS }

    reading?.let { active ->
        if(active.book.filename.bookExt!="epub") DocumentReader(model,user,active){reading=null}
        else EpubReader(host, model, user, active) { reading = null }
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
                    refreshId = refreshId, loadActivity = user.api::readingDays, settings = { tab = LibraryTab.SETTINGS }, showShelf = showBooks) { book, primary ->
                    val cloud = book.cloud
                    val shelf = book.display.remote ?: cloud?.homeShelf(owner)
                    when {
                        !primary -> openBook(book.display)
                        book.reading != null -> reading = book.reading
                        cloud?.uploadId != null && shelf != null && !openingBook -> {
                            openingBook = true
                            job.launch {
                                try {
                                    val matching = preparedVersion?.takeIf { it.id == cloud.uploadId && it.hash == cloud.hash && nextOnline?.cloud == cloud }
                                        ?: withContext(Dispatchers.IO) { user.api.readingVersion(cloud) }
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
                LibraryTab.SETTINGS -> ReaderSettings(user.account, user.api.local, busy,
                    downloads = { section = ShelfSection.BOOKS; downloads = true; tab = LibraryTab.BOOKS },
                    importBook = importBook, rss = { tab = LibraryTab.RSS }, signOut = model::signOut)
            }
        }

        if (tab != LibraryTab.SERIES) audioState.chapter?.let {
            SeriesAudioBar(it, audioState, seriesState, series, audio)
        }
        NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceVariant, windowInsets = androidx.compose.foundation.layout.WindowInsets(0.dp)) {
            val colors = NavigationBarItemDefaults.colors(indicatorColor = MaterialTheme.colorScheme.secondaryContainer, selectedIconColor = MaterialTheme.colorScheme.primary,
                selectedTextColor = MaterialTheme.colorScheme.primary, unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant, unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant)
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
    var editing by remember(book.key) { mutableStateOf<OfflineBook?>(null) }
    editing?.let { file ->
        var title by rememberSaveable(file.hash) { mutableStateOf(if (file.edited) file.title else book.remote?.title ?: file.title) }
        var author by rememberSaveable(file.hash) { mutableStateOf(if (file.edited) file.author else book.remote?.author ?: file.author) }
        var intro by rememberSaveable(file.hash) { mutableStateOf(if (file.edited) file.intro.orEmpty() else book.remote?.intro ?: file.intro.orEmpty()) }
        var category by rememberSaveable(file.hash) { mutableStateOf("") }
        var tags by rememberSaveable(file.hash) { mutableStateOf("") }
        var ready by remember(file.hash) { mutableStateOf(file.entryId==null) }
        LaunchedEffect(file.hash){
            val data=withContext(Dispatchers.IO){ api.local?.get(if(file.entryId==null)"draftInfo:"+file.hash else "book:"+file.entryId) }
            category=data?.stringOrNull("category").orEmpty()
            val list=data?.optJSONArray("tags")
            tags=if(list==null) "" else (0 until list.length()).joinToString("，"){list.getString(it)}
            ready=true
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { if (!busy) editing = null },
            title = { Text(if(file.entryId==null)"编辑本机资料" else "编辑书籍资料") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(title, { title = it.take(if(file.entryId==null)200 else 120) }, label = { Text("书名") }, singleLine = true)
                    OutlinedTextField(author, { author = it.take(if(file.entryId==null)200 else 100) }, label = { Text("作者") }, singleLine = true)
                    if(ready){
                        OutlinedTextField(category,{category=it.take(60)},label={Text("分类")},singleLine=true)
                        OutlinedTextField(tags,{tags=it.take(300)},label={Text("标签，用逗号分隔")},singleLine=true)
                    }
                    OutlinedTextField(intro, { intro = it.take(if(file.entryId==null)6000 else 4000) }, label = { Text("简介") }, minLines = 3, maxLines = 7)
                }
            },
            confirmButton = {
                Button({ model.editBook(file, title, author, intro, category,tags) { editing = null } },
                    enabled = ready && !busy && title.isNotBlank() && (file.entryId==null || (author.isNotBlank() && author.length<=100 && title.length<=120 && intro.length<=4000))) { Text("保存") }
            },
            dismissButton = { TextButton({ editing = null }, enabled = !busy) { Text("取消") } }
        )
    }
    var repair by remember(book.key) { mutableStateOf(0) }
    val valid by produceState<Set<String>?>(null, book.local, repair) {
        value = withContext(Dispatchers.IO) { book.local.filter { model.store.valid(it.fileRecord()) }.map { it.hash }.toSet() }
    }
    var versions by remember(book.key) { mutableStateOf<List<RemoteFile>?>(null) }
    var requested by remember(book.key) { mutableStateOf(false) }
    val remote = book.remote
    LaunchedEffect(book.key, busy) {
        if (remote?.bookId != null && book.local.isEmpty() && !requested && !busy) {
            requested = true
            model.versions(remote) { versions = it }
        }
    }
    LaunchedEffect(versions, valid) {
        val candidate = versions?.firstOrNull { valid?.contains(it.hash) == false }
        if (candidate != null && remote != null) model.prepareOnline(ReadingSelection(remote, candidate))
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
                    if (book.author.isNotBlank()) Text(book.author, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                }
            }
            book.intro?.takeIf(String::isNotBlank)?.let { Text(it, Modifier.padding(top = 22.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 24.sp) }
            HorizontalDivider(Modifier.padding(vertical = 22.dp))
            for (file in book.local) {
                if (book.local.size > 1) Text(file.title + " · " + file.author)
                TextButton({ editing = file }, enabled = !busy) { Text(if(file.entryId==null)"编辑本机资料" else "编辑书籍资料") }
                if (valid?.contains(file.hash) != true) {
                    Text(if (valid == null) "正在校验文件…" else "本地文件缺失或损坏，请重新下载或导入")
                    continue
                }
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(file.filename, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("可离线阅读", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Button(onClick = { read(ReadingSelection(file.fileRecord())) }) { Text("阅读") }
                }
                if (file.imported && file.owner != DEVICE && file.entryId==null) {
                    TextButton(onClick = { model.upload(file.fileRecord()) }, enabled = !busy) { Text("上传到 Reader") }
                }
            }
            if (remote?.bookId != null) {
                TextButton(onClick = { model.versions(remote) { versions = it } }, enabled = !busy) {
                    Text(if (versions == null) "查找云端图书" else "重新查找")
                }
                versions?.let { list ->
                    if (list.isEmpty() && book.local.isEmpty()) Text("这本书暂无云端图书", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    list.filterNot { cloud -> valid == null || valid?.contains(cloud.hash) == true }.forEach { file ->
                        Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                            Text(file.filename, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { read(ReadingSelection(remote, file)) }, enabled = !busy) { Text("在线阅读") }
                                TextButton(onClick = { model.download(remote, file) { repair++ } }, enabled = !busy) { Text("下载到本机") }
                            }
                        }
                    }
                }
            } else if (book.local.isEmpty()) {
                Text("这本书暂无可下载的图书", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            transfer?.let { value ->
                LinearProgressIndicator(progress = { value }, modifier = Modifier.padding(vertical = 12.dp).fillMaxWidth())
            }
        }
    }
}

@Composable
internal fun ShelfCover(book: DisplayBook, api: ReaderApi, store: ReaderStore, modifier: Modifier) {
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

internal fun fallbackCoverColor(title: String) =
    Color(coverColors[Math.floorMod(title.hashCode(), coverColors.size)])

@Composable
private fun Cover(title: String, file: File?, url: String?, modifier: Modifier) {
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
            val request = remember(image) {
                ImageRequest.Builder(context).data(image).crossfade(true).build()
            }
            AsyncImage(model = request, contentDescription = null, modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit, onSuccess = { loaded = true })
        }
    }
}

internal fun coverSwatch(bitmap: Bitmap): Color? {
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
