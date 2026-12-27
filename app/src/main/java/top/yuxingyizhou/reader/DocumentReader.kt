package top.yuxingyizhou.reader

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import org.json.JSONObject
import java.io.File

private data class Document(val file:File,val mobi:MobiBook?,val count:Int,val start:Int,val offset:Int)

@Composable
internal fun DocumentReader(model:ReaderViewModel,user:SignedIn,selection:ReadingSelection,close:()->Unit) {
    val book=selection.book
    val ext=book.filename.bookExt
    var document by remember { mutableStateOf<Document?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableStateOf(0) }
    val db=model.store.shelf
    val key=book.bookId?.let { "epub:"+digest(it+":"+book.hash) }
    BackHandler(onBack=close)
    LaunchedEffect(book,retry) {
        error=null
        suspend fun display(file:File){
            val doc=withContext(Dispatchers.IO){
                val mobi=if(ext=="mobi") readMobi(file) else null
                val count=mobi?.parts?.size ?: file.pdf().use { it.pageCount }
                require(count>0)
                val local=db.position(book.owner,book.id,book.hash)
                val shared=key?.let { user.api.local?.get(it) }
                val here=local?.locator?.let { runCatching { JSONObject(it) }.getOrNull() }
                val newer=shared!=null && shared.optLong("updatedAt")>(local?.updatedAt?:0L)
                val target=if(newer)shared else here
                val index=target?.optString("sectionHref")?.substringAfterLast('/')?.toIntOrNull()
                    ?: ((selection.resume?.progress ?: 0.0)*count).toInt()
                selection.remote?.let { db.saveOnline(OnlineBook(book.owner,it.id,it.hash,checkNotNull(book.entryId),it.filename,it.bytes)) }
                Document(file,mobi,count,index.coerceIn(0,count-1),target?.optInt("offset",0)?.coerceAtLeast(0) ?: 0)
            }
            document=doc
            awaitCancellation()
        }
        try {
            check(model.usable(book))
            if(selection.remote==null) display(model.store.path(book))
            else model.readOnline(user.api,selection,{}){display(it)}
        } catch(e:CancellationException){throw e}
        catch(e:Exception){
            if(e is ApiFailure)model.rejectSession(user.api,e)
            error=e.message?.takeIf { it.any { c->c in '一'..'龯' } } ?: "无法打开图书，请检查文件或网络"
        }
    }
    Column(Modifier.fillMaxSize()){
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            TextButton(close){Text("返回")}
            Text(book.title,Modifier.weight(1f),maxLines=1)
            Text(ext.uppercase(),Modifier.padding(12.dp))
        }
        val doc=document
        if(doc==null) {
            if(error==null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else TextButton({retry++}){Text("$error · 重试")}
            return@Column
        }
        val list=rememberLazyListState(doc.start,doc.offset)
        val pages=remember(doc) { doc.mobi?.parts?.all { it.image>=0 } ?: true }
        val sizes=remember(doc){ mutableStateMapOf<Int,Float>() }
        val scope=rememberCoroutineScope()
        var zoom by remember { mutableFloatStateOf(1f) }
        var jump by remember { mutableStateOf(false) }
        LaunchedEffect(doc,list){
            snapshotFlow {
                if(list.layoutInfo.visibleItemsInfo.isEmpty() || list.isScrollInProgress)null
                else list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
            }.filterNotNull().collect { (index,offset) ->
                if(!model.usable(book))return@collect
                val now=System.currentTimeMillis()
                val height=list.layoutInfo.visibleItemsInfo.firstOrNull { it.index==index }?.size ?: 1
                val fraction=(index+(offset.toDouble()/height.coerceAtLeast(1)).coerceIn(0.0,.999))/doc.count
                val value=JSONObject().put("sectionHref","$ext/$index").put("index",index)
                    .put("offset",offset).put("sectionLabel",book.title).put("updatedAt",now)
                    .put("bookId",book.bookId).put("hash",book.hash).put("progress",fraction)
                withContext(Dispatchers.IO+NonCancellable){
                    db.savePosition(ReadingPosition(book.owner,book.id,book.hash,value.toString(),fraction,now))
                    if(key!=null)user.api.local?.save(key,value)
                }
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()){
            val width=maxWidth
            val pixels=with(LocalDensity.current){(width*zoom).roundToPx()}
            val placeholder=maxHeight + with(LocalDensity.current) { doc.offset.coerceAtMost(20000).toDp() }
            LazyColumn(state=list,modifier=Modifier.fillMaxSize()){
                items(doc.count){i->
                    val part=doc.mobi?.parts?.get(i)
                    if(part!=null && part.image<0){
                        Text(part.text,Modifier.padding(horizontal=22.dp,vertical=6.dp),
                            fontSize=(20*zoom).sp,lineHeight=(33*zoom).sp)
                    } else key(doc,i,pixels){
                        var attempt by remember { mutableIntStateOf(0) }
                        var failed by remember { mutableStateOf(false) }
                        val bitmap by produceState<Bitmap?>(null,attempt){
                            failed=false
                            try {
                                value=withContext(Dispatchers.IO){
                                    if(part==null) doc.file.pdf().use { it.renderPage(i,pixels) }
                                    else checkNotNull(doc.mobi?.bitmap(doc.file,part.image,pixels))
                                }
                                value?.let { sizes[i]=it.height.toFloat()/it.width }
                            }catch(e:CancellationException){throw e}
                            catch(_:Exception){failed=true}
                        }
                        if(failed) TextButton({attempt++}){Text("第 ${i+1} 项加载失败，重试")}
                        else if(bitmap==null) Box(Modifier.fillMaxWidth().height(sizes[i]?.let { width*zoom*it } ?: if(i==doc.start) placeholder else maxOf(width, 300.dp)))
                        else Box(Modifier.horizontalScroll(rememberScrollState())){
                            Image(checkNotNull(bitmap).asImageBitmap(),"第 ${i+1} 页",Modifier.width(width*zoom),
                                contentScale=ContentScale.FillWidth)
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly,verticalAlignment=Alignment.CenterVertically){
            TextButton({zoom=(zoom-.25f).coerceAtLeast(1f)}){Text("−")}
            Text("${(zoom*100).toInt()}%")
            TextButton({zoom=(zoom+.25f).coerceAtMost(2.5f)}){Text("+")}
            TextButton({jump=true}){Text("${list.firstVisibleItemIndex+1} / ${doc.count} "+if(pages)"页" else "段")}
        }
        if(jump){
            var number by remember { mutableStateOf("") }
            val dest=number.toIntOrNull() ?: 0
            AlertDialog(onDismissRequest={jump=false},title={Text(if(pages)"跳转页码" else "跳转段落")},
                text={OutlinedTextField(number,{number=it.filter(Char::isDigit).take(6)},singleLine=true)},
                confirmButton={TextButton({jump=false;scope.launch{list.scrollToItem(dest-1)}},enabled=dest in 1..doc.count){Text("跳转")}})
        }
    }
}
