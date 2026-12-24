package top.yuxingyizhou.reader

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal const val DEVICE = "device-local"
internal fun digest(input: String) = MessageDigest.getInstance("SHA-256").digest(input.encodeToByteArray())
    .take(16).joinToString("") { "%02x".format(it) }

internal class LocalLibrary(val context: Context, val owner: String, private val reader: ReaderApi? = null) :
    SQLiteOpenHelper(context, "library-" + digest(owner) + ".db", null, 1) {
    val prefs = context.getSharedPreferences("local-" + digest(owner), 0)
    val rss by lazy { LocalRss(this) }
    val status = MutableStateFlow("")
    val conflicts = MutableStateFlow(0)
    val changes = MutableStateFlow(0)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    init {
        if (reader != null) scope.launch {
            while (isActive) {
                if (System.currentTimeMillis() - prefs.getLong("rssMaintenance",0) >= 86400000L) {
                    runCatching { maintainCache() }.onSuccess {
                        prefs.edit().putLong("rssMaintenance",System.currentTimeMillis()).apply()
                    }
                }
                delay(86400000L)
            }
        }
    }
    private var syncJob: Job? = null
    private val syncing = kotlinx.coroutines.sync.Mutex()
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE records(k TEXT PRIMARY KEY, v TEXT NOT NULL, rev INTEGER DEFAULT 0, dirty INTEGER DEFAULT 0, remote TEXT)")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = Unit
    fun raw(key: String): JSONObject? = readableDatabase.rawQuery("SELECT v FROM records WHERE k=?", arrayOf(key))
        .use {
            if (!it.moveToFirst()) return@use null
            val row = JSONObject(it.getString(0))
            if (key.startsWith("entry:") || key.startsWith("star:")) unpackArticle(row) else row
        }
    fun get(key:String):JSONObject? = raw(key)?.takeUnless { it.optBoolean("deleted") }
    fun list(prefix: String): List<JSONObject> = readableDatabase.rawQuery(
        "SELECT v FROM records WHERE k LIKE ? ORDER BY rowid DESC", arrayOf("$prefix%")).use {
        buildList { while (it.moveToNext()) add(JSONObject(it.getString(0))) }.filterNot { it.optBoolean("deleted") }
    }
    fun put(key: String, value: JSONObject) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO records(k,v) VALUES(?,?)", arrayOf(key, packArticle(key,value)))
    }
    fun remove(key: String) { writableDatabase.delete("records", "k=?", arrayOf(key)) }
    fun atomic(block: () -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try { block(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }
    fun save(key: String, value: JSONObject) {
        if(owner==DEVICE){put(key,value);return}
        atomic {
            if(raw(key)?.optBoolean("deleted")==true){
                put("_held:"+key,value)
                return@atomic
            }
            if ((key.startsWith("source:") || key.startsWith("catalog:")) && raw(key)==null)
                put("_new:"+key, JSONObject())
            writableDatabase.execSQL("INSERT OR IGNORE INTO records(k,v) VALUES(?,?)", arrayOf(key, "{}"))
            writableDatabase.execSQL("UPDATE records SET dirty=1,v=? WHERE k=?", arrayOf(packArticle(key,value), key))
        }
        schedule()
    }

    private val refreshSlots=java.util.concurrent.Semaphore(3)
    fun refreshSource(url:String) {
        scope.launch {
            if(get("source:"+digest(url))==null)return@launch
            refreshSlots.acquire()
            try { ensureActive();runCatching { rss.feed(url,true,null) } } finally { refreshSlots.release() }
            changes.value++
        }
    }
    fun shutdown() { scope.cancel(); context.getSystemService(android.app.job.JobScheduler::class.java).cancel(801) }
    @Synchronized fun schedule(now: Boolean = false) {
        if (reader == null || !prefs.getBoolean("sync", true)) return
        if (syncJob?.isActive == true && !now) return
        syncJob = scope.launch {
            if (!now) delay(3500)
            synchronized(this@LocalLibrary) { if (syncJob==coroutineContext[Job]) syncJob=null }
            syncing.lock()
            try {
                if (!prefs.getBoolean("sync", true)) return@launch
                status.value = "正在同步书库"
                val blocked = syncLibrary(reader)
                status.value = if(blocked==0) "已同步书库" else "有 $blocked 项尚未同步，已保存在本机"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { status.value = "同步未完成，已保存在本机。请检查网络及服务器版本"; scope.launch { delay(60000); schedule() } }
            finally { syncing.unlock() }
        }
    }

    internal fun exchange(api: ReaderApi) {
        val keys = readableDatabase.rawQuery("SELECT k FROM records WHERE dirty=1 AND remote IS NULL AND (k LIKE 'pdf:%' OR k LIKE 'audio:%' OR k LIKE 'rss:%')", null)
            .use { buildList { while (it.moveToNext()) add(it.getString(0)) } }
        var cursor = prefs.getLong("cursor", 0)
        var page = 0
        var incoming = false
        do {
            val batch = keys.drop(page * 64).take(64)
            val sent = mutableMapOf<String,String>()
            val updates = JSONArray()
            for (key in batch) readableDatabase.rawQuery("SELECT v,rev FROM records WHERE k=?", arrayOf(key)).use {
                if (it.moveToFirst()) {
                    sent[key] = it.getString(0)
                    updates.put(JSONObject().put("key", key).put("rev", it.getLong(1)).put("value", JSONObject(it.getString(0))))
                }
            }
            val reply = api.json("/api/local/progress", JSONObject().put("cursor", cursor).put("updates", updates)) as JSONObject
            val db = writableDatabase
            atomic {
                for (item in reply.getJSONArray("results").objects() + reply.getJSONArray("changes").objects()) {
                    val key = item.getString("key")
                    val rev = item.getLong("rev")
                    val v = item.getJSONObject("value").toString()
                    db.execSQL("INSERT OR IGNORE INTO records(k,v) VALUES(?,?)", arrayOf(key, v))
                    if (item.optBoolean("accepted")) {
                        db.execSQL("UPDATE records SET rev=?,dirty=CASE WHEN v=? THEN 0 ELSE 1 END WHERE k=? AND rev<?",
                            arrayOf<Any>(rev, sent.getValue(key), key, rev))
                    } else {
                        if (key !in sent) incoming = true
                        db.execSQL("""UPDATE records SET rev=?,remote=CASE WHEN dirty=1 AND v<>? THEN ? END,
                            v=CASE WHEN dirty=0 THEN ? ELSE v END,dirty=CASE WHEN v=? THEN 0 ELSE dirty END
                            WHERE k=? AND rev<?""", arrayOf(rev,v,v,v,v,key,rev))
                    }
                }
            }
            cursor = reply.getLong("cursor")
            prefs.edit().putLong("cursor", cursor).apply()
            page++
        } while (reply.getBoolean("more") || page * 64 < keys.size)
        conflicts.value = readableDatabase.rawQuery("SELECT COUNT(*) FROM records WHERE remote IS NOT NULL",null)
            .use { it.moveToFirst(); it.getInt(0) }
        if (incoming) changes.value++
    }
    fun resolve(local: Boolean) {
        scope.launch {
            atomic {
                // An RSS deletion is a marker, never a decodable article.
                if (!local) writableDatabase.execSQL("""DELETE FROM records WHERE k LIKE 'entry:%'
                    AND remote IS NOT NULL AND EXISTS (SELECT 1 FROM records t WHERE t.k='_removed:'||records.k)""")
                writableDatabase.execSQL("UPDATE records SET remote=NULL," +
                    (if (local) "dirty=1" else "v=remote,dirty=0") + " WHERE remote IS NOT NULL")
            }
            conflicts.value = 0
            changes.value++
            schedule(true)
        }
    }
}
