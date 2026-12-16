@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package top.yuxingyizhou.reader

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.withTransaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.services.cover
import org.readium.r2.shared.publication.services.isRestricted
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.shared.util.getOrElse
import org.readium.r2.shared.util.toUrl
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext

@Entity(primaryKeys = ["owner", "entryId"])
internal data class ShelfBook(
    val owner: String, val entryId: String, val bookId: String?, val title: String, val author: String,
    val coverUrl: String?, val privateCoverUrl: String?, val intro: String?, val addedAt: String
)

@Entity(primaryKeys = ["owner", "id"])
internal data class LocalBook(
    val owner: String, val id: String, val entryId: String?, val bookId: String?,
    val hash: String, val filename: String, val title: String, val author: String, val imported: Boolean,
    val intro: String? = null, @androidx.room.ColumnInfo(defaultValue = "0") val edited: Boolean = false
)

@Entity(primaryKeys = ["owner", "id", "hash"])
internal data class ReadingPosition(
    val owner: String, val id: String, val hash: String, val locator: String,
    val progression: Double?, val updatedAt: Long
)

@Entity(primaryKeys = ["owner", "id", "hash"])
internal data class OnlineBook(
    val owner: String, val id: String, val hash: String, val entryId: String, val filename: String, val bytes: Long
)

internal data class OnlineHistory(
    val id: String, val hash: String, val entryId: String, val filename: String, val bytes: Long,
    val progression: Double?, val updatedAt: Long
) {
    fun file() = RemoteFile(id, filename, bytes, hash)
}

internal data class ReadingSelection(val book: LocalBook, val remote: RemoteFile? = null,
                                     val resume: RemoteReadingProgress? = null) {
    constructor(shelf: ShelfBook, file: RemoteFile) : this(
        LocalBook(shelf.owner, file.id, shelf.entryId, shelf.bookId, file.hash, file.filename,
            shelf.title, shelf.author, false), file
    )
}

internal data class OfflineBook(
    val owner: String, val id: String, val entryId: String?, val bookId: String?,
    val hash: String, val filename: String, val title: String, val author: String, val imported: Boolean,
    val locator: String?, val progression: Double?, val updatedAt: Long?, val intro: String?, val edited: Boolean
) {
    fun fileRecord() = LocalBook(owner, id, entryId, bookId, hash, filename, title, author, imported, intro, edited)
}

@Dao
internal interface ShelfDao {
    @Query("SELECT * FROM ShelfBook WHERE owner = :owner ORDER BY addedAt DESC, entryId")
    fun shelf(owner: String): Flow<List<ShelfBook>>

    @Query("""
        SELECT LocalBook.*, ReadingPosition.locator, ReadingPosition.progression, ReadingPosition.updatedAt
        FROM LocalBook LEFT JOIN ReadingPosition USING (owner, id, hash)
        WHERE LocalBook.owner = :owner AND (LocalBook.entryId IS NULL OR EXISTS (SELECT 1 FROM ShelfBook b WHERE b.owner=:owner AND (b.entryId=LocalBook.entryId OR b.bookId=LocalBook.entryId))) ORDER BY ReadingPosition.updatedAt DESC, LocalBook.title
    """)
    fun files(owner: String): Flow<List<OfflineBook>>

    @Query("SELECT * FROM LocalBook WHERE owner = :owner AND id = :id")
    suspend fun file(owner: String, id: String): LocalBook?

    @Query("SELECT * FROM ReadingPosition WHERE owner = :owner AND id = :id AND hash = :hash")
    suspend fun position(owner: String, id: String, hash: String): ReadingPosition?

    @Query("""
        SELECT OnlineBook.id, OnlineBook.hash, OnlineBook.entryId, OnlineBook.filename, OnlineBook.bytes,
            ReadingPosition.progression, ReadingPosition.updatedAt
        FROM OnlineBook JOIN ReadingPosition USING (owner, id, hash)
        WHERE OnlineBook.owner = :owner
        ORDER BY ReadingPosition.updatedAt DESC
    """)
    fun onlineHistory(owner: String): Flow<List<OnlineHistory>>

