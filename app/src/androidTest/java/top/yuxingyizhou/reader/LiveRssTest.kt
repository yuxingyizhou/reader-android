package top.yuxingyizhou.reader

import androidx.test.platform.app.InstrumentationRegistry

import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.request.ErrorResult
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withPermit
import org.junit.Test
import java.io.File
import okhttp3.HttpUrl.Companion.toHttpUrl

class LiveRssTest {
    @Test fun sources() {
        val args=InstrumentationRegistry.getArguments()
        val owner=args.getString("rssFixture") ?: return
        val offline=args.getString("offline")=="1"
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        if (offline) check(ctx.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork==null)
        val db=LocalLibrary(ctx,owner)
        val rss=db.rss
        val input=File(ctx.cacheDir,"sample.opml")
        if (!offline && input.exists()) {
            val text=input.readText()
            input.delete()
            rss.opml(text,true,true)
        }
        val saved=generateSequence(1) { it+1 }.map { rss.saved(it) }.takeWhile { it.first.isNotEmpty() }.flatMap { it.first }.associateBy { it.key }
        val sources=rss.sources()
        check(sources.isNotEmpty())
        val log=File(ctx.cacheDir,if(offline) "off.tsv" else "on.tsv")
        log.writeText("")
        fun report(msg:String) {
            synchronized(log) { log.appendText(msg+"\n") }
            android.util.Log.i("RssProbe",msg)
        }
        val pool=Dispatchers.IO.limitedParallelism(4)
        val slots=kotlinx.coroutines.sync.Semaphore(3)
        runBlocking {
            sources.map { s -> async(pool) { slots.withPermit {
                val url=checkNotNull(s.url)
                val name=url.toHttpUrl().host
                try {
                    if (offline && db.get("feed:"+s.id)==null) return@async
                    val page=rss.feed(url,!offline,null)
                    val entries=page.articles.map { rss.detail(RssEntry(s.id,s.title,it)) }
                    var best:RssEntry?=null
                    var image:String?=null
                    var readable=0
                    var maxLength=0
                    var dated=0
                    var withPic=0
                    for (entry in entries) {
                        if (entry.article.publishedAt!=null) dated++
                        val blocks=articleBlocks(entry.article)
                        val length=blocks.filterIsInstance<ArticleBlock.Paragraph>().sumOf { it.spans.sumOf { span -> span.text.trim().length } }
                        val src=blocks.filterIsInstance<ArticleBlock.Picture>().firstOrNull()?.url
                        if (src!=null) withPic++
                        if (length>0) readable++
                        maxLength=maxOf(maxLength,length)
                        if (best==null || (image==null && src!=null)) { best=entry;image=src }
                    }
                    val sample=rss.open(checkNotNull(best))
                    val opened=articleBlocks(sample.article)
                    if (best.article.body==null && opened.any { it is ArticleBlock.Paragraph }) readable++
                    val openedSize=opened.filterIsInstance<ArticleBlock.Paragraph>().sumOf { it.spans.sumOf { span -> span.text.trim().length } }
                    image=opened.filterIsInstance<ArticleBlock.Picture>().firstOrNull()?.url
                    if (!offline) rss.change(sample,true,true)
                    val star=if(offline) saved[sample.key]?.let { rss.detail(it) } else rss.detail(sample)
                    check(star?.mark==RssMark(true,true) && star.key==sample.key && star.article.body==sample.article.body)
                    val result=if (image==null) "-" else try {
                        val loaded=withTimeout(47000) { RssImages.loader(ctx).execute(ImageRequest.Builder(ctx).data(image).size(900,1400).build()) }
                        if (loaded is SuccessResult) loaded.dataSource.name else (loaded as ErrorResult).throwable.let { it.javaClass.simpleName+":"+it.message?.substringBefore("http")?.take(30)?.replace(" ","_") }
                    } catch(e:Exception) { e.javaClass.simpleName }
                    if (offline) {
                        rss.change(sample,false,false)
                        check(!rss.mark(sample).starred)
                        rss.change(sample,false,true)
                    }
                    report("$name "+(if(page.stale) "stale" else "ok")+" "+entries.size+" $readable $dated $withPic $result $maxLength "+(image?.toHttpUrl()?.host ?: "-")+" $openedSize "+(image?.toHttpUrl()?.encodedPath?.substringAfterLast('.',"-")?.take(5) ?: "-"))
                } catch(e:Exception) {
                    report("$name error "+e.javaClass.simpleName+" "+e.message?.take(65)?.substringBefore("http")?.replace("\n"," "))
                }
            } } }.awaitAll()
        }
        db.close()
    }
}
