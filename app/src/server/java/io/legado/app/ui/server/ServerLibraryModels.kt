package io.legado.app.ui.server

import androidx.annotation.Keep
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.ui.book.toc.RemoteMediaDirectory

internal const val SERVER_OPEN_CHAPTER = "server_open_chapter"

internal fun ServerBook.directory(connection: ServerConnection, chapters: List<ServerChapter>, current: Int): RemoteMediaDirectory {
    val id = ServerNovel.nativeBookUrl(connection, this)
    val rows = chapters.mapIndexed { index, chapter ->
        BookChapter(url = "$id/chapter/$index", bookUrl = id, title = chapter.title, index = index)
    }
    val selected = current.coerceIn(rows.indices)
    return RemoteMediaDirectory(Book(bookUrl = id, origin = "legado-server", name = name, author = author,
        totalChapterNum = rows.size, durChapterIndex = selected, durChapterTitle = rows[selected].title), rows)
}

internal data class ServerSearchResult(val sourceId: String, val bookUrl: String, val name: String, val author: String?, val coverUrl: String?, val intro: String? = null, val latestChapterTitle: String? = null)
internal data class ServerSearchEvent(val items: List<ServerSearchResult> = emptyList(), val total: Int = 0, val completed: Int = 0)
@Keep internal data class ServerGroup(val id: Long, val name: String, val hidden: Boolean)
internal data class ServerDiscoverySource(val id: String, val name: String, val group: String?)
internal typealias ServerCategory = io.legado.app.ui.main.RemoteCategory
@Keep internal data class ServerBookmark(val id: Long, val chapterIndex: Int, val chapterName: String?, val chapterUrl: String?,
                                         val chapterPos: Int, val bookText: String?, val content: String?, val anchor: NovelAnchor?)
@Keep internal data class ServerBookmarkBook(val bookName: String, val bookAuthor: String?, val shelfId: String?, val count: Int)
internal data class ServerMangaImage(val key: String, val index: Int, val width: Int, val height: Int)
internal data class ServerMangaManifest(val revision: String, val images: List<ServerMangaImage>)
