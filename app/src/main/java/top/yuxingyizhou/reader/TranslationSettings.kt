package top.yuxingyizhou.reader

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class TranslationSettings(val services: List<TranslationConfig> = emptyList(), val selected: String = "") {
    val current get() = services.find { it.id==selected }
    fun save(config: TranslationConfig) = copy(services=services.filterNot { it.id==config.id }+config, selected=config.id)
    fun remove(id: String) = copy(services=services.filterNot { it.id==id }, selected=if(id==selected) "" else selected)
}

internal class TranslationVault(context: Context, private val alias: String = "reader.rss.translation.v1") {
    private val file=AtomicFile(File(context.noBackupFilesDir,alias))
    private fun key(): SecretKey {
        val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias,null) as? SecretKey ?: KeyGenerator.getInstance("AES","AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    fun read(): TranslationSettings = synchronized(lock) {
        if(!file.baseFile.exists()) return@synchronized TranslationSettings()
        val bytes=file.readFully()
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes,0,12))
        val data=JSONObject(String(cipher.doFinal(bytes,12,bytes.size-12),Charsets.UTF_8))
        TranslationSettings(data.getJSONArray("services").objects().map {
            TranslationConfig(Translator.valueOf(it.getString("type")),it.getString("id"),it.getString("name"),
                it.getString("key"),it.getString("base"),it.getString("target"),it.getString("region"),
                it.getString("model"),it.getString("path"))
        },data.getString("selected"))
    }
    fun write(settings: TranslationSettings) = synchronized(lock) {
        if(settings.services.isEmpty()) { file.delete(); return@synchronized }
        val data=JSONObject().put("selected",settings.selected).put("services",JSONArray(settings.services.map {
            JSONObject().put("type",it.type.name).put("id",it.id).put("name",it.name).put("key",it.key)
                .put("base",it.base).put("target",it.target).put("region",it.region).put("model",it.model).put("path",it.path)
        }))
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key())
        val bytes=cipher.iv+cipher.doFinal(data.toString().toByteArray())
        val stream=file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) }
        catch(e: Exception) { file.failWrite(stream); throw e }
    }
    private companion object { val lock=Any() }
}

@Composable
internal fun TranslationDialog(close: () -> Unit) {
    val context=LocalContext.current
    val vault=remember { TranslationVault(context) }
    val scope=rememberCoroutineScope()
    var settings by remember { mutableStateOf(TranslationSettings()) }
    var draft by remember { mutableStateOf<TranslationConfig?>(null) }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    LaunchedEffect(vault) {
        try { settings=withContext(Dispatchers.IO) { vault.read() }; busy=false }
        catch (_: Exception) { message="无法读取本机翻译配置" }
    }
    fun store(next: TranslationSettings) {
        busy=true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { vault.write(next) }
                settings=next
                draft=null
                message=""
            } catch (_: Exception) { message="保存失败，请检查本机密钥存储" }
            finally { busy=false }
        }
    }
    val item=draft
    fun back() { if(item==null) close() else { draft=null; message="" } }
    AlertDialog(onDismissRequest={ if(!busy) back() }, title={ Text(item?.type?.label ?: "RSS 翻译服务") },
        text={
            Column(Modifier.verticalScroll(key(item?.id) { rememberScrollState() }),
                verticalArrangement=Arrangement.spacedBy(6.dp)) {
                if(item==null) {
                    Text("点击翻译时，文章文字会发送至所选服务。密钥仅保存在此设备。")
                    for(service in settings.services) {
                        Text(service.name,style=MaterialTheme.typography.titleMedium)
                        Row {
                            TextButton({store(settings.copy(selected=service.id))}, enabled=!busy && service!=settings.current) {
                                Text(if(service==settings.current) "默认服务" else "设为默认")
                            }
                            TextButton({draft=service;message=""},enabled=!busy) { Text("编辑") }
                            TextButton({store(settings.remove(service.id))},enabled=!busy) { Text("删除") }
                        }
                    }
                    for(type in Translator.entries) {
                        if(type!=Translator.CUSTOM && settings.services.any { it.type==type }) continue
                        TextButton({draft=TranslationConfig(type);message=""},enabled=!busy) { Text("＋ "+type.label) }
                    }
                } else {
                    fun change(next: TranslationConfig) { draft=next; message="" }
                    if(item.type==Translator.CUSTOM) Field("服务名称",item.name,busy) { change(item.copy(name=it)) }
                    if(item.type!=Translator.GOOGLE)
                        Field(if(item.type==Translator.AZURE) "Endpoint" else "Base URL",item.base,busy) {
                            change(item.copy(base=it))
                        }
                    if(item.type==Translator.CUSTOM) Field("API Path",item.path,busy) { change(item.copy(path=it)) }
                    if(item.type==Translator.AZURE) Field("Region（可选）",item.region,busy) { change(item.copy(region=it)) }
                    if(item.type.target.isNotEmpty()) Field("目标语言",item.target,busy) { change(item.copy(target=it)) }
                    else Field("Model",item.model,busy) { change(item.copy(model=it)) }
                    Field(if(item.type==Translator.AZURE) "Subscription Key" else "API Key",item.key,busy,true) {
                        change(item.copy(key=it))
                    }
                    TextButton({
                        busy=true
                        message=""
                        scope.launch {
                            try {
                                TranslationManager(item).batch(mapOf(0 to "Hello"))
                                message="连接成功"
                            } catch(e: TranslationFailure) { message=e.hint }
                            catch(e: CancellationException) { throw e }
                            catch(_: Exception) { message="请检查密钥、HTTPS 地址和服务参数" }
                            finally { busy=false }
                        }
                    },enabled=!busy) { Text("测试连接") }
                }
                if(message.isNotEmpty()) Text(message)
            }
        },
        confirmButton={ if(item!=null) TextButton({
            if(runCatching { item.endpoint() }.isSuccess) store(settings.save(item))
            else message="请检查密钥、HTTPS 地址和服务参数"
        },enabled=!busy) { Text("保存并设为默认") } },
        dismissButton={ TextButton({back()},enabled=!busy || item==null) { Text(if(item==null) "关闭" else "取消") } })
}

@Composable
private fun Field(label: String, value: String, busy: Boolean, secret: Boolean=false, change: (String)->Unit) {
    OutlinedTextField(value,change,Modifier.fillMaxWidth(),enabled=!busy,label={ Text(label) },singleLine=true,
        visualTransformation=if(secret) PasswordVisualTransformation() else VisualTransformation.None)
}
