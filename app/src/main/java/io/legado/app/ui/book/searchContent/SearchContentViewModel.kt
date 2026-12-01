package io.legado.app.ui.book.searchContent


import android.app.Application
import io.legado.app.base.BaseViewModel
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.config.AppConfig
import io.legado.app.model.ReadBook
import io.legado.app.model.REMOTE_NOVEL_SCHEME
import io.legado.app.model.RemoteNovelSession
import io.legado.app.utils.ChineseUtils
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class SearchContentViewModel(application: Application) : BaseViewModel(application) {
    companion object {
        var replaceEnabled: Boolean = false
        var regexReplace: Boolean = false
    }
    var bookUrl: String = ""
    var book: Book? = null
    private var remote: RemoteNovelSession? = null
    val isRemote get() = bookUrl.startsWith(REMOTE_NOVEL_SCHEME)
    private var contentProcessor: ContentProcessor? = null
    var lastQuery: String = ""
    var searchResultCounts = 0
    val cacheChapterNames = hashSetOf<String>()
    val searchResultList: MutableList<SearchResult> = mutableListOf()

    fun initBook(bookUrl: String, success: () -> Unit) {
        this.bookUrl = bookUrl
        if (isRemote) {
            remote = ReadBook.remoteNovel?.takeIf { it.book.bookUrl == bookUrl }
            book = remote?.book
            success()
            return
        }
        execute {
            book = appDb.bookDao.getBook(bookUrl)
            book?.let {
                contentProcessor = ContentProcessor.get(it.name, it.origin)
            }
        }.onSuccess {
            success.invoke()
        }
    }

    fun searchChapters(): List<BookChapter> = if (isRemote) remote?.chapters.orEmpty() else appDb.bookChapterDao.getChapterList(bookUrl)

    suspend fun searchChapter(
        query: String,
        chapter: BookChapter
    ): List<SearchResult> {
        val searchResultsWithinChapter: MutableList<SearchResult> = mutableListOf()
        val book = book ?: return searchResultsWithinChapter
        val session = remote
        val chapterContent = if (isRemote) {
            val current = ReadBook.curTextChapter?.takeIf { ReadBook.book?.bookUrl == bookUrl && it.chapter.index == chapter.index && it.isCompleted }
            current?.getContent() ?: session?.cachedContent(chapter)?.replace(Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE), "")
        } else BookHelp.getContent(book, chapter)
        chapterContent ?: return searchResultsWithinChapter
        currentCoroutineContext().ensureActive()
        val title = if (isRemote) chapter.title else when (AppConfig.chineseConverterType) {
            1 -> ChineseUtils.t2s(chapter.title)
            2 -> ChineseUtils.s2t(chapter.title)
            else -> chapter.title
        }
        currentCoroutineContext().ensureActive()
        if (!isRemote) chapter.title = title
        val mContent = if (isRemote) chapterContent else contentProcessor!!.getContent(
            book, chapter, chapterContent, useReplace = replaceEnabled
        ).toString()
        val positions = searchPosition(mContent, query)
        positions.forEachIndexed { index, position ->
            currentCoroutineContext().ensureActive()
            val construct = getResultAndQueryIndex(mContent, position, query)
            val result = SearchResult(
                resultCountWithinChapter = index,
                resultText = construct.second,
                chapterTitle = title,
                query = query,
                chapterIndex = chapter.index,
                queryIndexInResult = construct.first,
                queryIndexInChapter = position,
                isRegex = regexReplace
            )
            searchResultsWithinChapter.add(result)
        }
        searchResultCounts += searchResultsWithinChapter.size
        return searchResultsWithinChapter
    }

    private suspend fun searchPosition(content: String, pattern: String): List<Int> {
        val position: MutableList<Int> = mutableListOf()
        if (regexReplace) { // 正则表达式搜索
            try {
                Regex(pattern).findAll(content).forEach { match ->
                    currentCoroutineContext().ensureActive()
                    position.add(match.range.first)
                }
            } catch (e: Exception) {
                return position
            }
        } else {
            var index = content.indexOf(pattern)
            while (index >= 0) {
                currentCoroutineContext().ensureActive()
                position.add(index)
                index = content.indexOf(pattern, index + pattern.length)
            }
        }
        return position
    }

    private fun getResultAndQueryIndex(
        content: String,
        queryIndexInContent: Int,
        query: String
    ): Pair<Int, String> {
        // 左右移动20个字符，构建关键词周边文字，在搜索结果里显示
        // 判断段落，只在关键词所在段落内分割
        // 利用标点符号分割完整的句
        // length和设置结合，自由调整周边文字长度
        val length = 20
        var po1 = queryIndexInContent - length
        var po2 = queryIndexInContent + query.length + length
        if (po1 < 0) {
            po1 = 0
        }
        if (po2 > content.length) {
            po2 = content.length
        }
        val queryIndexInResult = queryIndexInContent - po1
        val newText = content.substring(po1, po2)
        return queryIndexInResult to newText
    }

}
