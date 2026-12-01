package io.legado.app.model

import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.ui.book.read.page.entities.TextChapter

internal const val EXTRA_REMOTE_NOVEL = "remoteNovel"
internal const val REMOTE_NOVEL_SCHEME = "legado-server://"

/** Data for the native reader, owned by the service edition outside the local Room bookshelf. */
internal interface RemoteNovelSession {
    val book: Book
    val chapters: List<BookChapter>

    suspend fun content(chapter: BookChapter, interactive: Boolean): String
    fun forgetContent(index: Int)
    suspend fun illustration(src: String): ByteArray?
    fun restorePosition(chapter: TextChapter): Int?
    fun savePosition(chapter: TextChapter, position: Int): Boolean
    suspend fun addBookmark(chapter: TextChapter, position: Int, note: String): Boolean
}