    @Upsert
    suspend fun saveOnline(book: OnlineBook)

    @Query("DELETE FROM ShelfBook WHERE owner = :owner")
    suspend fun deleteShelf(owner: String)

    @Upsert
    suspend fun saveShelf(books: List<ShelfBook>)

    @Query("""UPDATE LocalBook SET title=:title, author=:author, intro=:intro, edited=1
              WHERE owner=:owner AND id=:id AND hash=:hash""")
    suspend fun editBook(owner: String, id: String, hash: String, title: String, author: String, intro: String): Int

    @Upsert
    suspend fun saveFile(file: LocalBook)

    @Upsert
    suspend fun savePosition(position: ReadingPosition)
}

@Database(entities = [ShelfBook::class, LocalBook::class, ReadingPosition::class, OnlineBook::class],
    version = 3, exportSchema = false)
internal abstract class ReaderDatabase : RoomDatabase() {
    abstract fun shelf(): ShelfDao
}

private val addLocalDetails = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE LocalBook ADD COLUMN intro TEXT")
        db.execSQL("ALTER TABLE LocalBook ADD COLUMN edited INTEGER NOT NULL DEFAULT 0")
    }
}

private val addOnlineHistory = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE OnlineBook (
                owner TEXT NOT NULL, id TEXT NOT NULL, hash TEXT NOT NULL, entryId TEXT NOT NULL,
                filename TEXT NOT NULL, bytes INTEGER NOT NULL, PRIMARY KEY(owner, id, hash)
            )
        """.trimIndent())
    }
}

internal class EpubFiles(context: Context) {
    private val resolver = context.contentResolver
    private val http = DefaultHttpClient()
    private val retriever = AssetRetriever(resolver, http)
    private val opener = PublicationOpener(DefaultPublicationParser(context, http, retriever, pdfFactory = null))

    suspend fun open(file: File): Publication {
        verifyArchive(file)
        val asset = retriever.retrieve(file.toUrl()).getOrElse { throw IOException("无法读取 EPUB 文件") }
        val publication = opener.open(asset, allowUserInteraction = false).getOrElse {
            asset.close()
            throw IOException("无法解析 EPUB 文件")
        }
        if (publication.isRestricted || publication.readingOrder.isEmpty()) {
            publication.close()
            throw IOException("这份书籍无法离线阅读")
        }
        return publication
    }

    fun read(uri: Uri) = resolver.openInputStream(uri) ?: throw IOException("无法打开所选文件")

    private fun verifyArchive(file: File) {
        ZipFile(file).use { zip ->
            val type = zip.getEntry("mimetype") ?: throw IOException("请选择有效的 EPUB 文件")
            if (type.size != 20L || zip.getInputStream(type).use { it.readBytes().decodeToString() } != "application/epub+zip" ||
                zip.getEntry("META-INF/container.xml") == null) throw IOException("请选择有效的 EPUB 文件")
            if (zip.size() > 12_000) throw IOException("EPUB 内文件过多")
            var expanded = 0L
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.size !in 0..(150L * 1024 * 1024) || entry.name.startsWith('/') ||
                    '\\' in entry.name || entry.name.split('/').any { it == ".." || it == "." }) {
                    throw IOException("EPUB 包含不受支持的资源")
                }
                expanded += entry.size
                if (expanded > 150L * 1024 * 1024) throw IOException("EPUB 展开后超过 150 MiB")
            }
        }
    }
}

internal fun copyEpub(input: InputStream, file: File, expectedBytes: Long? = null,
                     onProgress: (Float) -> Unit = {}): String {
    if (expectedBytes != null && expectedBytes !in 1..EPUB_LIMIT) throw IOException("单份 EPUB 最多 30 MiB")
    val hash = MessageDigest.getInstance("SHA-256")
    var size = 0L
    var reported = -1L
    file.outputStream().buffered(64 * 1024).use { output ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            size += count
            if (size > EPUB_LIMIT || (expectedBytes != null && size > expectedBytes)) {
                throw IOException("EPUB 大小校验失败")
            }
            hash.update(buffer, 0, count)
            output.write(buffer, 0, count)
            if (expectedBytes != null && size * 100 / expectedBytes != reported) {
                reported = size * 100 / expectedBytes
                onProgress(size.toFloat() / expectedBytes)
            }
        }
    }
    if (size == 0L || (expectedBytes != null && size != expectedBytes)) throw IOException("EPUB 下载不完整")
    return hash.digest().hex()
}

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

internal class ReaderStore(context: Context) {
    val vault = AccountVault(context)
    private val database = Room.databaseBuilder(context, ReaderDatabase::class.java, "reader-library.db")
        .addMigrations(addOnlineHistory, addLocalDetails).build()
    val shelf = database.shelf()
    val epub = EpubFiles(context)
    private val files = File(context.noBackupFilesDir, "reader-epub")
    private val temporary = File(context.cacheDir, "reader-online-epub")

    fun clearTemporaryBooks() {
        temporary.listFiles()?.filter { it.isFile && it.name.startsWith("online-") && it.extension == "epub" }
            ?.forEach { it.delete() }
    }

    suspend fun <T> withOnlineBook(api: ReaderApi, selection: ReadingSelection,
                                   onProgress: (Float) -> Unit, use: suspend (File) -> T): T {
        val remote = checkNotNull(selection.remote)
        require(remote.hash.matches(Regex("[a-f0-9]{64}")))
        var pending: File? = null
        try {
            withContext(Dispatchers.IO + NonCancellable) {
                if (!temporary.isDirectory && !temporary.mkdirs() && !temporary.isDirectory) {
                    throw IOException("无法打开临时阅读目录")
                }
                pending = File.createTempFile("online-", ".epub", temporary)
            }
            coroutineContext.ensureActive()
            val file = checkNotNull(pending)
            if (api.download(remote, file, onProgress) != remote.hash) throw IOException("EPUB 的 SHA-256 校验失败")
            coroutineContext.ensureActive()
            return use(file)
        } finally {
            withContext(Dispatchers.IO + NonCancellable) { pending?.delete() }
        }
    }

    suspend fun refresh(account: Account, api: ReaderApi) {
        val result = mutableListOf<ShelfBook>()
        var page = 1
        do {
            coroutineContext.ensureActive()
            val remote = api.shelf(account.id, page++)
            result += remote.items
        } while (page <= remote.pages)
        database.withTransaction {
            shelf.deleteShelf(account.id)
            shelf.saveShelf(result.distinctBy(ShelfBook::entryId))
        }
    }

    fun valid(book: LocalBook): Boolean = runCatching {
        val file = path(book)
        if (!file.isFile || file.length() !in 1..EPUB_LIMIT) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use {
            val buffer = ByteArray(65536)
            while (true) {
                val length = it.read(buffer)
                if (length < 0) break
                digest.update(buffer, 0, length)
            }
        }
        digest.digest().hex() == book.hash
    }.getOrDefault(false)

    fun path(book: LocalBook) = File(folder(book.owner), "${book.hash}.epub")
    fun cover(book: LocalBook) = File(folder(book.owner), "${book.hash}.jpg").takeIf(File::isFile)
    fun remoteCover(book: ShelfBook) = File(folder(book.owner), "cover-${digest(book.privateCoverUrl ?: book.entryId)}.img")

    suspend fun cachedCover(book: ShelfBook, api: ReaderApi): File? = withContext(Dispatchers.IO) {
        val cover = remoteCover(book)
        if (cover.isFile) return@withContext cover
        val bytes = book.privateCoverUrl?.let(api::privateCover) ?: return@withContext null
        val pending = File.createTempFile("cover-", ".part", folder(book.owner))
        try {
            pending.writeBytes(bytes)
            if (pending.renameTo(cover) || cover.isFile) cover else null
        } finally {
            pending.delete()
        }
    }

    suspend fun download(account: Account, api: ReaderApi, book: ShelfBook, remote: RemoteFile,
                         onProgress: (Float) -> Unit): LocalBook {
        require(book.owner == account.id && remote.id.isNotBlank() && remote.hash.matches(Regex("[a-f0-9]{64}")))
        return install(account, remote.filename, book, remote.id, remote.hash) { pending ->
            api.download(remote, pending, onProgress)
        }
    }

    suspend fun import(account: Account, uri: Uri, filename: String, api:ReaderApi?=null): LocalBook =
        install(account, filename, uploadTo=api) { pending ->
            epub.read(uri).use { copyEpub(it, pending) }
        }

    private suspend fun install(account: Account, filename: String, remoteBook: ShelfBook? = null,
                                remoteId: String? = null, expectedHash: String? = null,
                                uploadTo:ReaderApi?=null, transfer: suspend (File) -> String): LocalBook {
        val directory = folder(account.id)
        val pending = File.createTempFile("incoming-", ".epub", directory)
        try {
            val hash = transfer(pending)
            if (expectedHash != null && hash != expectedHash) throw IOException("EPUB 的 SHA-256 校验失败")
            val id = remoteId ?: "local-$hash"
            val existing = shelf.file(account.id, id)?.takeIf { it.hash == hash }
            if (existing != null && valid(existing) && (uploadTo==null || existing.entryId?.let { uploadTo.local?.get("book:"+it) }!=null)) return existing
            val publication = epub.open(pending)
            try {
                coroutineContext.ensureActive()
                val safeFilename = filename.substringAfterLast('/').substringAfterLast('\\')
                    .filterNot(Char::isISOControl).take(160).ifBlank { "book.epub" }
                var record = existing ?: LocalBook(account.id, id, remoteBook?.entryId, remoteBook?.bookId, hash,
                    safeFilename, publication.metadata.title?.take(200)?.takeIf(String::isNotBlank)
                        ?: remoteBook?.title ?: safeFilename.substringBeforeLast('.'),
                    publication.metadata.authors.joinToString("、") { it.name }.take(200)
                        .ifBlank { remoteBook?.author.orEmpty() }, remoteBook == null,
                    publication.metadata.description?.let { org.jsoup.Jsoup.parse(it).text().take(6000) })
                val cover = File(directory, "$hash.jpg")
                if (!cover.isFile) {
                    publication.cover()?.let { bitmap ->
                        val draft = File.createTempFile("cover-", ".part", directory)
                        try {
                            draft.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 86, it) }
                            if (draft.length() > 0) draft.renameTo(cover)
                        } finally {
                            draft.delete()
                        }
                    }
                }
                if(uploadTo!=null){
                    val saved=uploadTo.importEpub(record,pending)
                    record=record.copy(entryId=saved.getString("entryId"),bookId=saved.getString("bookId"),
                        id=saved.getString("uploadId"),imported=false)
                }
                val final = path(record)
                if (!pending.renameTo(final) && !valid(record)) throw IOException("无法保存 EPUB")
                shelf.saveFile(record)
                return record
            } finally {
                publication.close()
            }
        } finally {
            pending.delete()
        }
    }

    suspend fun upload(api: ReaderApi, book: LocalBook) {
        val linked = if (book.entryId != null && book.bookId != null) book else {
            val (entry, id) = api.privateBook(book)
            book.copy(entryId = entry, bookId = id).also { shelf.saveFile(it) }
        }
        api.upload(checkNotNull(linked.bookId), checkNotNull(linked.entryId), linked, path(linked))
    }

    private fun folder(owner: String) = File(files, digest(owner)).apply {
        if (!isDirectory && !mkdirs() && !isDirectory) throw IOException("无法打开离线书库")
    }

    private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.encodeToByteArray()).hex()
}
