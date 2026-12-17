package top.yuxingyizhou.reader

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
internal fun OpenListSetup(local: LocalSeries, controller: SeriesController) {
    var open by remember { mutableStateOf(false) }
    TextButton({open=true}) { Text("OpenList") }
    if (!open) return
    var reconnect by remember { mutableStateOf<String?>(null) }
    val scroll=rememberScrollState()
    var host by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("/") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var folders by remember { mutableStateOf(emptyList<String>()) }
    var browsed by remember { mutableStateOf<Triple<String,String,String>?>(null) }
    var message by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var roots by remember { mutableStateOf(emptyList<org.json.JSONObject>()) }
    LaunchedEffect(local) { roots = withContext(Dispatchers.IO) { local.catalogs() } }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest={ if (!running) open=false },title={Text("本机专栏")},text={
        Column(Modifier.verticalScroll(scroll), verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("填写 HTTPS 站点和一个专栏目录。账号需有 WebDAV 读取权限，同站共用一个账号。重连地址和登录信息仅保存在本机。")
            if (message.isNotEmpty()) Text(message,color=MaterialTheme.colorScheme.error)
            OutlinedTextField(host,{host=it},label={Text("OpenList 地址")},singleLine=true,enabled=!running)
            OutlinedTextField(user,{user=it},label={Text("账号")},singleLine=true,enabled=!running)
            OutlinedTextField(password,{password=it},label={Text("密码")},singleLine=true,enabled=!running,visualTransformation=PasswordVisualTransformation())
            OutlinedTextField(path,{path=it},label={Text("账号下的专栏路径")},singleLine=true,enabled=!running)
            Row {
                TextButton({
                    running=true
                    message=""
                    scope.launch {
                        try {
                            val base=local.root(host,path)
                            val name=user
                            val secret=password
                            val children=withContext(Dispatchers.IO) { local.folders(base,name,secret) }
                            host=base.newBuilder().encodedPath("/").build().toString().trimEnd('/')
                            path=local.folder(base)
                            browsed=Triple(host,path,user)
                            folders=children
                            if (folders.isEmpty()) message="没有子目录，可直接扫描当前路径"
                        } catch (e: Exception) {
                            message=e.message?.takeIf { s -> s.any { it in '一'..'龯' } } ?: "无法读取目录，请检查地址和账号"
                        } finally { running=false }
                    }
                },enabled=!running && host.isNotBlank() && user.isNotBlank() && password.isNotBlank()) { Text("浏览子目录") }
                if (path.trim('/').isNotEmpty()) TextButton({
                    path="/"+path.trim('/').substringBeforeLast('/',"")
                    message=""
                },enabled=!running) { Text("上一级") }
            }
            if(browsed==Triple(host,path,user)) folders.forEach { folder ->
                TextButton({
                    path=path.trimEnd('/')+"/"+folder
                    message=""
                },enabled=!running) { Text(folder) }
            }
            for (item in roots) {
                val url=local.endpoint(item)
                Text(item.getString("title"))
                Text(url.newBuilder().encodedPath("/").build().toString().trimEnd('/')+local.folder(url),style=MaterialTheme.typography.bodySmall)
                Row {
                    TextButton({
                        reconnect=item.getString("id")
                        host=url.newBuilder().encodedPath("/").build().toString().trimEnd('/')
                        path=local.folder(url)
                        scope.launch { scroll.scrollTo(0) }
                        password=""
                    },enabled=!running) { Text("重新连接") }
                }
            }
        }
    },confirmButton={
        Button({
            running=true
            message=""
            scope.launch {
                try {
                    val base=local.root(host,path)
                    val name=user
                    val secret=password
                    withContext(Dispatchers.IO) { local.scan(base,name,secret,reconnect) }
                    open=false
                    controller.home()
                } catch (e: Exception) {
                    message=e.message?.takeIf { s -> s.any { it in '一'..'龯' } } ?: "连接失败，请检查 HTTPS 地址、账号与路径"
                } finally { running=false }
            }
        },enabled=!running && host.isNotBlank() && user.isNotBlank() && password.isNotBlank()) {
            Text(if (running) "扫描中…" else "连接并扫描")
        }
    },dismissButton={ TextButton({open=false},enabled=!running) { Text("关闭") } })
}

