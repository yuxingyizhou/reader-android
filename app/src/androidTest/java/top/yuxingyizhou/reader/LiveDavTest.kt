package top.yuxingyizhou.reader

import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Test
import java.io.File

// Opt in only on a disposable emulator. No live endpoints or credentials in the APK.
class LiveDavTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()
    private fun log(s: String) = android.util.Log.i("DavProbe",s)
    @Test fun media() {
        val owner = args.getString("davFixture") ?: run { org.junit.Assume.assumeTrue(false); return }
        val offline = args.getString("offline")=="1"
        val db = LocalLibrary(ctx,owner)
        val main = CoroutineScope(SupervisorJob()+Dispatchers.Main)
        val api = ReaderApi().apply { local=db }
        val controller = SeriesController(ctx,owner,api,main) { error("Reader request") }
        val media = controller.api
        val dav = checkNotNull(media.local)
        val direct = media.direct
        if (!offline) {
            val login=File(ctx.cacheDir,"test-dav")
            val config=login.readLines()
            login.delete()
            val folder=dav.folders(dav.root(config[0],"/"),config[2],config[3]).single { it==config[1].trim('/') }
            dav.scan(dav.root(config[0],folder),config[2],config[3])
        }
        if (offline) check(ctx.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork==null)
        val id=media.list().items.single().id
        val chapters=media.detail(id).chapters
        log("offline=$offline chapters="+chapters.size+" paired="+chapters.count { it.available.size==2 })
        val failures=mutableListOf<String>()
        fun probe(label:String,action:()->Unit) {
            try { action(); log("PASS $label") } catch (e:Exception) {
                failures.add(label)
                log("FAIL $label "+e.javaClass.simpleName+" "+(e as? ApiFailure)?.code+" "+e.message?.take(80)?.substringBefore("http"))
            }
        }
        runBlocking {
            withContext(Dispatchers.Main) { controller.directory(id) }
            withTimeout(5000) { controller.state.first { it.detail!=null } }
        }
        for (n in listOf(6,17,2,94)) {
            val chapter=chapters.first { it.number==n && it.available.size==2 }
            val pdf=checkNotNull(chapter.pdf)
            val audio=checkNotNull(chapter.audio)
            probe("pdf$n") {
                if (offline) {
                    check(direct.file(pdf)!=null)
                    check(pdf.progress.pageOffset==.63 && pdf.progress.position==1.0)
                }
                SeriesPdfDocument.open(ctx,media,pdf).use { doc ->
                    val sizes=doc.pageSizes()
                    val tiles=pdfTiles(sizes,480,1f,emptyMap())
                    log("pdf$n pages="+sizes.size+" tiles="+tiles.size)
                    for (idx in listOf(0,tiles.size*63/100,tiles.lastIndex).distinct()) {
                        val b=doc.render(tiles[idx],480,0)
                        if (idx!=tiles.lastIndex) {
                            val colors=mutableSetOf<Int>()
                            for (x in 0 until b.width step 7) for (y in 0 until b.height step 7) colors.add(b.getPixel(x,y))
                            check(colors.size>3) { "blank tile $idx" }
                        }
                        b.recycle()
                    }
                }
                if (!offline) runBlocking {
                    withContext(Dispatchers.Main) { controller.save(pdf,1.0,false,.63) }
                    withTimeout(5000) { while (media.detail(id).chapters.first { it.id==chapter.id }.pdf!!.progress.pageOffset!=.63) delay(100) }
                }
            }
            probe("play$n") {
                if (offline) check(direct.file(audio)!=null && audio.progress.position>=41)
                runBlocking(Dispatchers.Main) {
                    val player=ExoPlayer.Builder(ctx).build()
                    val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
                    val playback=SeriesPlayback(player,scope,{},{})
                    try {
                        playback.play(controller,chapter,false)
                        withTimeout(34000) {
                            while (!player.isPlaying || player.currentPosition<1200) {
                                check(playback.state.value.error==null) { playback.state.value.error.orEmpty() }
                                delay(200)
                            }
                        }
                        log("playing$n restored="+audio.progress.position+" now="+player.currentPosition+" duration="+player.duration)
                        if (offline) check(kotlin.math.abs(player.currentPosition-audio.progress.position*1000)<2500)
                        else {
                            check(player.isCurrentMediaItemSeekable)
                            playback.seek(41000)
                        }
                        withTimeout(20000) { while (!player.isPlaying || player.currentPosition<42300) delay(200) }
                        playback.pause()
                        delay(500)
                        check(!player.isPlaying)
                        log("pause$n at="+player.currentPosition)
                    } finally { playback.clear(); delay(350); player.release(); scope.cancel() }
                }
            }
            if (!offline) for (asset in chapter.available) probe("download$n-"+asset.kind) {
                direct.download(asset)
                check(direct.file(asset)?.length()==asset.bytes)
            }
        }
        main.cancel()
        db.close()
        check(failures.isEmpty()) { failures.toString() }
    }
}
