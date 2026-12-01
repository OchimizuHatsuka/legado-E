package io.legado.app.ui.server

import android.util.LruCache
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.Bookmark
import io.legado.app.model.RemoteNovelSession
import io.legado.app.model.REMOTE_NOVEL_SCHEME
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.ui.book.read.page.entities.TextParagraph
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import io.legado.app.constant.AppLog
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class ServerNovel(
    private val client: ServerLibraryClient,
    private val connection: ServerConnection,
    private val item: ServerBook,
    private val storage: ServerReadingStorage,
    toc: ServerToc,
    pending: NovelQueue?,
    private val bookmark: ServerBookmark? = null,
    private val explicitChapter: Int? = null,
) : RemoteNovelSession {
    // The native reader uses bookUrl for render/cache identity. Keep it separate from source URLs and Room.
    private val nativeKey = nativeBookUrl(connection, item)
    override val inBookshelf get() = item.shelfId.isNotBlank()
    private val entries = toc.chapters.toList()
    private val contentCache = LruCache<Int, String>(4)
    private val revisions = ConcurrentHashMap<Int, String>()
    private data class ImageRef(val chapterUrl: String, val src: String, val revision: String)
    private val images = ConcurrentHashMap<String, ImageRef>()
    private val saveOrder = Mutex()
    @Volatile private var state = toc.state
    private val pendingPosition = (pending?.tail ?: pending?.head)?.takeIf { it.sourceVersion == state.sourceVersion }?.let {
        ServerPosition(it.chapterUrl, it.chapterIndex, it.chapterTitle, 0.0, it.anchor)
    }
    private var restore = (bookmark?.let { ServerPosition(it.chapterUrl.orEmpty(), it.chapterIndex, it.chapterName, 0.0, it.anchor) }
        ?: pendingPosition ?: state.progress).takeIf { explicitChapter == null }
    private val startChapter = explicitChapter?.coerceIn(entries.indices) ?: restore?.let { saved ->
        val byUrl = entries.indexOfFirst { it.url == saved.chapterUrl }
        val title = saved.chapterTitle?.let(::normalizedTitle)
        val byTitle = if (!title.isNullOrBlank()) entries.indices.filter { normalizedTitle(entries[it].title) == title }.singleOrNull() else null
        (byUrl.takeIf { it >= 0 } ?: byTitle ?: saved.chapterIndex).coerceIn(entries.indices)
    } ?: item.chapterIndex.coerceIn(entries.indices)
    private var restoreChapter = startChapter
    private var restoreBookmarkOffset = bookmark?.chapterPos
    private var marksById = emptyMap<Long, ServerBookmark>()

    override val book = Book(
        bookUrl = nativeKey,
        tocUrl = nativeKey,
        origin = "legado-server",
        name = item.name,
        author = item.author,
        totalChapterNum = entries.size,
        durChapterIndex = startChapter,
    )

    override val chapters = entries.mapIndexed { index, chapter ->
        BookChapter(url = "$nativeKey/chapter/$index", title = chapter.title, bookUrl = nativeKey, index = index)
    }

    override suspend fun content(chapter: BookChapter, interactive: Boolean): String {
        contentCache.get(chapter.index)?.let { return it }
        val chapterUrl = entries[chapter.index].url
        val body = try { client.content(connection, item, chapterUrl, interactive) }
        catch (error: IOException) {
            if (!inBookshelf || error is ServerClientException && error.status?.let { it in 400..499 } != false) throw error
            storage.body(connection, item, chapterUrl) ?: throw ServerClientException(io.legado.app.R.string.server_not_downloaded)
        }
        revisions[chapter.index] = body.revision
        // Rebuild only illustrations. Native layout sees opaque HTTP-looking references, never upstream URLs.
        val prepared = imageTags.replace(body.content) { match ->
            val src = Jsoup.parseBodyFragment(match.value).selectFirst("img")?.attr("src")
            if (src == null || src.toHttpUrlOrNull() == null) return@replace ""
            val key = UUID.nameUUIDFromBytes("$chapterUrl\u0000$src\u0000${body.revision}".toByteArray(Charsets.UTF_8))
            val ref = "https://legado.invalid/illustration/$key"
            images[ref] = ImageRef(chapterUrl, src, body.revision)
            "<img src=\"$ref\">"
        }
        contentCache.put(chapter.index, prepared)
        return prepared
    }

    override fun forgetContent(index: Int) {
        contentCache.remove(index)
    }

    override suspend fun cachedContent(chapter: BookChapter): String? = contentCache.get(chapter.index)
        ?: entries.getOrNull(chapter.index)?.takeIf { inBookshelf }?.let { storage.body(connection, item, it.url)?.content }

    override suspend fun illustration(src: String): ByteArray? {
        if (!inBookshelf) return null
        val (chapterUrl, upstream, revision) = images[src] ?: return null
        return try {
            storage.readImage(connection, item, imageKey(chapterUrl, revision, upstream))
                ?: client.illustration(connection, item, chapterUrl, upstream)
        } catch (_: IOException) {
            null
        }
    }

    override fun restorePosition(chapter: TextChapter): Int? {
        val saved = restore ?: return null
        if (chapter.chapter.index != restoreChapter) return null
        restore = null
        val bookmarkOffset = restoreBookmarkOffset
        restoreBookmarkOffset = null
        val paragraphs = textParagraphs(chapter)
        val anchor = saved.anchor
        if (anchor == null) {
            if (bookmarkOffset != null) {
                var offset = bookmarkOffset
                for (paragraph in paragraphs) {
                    val text = paragraph.text.trim()
                    if (offset <= text.length) return paragraph.chapterPosition + (paragraph.text.length - paragraph.text.trimStart().length) + offset
                    offset -= text.length + 1
                }
                return 0
            }
            val index = (saved.scrollPosition * (paragraphs.size - 1)).toInt().coerceAtLeast(0)
            return paragraphs.getOrNull(index)?.chapterPosition ?: 0
        }
        val resolved = if (anchor.revision == revisions[chapter.chapter.index]) {
            paragraphs.getOrNull(anchor.paragraph)?.let { it to anchor.offset }
        } else if (anchor.quote.isNotEmpty()) {
            var match: Pair<TextParagraph, Int>? = null
            for (paragraph in paragraphs) {
                val text = paragraph.text.trim()
                val offset = text.indexOf(anchor.quote)
                if (offset < 0) continue
                if (match != null || offset != text.lastIndexOf(anchor.quote)) return 0
                match = paragraph to offset
            }
            match
        } else null
        return resolved?.let { (paragraph, offset) ->
            paragraph.chapterPosition + (paragraph.text.length - paragraph.text.trimStart().length) + offset.coerceIn(0, paragraph.text.trim().length)
        } ?: 0
    }

    private fun positionAnchor(chapter: TextChapter, position: Int): Pair<NovelAnchor, Int>? {
        val index = chapter.chapter.index
        val revision = revisions[index] ?: return null
        val paragraphs = textParagraphs(chapter)
        if (paragraphs.isEmpty()) return null
        val paragraph = paragraphs.indexOfLast { it.chapterPosition <= position }.coerceAtLeast(0)
        val selected = paragraphs[paragraph]
        val text = selected.text.trim()
        var offset = (position - selected.chapterPosition - (selected.text.length - selected.text.trimStart().length)).coerceIn(0, text.length)
        if (offset < text.length && text[offset].isLowSurrogate()) offset = (offset - 1).coerceAtLeast(0)
        val anchor = NovelAnchor(paragraph, offset, text.drop(offset).take(56).trimEnd { it.isHighSurrogate() }, revision)
        return anchor to (paragraphs.take(paragraph).sumOf { it.text.trim().length + 1 } + offset)
    }

    override suspend fun addBookmark(chapter: TextChapter, position: Int, note: String): Boolean {
        if (!inBookshelf) return false
        val (anchor, offset) = positionAnchor(chapter, position) ?: return false
        val index = chapter.chapter.index
        client.addBookmark(connection, item, entries[index], index, offset, anchor, note)
        return true
    }

    override suspend fun bookmarks(): List<Bookmark> = if (!inBookshelf) emptyList() else client.bookmarks(connection, item.shelfId).also { marks ->
        marksById = marks.associateBy { it.id }
    }.mapNotNull { mark ->
        bookmarkChapter(mark)?.let { index ->
            Bookmark(time = mark.id, bookName = item.name, bookAuthor = item.author, chapterIndex = index,
                chapterName = mark.chapterName ?: entries[index].title, chapterPos = mark.chapterPos,
                bookText = mark.bookText.orEmpty(), content = mark.content.orEmpty())
        }
    }

    override suspend fun editBookmark(bookmark: Bookmark) {
        val mark = marksById.getValue(bookmark.time)
        client.editBookmark(connection, mark, bookmark.content, bookmark.bookText)
    }

    override suspend fun deleteBookmark(bookmark: Bookmark) {
        client.deleteBookmark(connection, marksById.getValue(bookmark.time))
    }

    override fun restoreBookmark(id: Long): Int? {
        val mark = marksById[id] ?: return null
        val index = bookmarkChapter(mark) ?: return null
        restore = ServerPosition(entries[index].url, index, entries[index].title, 0.0, mark.anchor)
        restoreChapter = index
        restoreBookmarkOffset = mark.chapterPos
        return index
    }

    private fun bookmarkChapter(mark: ServerBookmark): Int? = entries.indexOfFirst { it.url == mark.chapterUrl }
        .takeIf { it >= 0 } ?: mark.chapterIndex.takeIf { it in entries.indices }

    override fun savePosition(chapter: TextChapter, position: Int): Boolean {
        if (!inBookshelf) return false
        val (anchor, _) = positionAnchor(chapter, position) ?: return false
        val index = chapter.chapter.index
        val part = entries[index]
        val base = state
        val write = NovelWrite(base.sourceId, base.bookUrl, base.sourceVersion, base.version, UUID.randomUUID().toString(),
            part.url, index, part.title, anchor, base.progress?.takeIf { base.version == 0L }?.updatedAt)
        ServerProgressQueue.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                saveOrder.withLock {
                    storage.amend(connection, item.shelfId) { old ->
                        if (old != null) old.copy(tail = write)
                        else NovelQueue(write.copy(expectedVersion = maxOf(write.expectedVersion, state.version)))
                    }
                }
                syncProgress()
                val pending = storage.pending(connection, item.shelfId)
                if (pending != null && pending.conflict == null) {
                    ServerProgressQueue.retry(connection, item.shelfId) {
                        syncProgress()
                        val pending = storage.pending(connection, item.shelfId)
                        pending == null || pending.conflict != null
                    }
                }
            } catch (_: IOException) {
                // Keep the durable local position when the device must be paired again.
            } catch (error: android.database.sqlite.SQLiteException) {
                AppLog.put("保存本机阅读进度失败", error)
            }
        }
        return true
    }

    suspend fun syncProgress(): NovelReply? {
        if (!inBookshelf) return null
        val response = ServerProgressQueue.flush(client, storage, connection, item.shelfId) ?: return null
        if (response.applied && response.state.sourceVersion == state.sourceVersion) {
            state = response.state.copy(version = response.acknowledgedVersion ?: response.state.version)
            if (response.acknowledgedVersion == response.state.version) storage.saveToc(connection, item, ServerToc(entries, response.state))
        }
        return response
    }

    private fun textParagraphs(chapter: TextChapter) = chapter.paragraphsInternal.filter { it.text.isNotBlank() }

    internal companion object {
        private val imageTags = Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE)
        private fun normalizedTitle(title: String) = title.lowercase().filter { it.isLetterOrDigit() }
        private fun imageKey(url: String, revision: String, src: String) = "$url\u0000$revision\u0000$src"

        fun nativeBookUrl(connection: ServerConnection, book: ServerBook): String {
            val id = book.shelfId.ifBlank { "preview-${UUID.nameUUIDFromBytes("${book.sourceId}\u0000${book.bookUrl}".toByteArray(Charsets.UTF_8))}" }
            return "$REMOTE_NOVEL_SCHEME${connection.instanceId}/$id/${book.sourceVersion}"
        }

        suspend fun download(client: ServerLibraryClient, connection: ServerConnection, item: ServerBook, storage: ServerReadingStorage,
                             chapters: List<ServerChapter>, onProgress: (Int) -> Unit) {
            chapters.forEachIndexed { index, chapter ->
                    val body = client.content(connection, item, chapter.url, interactive = false)
                for (match in imageTags.findAll(body.content)) {
                    val src = Jsoup.parseBodyFragment(match.value).selectFirst("img")?.attr("src") ?: continue
                    val key = imageKey(chapter.url, body.revision, src)
                    if (storage.readImage(connection, item, key) != null) continue
                    val bytes = client.illustration(connection, item, chapter.url, src)
                        ?: throw ServerClientException(io.legado.app.R.string.server_image_download_failed)
                    storage.saveImage(connection, item, key, bytes)
                }
                storage.saveBody(connection, item, chapter.url, body)
                onProgress(index + 1)
            }
        }
    }
}
