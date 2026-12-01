package io.legado.app.ui.server

import android.content.Context
import android.util.AtomicFile
import androidx.annotation.Keep
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import com.google.gson.reflect.TypeToken
import io.legado.app.utils.GSON
import io.legado.app.data.entities.Book
import io.legado.app.help.book.BookHelp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.IOException
import java.security.MessageDigest

@Keep internal data class NovelAnchor(val paragraph: Int, val offset: Int, val quote: String, val revision: String)
@Keep internal data class ServerMangaPosition(val imageIndex: Int, val imageKey: String, val manifestRevision: String)
@Keep internal data class ServerPlaybackPosition(val trackKey: String, val positionMs: Long, val segmentIndex: Int? = null)
@Keep internal data class ServerPosition(val chapterUrl: String, val chapterIndex: Int, val chapterTitle: String?, val scrollPosition: Double, val anchor: NovelAnchor?, val updatedAt: Long = 0, val manga: ServerMangaPosition? = null, val positionMs: Long? = null, val playback: ServerPlaybackPosition? = null)
@Keep internal data class ServerNovelState(val shelfId: String, val sourceId: String, val bookUrl: String, val sourceVersion: Long, val version: Long, val progress: ServerPosition?)
@Keep internal data class NovelWrite(
    val sourceId: String, val bookUrl: String, val sourceVersion: Long, val expectedVersion: Long, val operationId: String,
    val chapterUrl: String, val chapterIndex: Int, val chapterTitle: String, val anchor: NovelAnchor?,
    val expectedLegacyAt: Long?,
    val manga: ServerMangaPosition? = null,
    val playback: ServerPlaybackPosition? = null,
    val medium: String? = null,
)
@Keep internal data class NovelReply(val state: ServerNovelState, val applied: Boolean, val acknowledgedVersion: Long?)
@Keep internal data class ServerBody(val content: String, val revision: String)
@Keep internal data class ServerToc(val chapters: List<ServerChapter>, val state: ServerNovelState)
@Keep internal data class OfflineTrack(val key: String, val mime: String?)
@Keep internal data class OfflinePlayback(val tracks: List<OfflineTrack>)
@Keep internal data class NovelQueue(val head: NovelWrite, val tail: NovelWrite? = null, val conflict: ServerNovelState? = null)

@Entity(tableName = "records")
internal data class ReadingRecord(@PrimaryKey val key: String, val value: String)

@Dao internal interface ReadingRecords {
    @Query("select value from records where `key` = :key")
    suspend fun get(key: String): String?

    @Query("select * from records where substr(`key`, 1, length(:prefix)) = :prefix")
    suspend fun prefix(prefix: String): List<ReadingRecord>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(record: ReadingRecord)

    @Query("delete from records where substr(`key`, 1, length(:prefix)) = :prefix")
    suspend fun delete(prefix: String)
}

@Database(entities = [ReadingRecord::class], version = 1, exportSchema = false)
internal abstract class ServerReadingDatabase : RoomDatabase() {
    abstract fun records(): ReadingRecords
}

internal class ServerReadingStorage private constructor(context: Context) {
    private val db = Room.databaseBuilder(context, ServerReadingDatabase::class.java, "server-reading.db").build()
    private val records = db.records()
    private val files = File(context.filesDir, "server-downloads")

    suspend fun shelf(connection: ServerConnection): List<ServerBook>? = records.get("shelf/${instance(connection)}")?.let {
        GSON.fromJson(it, object : TypeToken<List<ServerBook>>() {}.type)
    }
    suspend fun saveShelf(connection: ServerConnection, books: List<ServerBook>) = put("shelf/${instance(connection)}", books)

    suspend fun groups(connection: ServerConnection): List<ServerGroup> = records.get("groups/${instance(connection)}")?.let {
        GSON.fromJson<List<ServerGroup>>(it, object : TypeToken<List<ServerGroup>>() {}.type)
    }.orEmpty()
    suspend fun saveGroups(connection: ServerConnection, groups: List<ServerGroup>) = put("groups/${instance(connection)}", groups)

    suspend fun toc(connection: ServerConnection, book: ServerBook): ServerToc? =
        get("toc/${identity(connection, book)}", ServerToc::class.java)
    suspend fun saveToc(connection: ServerConnection, book: ServerBook, toc: ServerToc) = put("toc/${identity(connection, book)}", toc)

