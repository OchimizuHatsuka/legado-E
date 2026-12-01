package io.legado.app.ui.server

import androidx.annotation.Keep

internal data class ServerSearchResult(val sourceId: String, val bookUrl: String, val name: String, val author: String?, val coverUrl: String?)
internal data class ServerSearchEvent(val items: List<ServerSearchResult> = emptyList(), val total: Int = 0, val completed: Int = 0)
@Keep internal data class ServerGroup(val id: Long, val name: String, val hidden: Boolean)
internal data class ServerCategory(val title: String, val url: String?, val action: String?, val selected: String?, val options: List<String>, val children: List<ServerCategory>, val type: String)
@Keep internal data class ServerBookmark(val id: Long, val chapterIndex: Int, val chapterName: String?, val chapterUrl: String?,
                                         val chapterPos: Int, val bookText: String?, val content: String?, val anchor: NovelAnchor?)
@Keep internal data class ServerBookmarkBook(val bookName: String, val bookAuthor: String?, val shelfId: String?, val count: Int)
