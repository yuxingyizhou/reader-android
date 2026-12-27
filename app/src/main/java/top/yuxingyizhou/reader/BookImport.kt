package top.yuxingyizhou.reader

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File

internal data class BookInfo(val title:String="",val author:String="",val intro:String="",val isbn:String="",val cover:Bitmap?=null)
internal data class BookDraft(val owner:String,val file:File,val name:String,val hash:String,
    val title:String,val author:String,val intro:String,val isbn:String,val category:String="",
    val changed:Boolean=false,val problem:String="",val fallback:Boolean=false) {
    val cover get()=File(file.path+".jpg")
    fun discard(){file.delete();cover.delete()}
}
internal fun validIsbn(raw:String):Boolean {
    val s=raw.replace("-","").replace(" ","").uppercase()
    if(s.length==10 && s.take(9).all(Char::isDigit) && (s.last().isDigit() || s.last()=='X'))
        return s.mapIndexed{i,c->(10-i)*(if(c=='X')10 else c.digitToInt())}.sum()%11==0
    return s.length==13 && (s.startsWith("978") || s.startsWith("979")) && s.all(Char::isDigit) &&
        s.mapIndexed{i,c->c.digitToInt()*(if(i%2==0)1 else 3)}.sum()%10==0
}

@Composable
internal fun ImportPreview(model:ReaderViewModel,user:SignedIn,books:List<BookDraft>,busy:Boolean){
    var editing by remember { mutableStateOf<BookDraft?>(null) }
    var lookup by remember { mutableStateOf(false) }
    BackHandler { if(!busy) { if(editing!=null)editing=null else model.cancelBooks() } }
    val original=editing
    if(original!=null) {
        var draft by remember(original){mutableStateOf(original)}
        var message by remember { mutableStateOf("") }
        var checking by remember {mutableStateOf(false)}
        val scope=rememberCoroutineScope()
        fun check(){
            val code=draft.isbn.replace("-","").replace(" ","").uppercase()
            if(!validIsbn(code)){message="请填写有效的 ISBN";return}
            if(user.account.id==DEVICE){message="离线书库可手动填写，联网查书需要登录 Reader";return}
            checking=true
            scope.launch {
                try {
                    val data=withContext(Dispatchers.IO){ user.api.json("/api/bookshelf/isbn",JSONObject().put("isbn",code)) as JSONObject }
                    if(!data.optBoolean("found"))message="没有匹配结果，可手动填写"
                    else {
                        val name=data.stringOrNull("title").orEmpty()
                        val by=data.stringOrNull("author").orEmpty()
                        draft=draft.copy(title=if((draft.title.isBlank() || draft.fallback) && name.isNotBlank())name.take(120) else draft.title,
                            author=draft.author.ifBlank {by.take(100)},fallback=false)
                        message="来源 · "+data.stringOrNull("provider").orEmpty()+"\n$name　$by\n仅补全缺失资料，请核对版本后采用。"
                    }
                } catch(e:CancellationException){throw e}
                catch(_:Exception){message="书目服务暂时不可用，可手动填写或稍后再试"}
                finally{checking=false}
            }
        }
        LaunchedEffect(original){if(lookup && validIsbn(original.isbn))check()}
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement=Arrangement.spacedBy(12.dp)){
            Row(verticalAlignment=Alignment.CenterVertically){TextButton({editing=null}){Text("返回")};Text(if(lookup)"补全资料" else "编辑资料",fontSize=21.sp)}
            Text(original.name)
            OutlinedTextField(draft.isbn,{draft=draft.copy(isbn=it.take(24));message=""},Modifier.fillMaxWidth(),enabled=!checking,label={Text("ISBN")},singleLine=true)
            TextButton({check()},enabled=!checking){Text(if(checking)"正在查询…" else "按 ISBN 补全")}
            if(message.isNotEmpty())Text(message,color=MaterialTheme.colorScheme.primary)
            OutlinedTextField(draft.title,{draft=draft.copy(title=it.take(120),fallback=false)},Modifier.fillMaxWidth(),label={Text("书名")})
            OutlinedTextField(draft.author,{draft=draft.copy(author=it.take(100))},Modifier.fillMaxWidth(),label={Text("作者")})
            OutlinedTextField(draft.category,{draft=draft.copy(category=it.take(60))},Modifier.fillMaxWidth(),label={Text("分类")})
            OutlinedTextField(draft.intro,{draft=draft.copy(intro=it.take(4000))},Modifier.fillMaxWidth(),label={Text("简介")},maxLines=4)
            Button({model.replaceDraft(draft.copy(title=draft.title.trim(),author=draft.author.trim(),changed=true));editing=null},
                Modifier.fillMaxWidth(),enabled=draft.title.isNotBlank() && !checking){Text("采用并返回")}
        }
        return
    }
    Column(Modifier.fillMaxSize().padding(horizontal=20.dp)){
        Row(verticalAlignment=Alignment.CenterVertically){
            TextButton({model.cancelBooks()},enabled=!busy){Text("返回")}
            Text("导入预览",fontSize=22.sp,fontWeight=FontWeight.Bold)
        }
        Text("已选择 ${books.size} 个文件",color=MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.weight(1f)){
            items(books,key={it.file.path}) { b->
                Row(Modifier.fillMaxWidth().padding(vertical=16.dp),verticalAlignment=Alignment.CenterVertically){
                    Box(Modifier.width(84.dp)){GridCoverImage(b.cover.takeIf { it.isFile },b.title,if(b.hash.isBlank()) "" else b.name,112.dp)}
                    Column(Modifier.padding(start=14.dp)){
                        Text(b.title,fontWeight=FontWeight.SemiBold,fontSize=17.sp,maxLines=2)
                        if (b.hash.isNotBlank()) Text(b.author.ifBlank{"作者待补全"}+" · "+b.name.bookExt.uppercase(),fontSize=13.sp)
                        if(b.problem.isNotBlank())Text(b.problem,color=MaterialTheme.colorScheme.error)
                        if(b.hash.isNotBlank()) Row{
                            TextButton({lookup=true;editing=b},enabled=!busy){Text("补全资料")}
                            TextButton({lookup=false;editing=b},enabled=!busy){Text("编辑")}
                        }
                    }
                }
                HorizontalDivider()
            }
        }
        val count=books.count{it.hash.isNotBlank()}
        Text("资料不全也可先添加，稍后再编辑。",fontSize=13.sp)
        Button(model::confirmBooks,Modifier.fillMaxWidth().padding(vertical=14.dp).height(50.dp),enabled=!busy && count>0){
            Text(if(busy)"正在添加…" else "确认添加 $count 本")
        }
    }
}
