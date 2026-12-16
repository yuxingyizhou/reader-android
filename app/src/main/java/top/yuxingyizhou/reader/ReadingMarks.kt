package top.yuxingyizhou.reader

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

@Composable
internal fun ReadingMarks(db:LocalLibrary,book:LocalBook,href:String,index:Int,fraction:Double,
    title:String,excerpt:String,close:()->Unit,go:(String,Double)->Boolean){
    val scope=rememberCoroutineScope()
    val bookId=book.bookId ?: book.id
    var note by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var records by remember { mutableStateOf(emptyList<JSONObject>()) }
    var editing by remember { mutableStateOf<JSONObject?>(null) }
    val epoch by db.changes.collectAsState()
    LaunchedEffect(epoch,bookId){
        records=withContext(Dispatchers.IO){
            (db.list("bookmark:")+db.list("annotation:")).filter {
                it.optString("bookId")==bookId && it.optString("hash")==book.hash
            }
        }
    }
    fun save(){
        if(index<0)return
        val id=editing?.getString("id") ?: UUID.randomUUID().toString()
        val kind=if(note.isBlank())"bookmark" else "annotation"
        val key=kind+":"+digest(bookId+":"+book.hash+":"+id)
        val point="epubcfi(/6/"+(index*2+2)+"[reader-offset-"+(fraction*1000000).toInt()+"]!/4/2:0)"
        val value=editing?.let { JSONObject(it.toString()) } ?: JSONObject().put("bookId",bookId)
            .put("hash",book.hash).put("id",id).put("sectionHref",href).put("cfi",point)
        if(kind=="bookmark")value.put("sectionLabel",title.take(512)).put("excerpt",excerpt.take(1000))
        else {
            if(editing==null)value.put("sectionIndex",index).put("quote",excerpt.ifBlank { title.ifBlank { href } }.take(4000))
                .put("prefix","").put("suffix","").put("mark","none").put("color","yellow")
            value.put("note",note.trim())
        }
        scope.launch {
            withContext(Dispatchers.IO){db.save(key,value)}
            close()
        }
    }
    AlertDialog(onDismissRequest=close,title={Text("书签和笔记")},text={
        Column {
            OutlinedTextField(note,{note=it.take(10000)},label={Text(if(editing==null)"写笔记，留空保存书签" else "编辑笔记")},maxLines=4)
            if(message.isNotEmpty())Text(message)
            LazyColumn {
                items(records){ row->
                    val label=row.optString("note").ifBlank { row.optString("excerpt") }
                        .ifBlank { row.optString("quote") }.ifBlank { row.optString("sectionLabel") }.ifBlank { row.getString("sectionHref") }
                    TextButton({
                        val offset=Regex("reader-offset-([0-9]+)").find(row.getString("cfi"))?.groupValues?.get(1)?.toDouble() ?: 0.0
                        if(go(row.getString("sectionHref"),offset/1000000))close() else message="无法定位到对应章节"
                    },Modifier.fillMaxWidth()){ Text(label,maxLines=3) }
                    if(row.has("note"))TextButton({editing=row;note=row.optString("note")}){Text("编辑笔记")}
                }
            }
        }
    },confirmButton={TextButton({save()},enabled=index>=0&&(editing==null||note.isNotBlank())){
        Text(if(note.isBlank()&&editing==null)"添加书签" else "保存笔记")
    }},dismissButton={TextButton(close){Text("关闭")}})
}