    suspend fun body(connection: ServerConnection, book: ServerBook, chapterUrl: String): ServerBody? =
        get("body/${identity(connection, book)}/${digest(chapterUrl)}", ServerBody::class.java)
    suspend fun saveBody(connection: ServerConnection, book: ServerBook, chapterUrl: String, body: ServerBody) =
        put("body/${identity(connection, book)}/${digest(chapterUrl)}", body)

    suspend fun readImage(connection: ServerConnection, book: ServerBook, key: String): ByteArray? = withContext(Dispatchers.IO) {
        try { image(connection, book, key).readFully() } catch (_: FileNotFoundException) { null }
    }

    suspend fun saveImage(connection: ServerConnection, book: ServerBook, key: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        val file = image(connection, book, key)
        file.baseFile.parentFile?.mkdirs()
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) }
        catch (error: Throwable) { file.failWrite(stream); throw error }
    }

    suspend fun manga(connection: ServerConnection, book: ServerBook, chapter: String): ServerMangaManifest? =
        get("manga/${identity(connection, book)}/${digest(chapter)}", ServerMangaManifest::class.java)

    suspend fun saveManga(connection: ServerConnection, book: ServerBook, chapter: String, manifest: ServerMangaManifest) =
        put("manga/${identity(connection, book)}/${digest(chapter)}", manifest)

    suspend fun playback(connection: ServerConnection, book: ServerBook, chapter: String): OfflinePlayback? =
        get("playback/${identity(connection, book)}/${digest(chapter)}", OfflinePlayback::class.java)

    suspend fun savePlayback(connection: ServerConnection, book: ServerBook, chapter: String, manifest: OfflinePlayback) =
        put("playback/${identity(connection, book)}/${digest(chapter)}", manifest)

    fun trackFile(connection: ServerConnection, book: ServerBook, chapter: String, key: String): File =
        File(files, "${identity(connection, book)}/playback/${digest(chapter)}/${digest(key)}")

    fun saveTrack(file: File, input: InputStream, limit: Long): Long {
        file.parentFile?.mkdirs()
        val destination = AtomicFile(file)
        val write = destination.startWrite()
        try {
            var total = 0L
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > limit) throw IOException("Offline chapter exceeds the download limit")
                write.write(buffer, 0, count)
            }
            if (total == 0L) throw IOException("Empty media file")
            destination.finishWrite(write)
            return total
        } catch (error: Throwable) {
            destination.failWrite(write)
            throw error
        }
    }

    suspend fun clearDownload(connection: ServerConnection, book: ServerBook) {
        val identity = shelfIdentity(connection, book)
        db.withTransaction {
            records.delete("body/$identity/")
            records.delete("manga/$identity/")
            records.delete("playback/$identity/")
        }
        withContext(Dispatchers.IO) {
            File(files, identity).deleteRecursively()
            BookHelp.clearCache(Book(bookUrl = ServerNovel.nativeBookUrl(connection, book), name = book.name, author = book.author))
        }
    }

    suspend fun pending(connection: ServerConnection, shelfId: String): NovelQueue? = get(queueKey(connection, shelfId), NovelQueue::class.java)

    suspend fun pendingIds(connection: ServerConnection): List<String> = records.prefix("queue/${instance(connection)}/").map { it.key.substringAfterLast('/') }

    suspend fun amend(connection: ServerConnection, shelfId: String, change: (NovelQueue?) -> NovelQueue?) = db.withTransaction {
        val key = queueKey(connection, shelfId)
        val next = change(get(key, NovelQueue::class.java))
        if (next == null) records.delete(key) else put(key, next)
    }

    private suspend fun <T> get(key: String, type: Class<T>): T? = records.get(key)?.let { GSON.fromJson(it, type) }
    private suspend fun put(key: String, value: Any) = records.put(ReadingRecord(key, GSON.toJson(value)))
    private fun instance(connection: ServerConnection) = digest(connection.instanceId)
    private fun shelfIdentity(connection: ServerConnection, book: ServerBook) = "${instance(connection)}/${digest(book.shelfId)}"
    private fun identity(connection: ServerConnection, book: ServerBook) = "${shelfIdentity(connection, book)}/${book.sourceVersion}"
    private fun queueKey(connection: ServerConnection, shelfId: String) = "queue/${instance(connection)}/$shelfId"
    private fun image(connection: ServerConnection, book: ServerBook, key: String) = AtomicFile(File(files, "${identity(connection, book)}/${digest(key)}"))

    companion object {
        @Volatile private var storage: ServerReadingStorage? = null
        fun get(context: Context): ServerReadingStorage = storage ?: synchronized(this) {
            storage ?: ServerReadingStorage(context.applicationContext).also { storage = it }
        }

        private fun digest(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