@Composable
internal fun LocalFeeds(local: LocalRss,controller: RssController,state: RssState) {
    var open by remember { mutableStateOf(false) }
    var source by remember { mutableStateOf<RssSource?>(null) }
    var name by remember { mutableStateOf("") }
    var group by remember { mutableStateOf("") }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/xml")) { uri ->
        if (uri!=null) scope.launch {
            val ok=withContext(Dispatchers.IO) { runCatching {
                checkNotNull(context.contentResolver.openOutputStream(uri,"wt")).bufferedWriter().use { it.write(local.export()) }
            }.isSuccess }
            android.widget.Toast.makeText(context,if (ok) "已导出订阅" else "导出失败",android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    TextButton({open=true}) { Text("管理") }
    if (!open) return
    val selected=source
    fun saveGroup() {
        val item=selected ?: return
        scope.launch {
            withContext(Dispatchers.IO) {
                local.store(item.copy(title=name.trim().ifEmpty{item.title},group=group.trim().ifEmpty { null }))
            }
            source=null
            controller.reload()
        }
    }
    AlertDialog(onDismissRequest={open=false;source=null},title={Text(selected?.title ?: "本机订阅")},text={
        if (selected!=null) Column {
            Text(selected.url.orEmpty())
            OutlinedTextField(name,{name=it.take(200)},label={Text("订阅名称")},singleLine=true)
            OutlinedTextField(group,{group=it},label={Text("分组 · 留空取消")},singleLine=true)
        } else Column(Modifier.verticalScroll(rememberScrollState())) {
            TextButton({export.launch("Reader.opml")}) { Text("导出 OPML") }
            state.sources.forEach { item ->
                TextButton({source=item;name=item.title;group=item.group.orEmpty()}) { Text((item.group?.plus(" · ") ?: "")+item.title) }
            }
        }
    },confirmButton={
        if (selected!=null) TextButton({saveGroup()}) { Text("保存") }
    },dismissButton={TextButton({if (selected==null) open=false else source=null}) { Text("返回") }})
}

@Composable
internal fun LocalSettings(db: LocalLibrary) {
    var sync by remember { mutableStateOf(db.prefs.getBoolean("sync",true)) }
    var auto by remember { mutableStateOf(db.prefs.getBoolean("auto",false)) }
    val status by db.status.collectAsState()
    val count by db.conflicts.collectAsState()
    Column(Modifier.padding(horizontal=12.dp)) {
        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            Text("Wi-Fi 后台更新订阅",Modifier.weight(1f))
            Switch(auto,{auto=it;db.prefs.edit().putBoolean("auto",it).apply();scheduleFeeds(db)})
        }
        RssStorageSettings(db,sync)
        if (db.owner!=DEVICE) {
            Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                Text("同步书库、专栏、订阅和阅读记录",Modifier.weight(1f))
                Switch(sync,{sync=it;db.prefs.edit().putBoolean("sync",it).apply();db.schedule(true)})
            }
            if (sync) {
                Text(status,style=MaterialTheme.typography.bodySmall)
                TextButton({db.schedule(true)}) { Text("立即同步") }
                if (count>0) {
                    Text("有 $count 项冲突，统一保留哪一端？")
                    Row {
                        TextButton({db.resolve(true)}) { Text("保留本机") }
                        TextButton({db.resolve(false)}) { Text("采用云端") }
                    }
                }
            }
        }
    }
}

@OptIn(coil.annotation.ExperimentalCoilApi::class)
@Composable
private fun RssStorageSettings(db: LocalLibrary, sync: Boolean) {
    var open by remember(db) { mutableStateOf(false) }
    TextButton({open=true}) { Text("存储与缓存") }
    if (!open) return
    val scope=rememberCoroutineScope()
    val changes by db.changes.collectAsState()
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val stats by produceState<Pair<CacheStats,Long>?>(null,db,revision,changes) {
        value=withContext(Dispatchers.IO) { db.cacheStats() to (RssImages.loader(db.context).diskCache?.size ?: 0L) }
    }
    fun size(bytes:Long)="%.2f MiB".format(bytes/1048576.0)
    fun clean(images:Boolean) {
        busy=true
        scope.launch {
            try {
                message=withContext(Dispatchers.IO) {
                    if(images) {
                        RssImages.loader(db.context).diskCache?.clear()
                        "已清理图片磁盘缓存"
                    } else "已清理 ${db.maintainCache(true)} 篇，云端保留"
                }
                revision++
            } catch(e:Exception) { message="清理未完成，请重试" }
            finally { busy=false }
        }
    }
    AlertDialog(onDismissRequest={open=false}, title={Text("存储与缓存")},
        confirmButton={TextButton({open=false}) { Text("完成") }},
        text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            stats?.let { (data,images) ->
                Text("文章 ${data.total} 篇 · 收藏 ${data.stars} 篇")
                Text("文章与收藏数据 ${size(data.bytes)}")
                if(db.owner!=DEVICE) {
                    Text("待同步或冲突 ${data.pending} 篇")
                    Text("普通文章本机保留 90 天。收藏和未同步文章保留。")
                    TextButton({clean(false)},enabled=!busy) { Text("清理已同步的非收藏文章") }
                    TextButton({
                        scope.launch {
                            withContext(Dispatchers.IO) { db.put("_restoreArticles",org.json.JSONObject().put("id",java.util.UUID.randomUUID().toString())) }
                            db.schedule(true)
                        }
                    }, enabled=sync && !busy) { Text("重新同步云端历史") }
                    val status by db.status.collectAsState()
                    Text(status)
                }
                Text("全应用图片缓存 ${size(images)} / 128 MiB")
                TextButton({clean(true)},enabled=!busy) { Text("清理图片缓存") }
            } ?: Text("正在统计…")
            Text(message)
        }})
}
