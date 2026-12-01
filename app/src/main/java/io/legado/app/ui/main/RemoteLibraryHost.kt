package io.legado.app.ui.main

import android.view.Menu
import android.view.MenuItem
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.rule.FlexChildStyle
import kotlinx.coroutines.flow.StateFlow

/** The main fragments render these snapshots without storing server data in the local library. */
interface RemoteLibraryHost {
    val remoteShelf: RemoteShelf?
    val remoteExplore: RemoteExplore?
    val remoteProfile: RemoteProfile?
}

interface RemoteProfile {
    val address: String
    val addressLabel: Int
    val disconnectLabel: Int
    fun bookmarks()
    fun manageSources()
    fun disconnect()
}

data class RemoteShelfState(
    val books: List<Book> = emptyList(),
    val groups: List<BookGroup> = emptyList(),
    val memberships: Map<String, List<Long>> = emptyMap(),
    val loading: Boolean = false,
    val message: String? = null,
)

interface RemoteShelf {
    val shelfState: StateFlow<RemoteShelfState>
    fun refreshShelf()
    fun read(book: Book)
    fun manage(book: Book)
    fun manageGroups()
    fun search()
    fun importLocal()
    fun applyLayout()
    fun createMenu(menu: Menu)
    fun onMenu(item: MenuItem)
}

data class RemoteCategory(
    val title: String,
    val url: String?,
    val action: String?,
    val selected: String?,
    val options: List<String>,
    val children: List<RemoteCategory>,
    val type: String,
    val displayLabel: String?,
    val style: FlexChildStyle? = null,
)

interface RemoteExplore {
    suspend fun sources(): List<BookSourcePart>
    suspend fun categories(source: String): List<RemoteCategory>
    suspend fun action(source: String, category: RemoteCategory, value: String)
    fun open(source: String, category: RemoteCategory)
    fun search(source: String)
}
