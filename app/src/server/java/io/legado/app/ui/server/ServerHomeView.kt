package io.legado.app.ui.server

import android.view.Menu
import android.view.MenuItem
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentStatePagerAdapter
import androidx.lifecycle.lifecycleScope
import androidx.viewpager.widget.ViewPager
import io.legado.app.R
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.databinding.ActivityMainBinding
import io.legado.app.databinding.ActivityBookInfoBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.ui.main.RemoteProfile
import io.legado.app.ui.main.RemoteShelf
import io.legado.app.ui.main.RemoteShelfState
import io.legado.app.ui.main.bookshelf.BaseBookshelfFragment
import io.legado.app.ui.main.bookshelf.style1.BookshelfFragment1
import io.legado.app.ui.main.bookshelf.style2.BookshelfFragment2
import io.legado.app.ui.main.explore.ExploreFragment
import io.legado.app.ui.main.my.MyFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

@Suppress("DEPRECATION")
internal class ServerHomeView(
    private val activity: AppCompatActivity,
    private val connection: ServerConnection,
    private val client: ServerLibraryClient,
    private val storage: ServerReadingStorage,
    private val actions: ServerLibraryActions,
    private val openBook: (ServerBook) -> Unit,
    private val openDirectory: (ServerBook) -> Unit,
    private val sourceManager: () -> Unit,
    private val offline: (ServerBook) -> Unit,
    private val sync: suspend () -> Unit,
    private val upload: () -> Unit,
    private val cancelDownload: () -> Unit,
    private val unpair: () -> Unit,
) : RemoteShelf, RemoteProfile {
    private val main = ActivityMainBinding.inflate(activity.layoutInflater)
    val root = FrameLayout(activity).apply { addView(main.root, FrameLayout.LayoutParams(-1, -1)) }
    override val shelfState = MutableStateFlow(RemoteShelfState())
    override val address get() = connection.url
    override val addressLabel = R.string.server_address
    override val disconnectLabel = R.string.server_disconnect
    private var cancelItem: MenuItem? = null
    private var downloading = false
    private var books = emptyList<ServerBook>()
    private var groups = emptyList<ServerGroup>()
    private var shelfJob: Job? = null
    private val pages = ArrayDeque<Pair<View, () -> Unit>>()
    val browse = ServerBrowseResults(activity, activity.lifecycleScope, client, connection,
        inShelf = { source, url -> books.any { it.sourceId == source && it.bookUrl == url } },
        preview = { result, switching ->
            if (switching == null) showBook(result) else actions.preview(result, switching)
        }, showResults = ::showResults, closeResults = ::closeResults,
        suggestions = { shelfState.value.books }, openSuggestion = ::manage, manageSources = ::manageSources)

    init {
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets.inset(bars.left, bars.top, bars.right, bars.bottom)
        }
    }

    fun attachPages(initialTab: Int?) {
        val tabs = listOf(R.id.menu_bookshelf, R.id.menu_discovery, R.id.menu_my_config).filter {
            it != R.id.menu_discovery || AppConfig.showDiscovery
        }
        val shelf: BaseBookshelfFragment = if (AppConfig.bookGroupStyle == 1) BookshelfFragment2(0) else BookshelfFragment1(0)
        val explore = ExploreFragment(tabs.indexOf(R.id.menu_discovery))
        val profile = MyFragment(tabs.lastIndex)
        fun fragment(position: Int): Fragment = when (tabs[position]) {
            R.id.menu_bookshelf -> shelf
            R.id.menu_discovery -> explore
            else -> profile
        }
        main.bottomNavigationView.menu.findItem(R.id.menu_rss).isVisible = false
        main.bottomNavigationView.menu.findItem(R.id.menu_discovery).isVisible = AppConfig.showDiscovery
        main.viewPagerMain.offscreenPageLimit = tabs.size - 1
        main.viewPagerMain.adapter = object : FragmentStatePagerAdapter(activity.supportFragmentManager, BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT) {
            override fun getCount() = tabs.size
            override fun getItem(position: Int) = fragment(position)
        }
        main.bottomNavigationView.setOnItemSelectedListener { item ->
            val position = tabs.indexOf(item.itemId)
            if (position < 0) false else {
                main.viewPagerMain.currentItem = position
                true
            }
        }
        main.bottomNavigationView.setOnItemReselectedListener { item ->
            when (item.itemId) {
                R.id.menu_bookshelf -> if (shelf.isAdded) shelf.gotoTop()
                R.id.menu_discovery -> if (explore.isAdded) explore.compressExplore()
            }
        }
        main.viewPagerMain.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) {
                main.bottomNavigationView.menu.findItem(tabs[position]).isChecked = true
            }
        })
        val defaultPage = when (AppConfig.defaultHomePage) {
            "explore" -> tabs.indexOf(R.id.menu_discovery).coerceAtLeast(0)
            "my" -> tabs.lastIndex
            else -> 0
        }
        main.viewPagerMain.setCurrentItem(initialTab?.coerceIn(tabs.indices) ?: defaultPage, false)
    }

    fun tab() = main.viewPagerMain.currentItem

    override fun refreshShelf() {
        if (shelfJob?.isActive == true) return
        shelfJob = activity.lifecycleScope.launch {
            var offline = false
            try {
                shelfState.update { it.copy(loading = true, message = null) }
                books = try {
                    client.bookshelf(connection).also { storage.saveShelf(connection, it) }
                } catch (error: IOException) {
                    if (error is ServerClientException && error.status?.let { it in 400..499 } != false) throw error
                    offline = true
                    storage.shelf(connection) ?: throw error
                }
                groups = if (offline) storage.groups(connection) else try {
                    client.groups(connection).also { storage.saveGroups(connection, it) }
                } catch (_: IOException) { storage.groups(connection) }
                renderShelf()
                if (offline) Toast.makeText(activity, R.string.server_offline_shelf, Toast.LENGTH_SHORT).show()
                sync()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (error is ServerClientException && error.status == 401) {
                    books = emptyList()
                    groups = emptyList()
                    renderShelf()
                }
                showMessage(error.message ?: activity.getString(R.string.server_request_failed))
            } finally {
                shelfState.update { it.copy(loading = false) }
            }
        }
    }

    private fun renderShelf() {
        val hidden = groups.filter { it.hidden }.mapTo(hashSetOf()) { it.id }
        val visible = books.filter { book -> book.groupIds.none { it in hidden } }
        val groupRows = groups.filterNot { it.hidden }.map { BookGroup(it.id, it.name) }.let { rows ->
            if (rows.isEmpty()) rows else listOf(BookGroup(BookGroup.IdAll, activity.getString(R.string.all))) + rows
        }
        val rows = visible.map { book ->
            Book(bookUrl = book.shelfId, origin = "", name = book.name, author = book.author, type = book.bookType,
                durChapterIndex = book.chapterIndex, totalChapterNum = book.totalChapters, durChapterTime = book.lastReadAt,
                coverUrl = book.coverUrl.serverCoverUrl())
        }
        // Book equality only compares its URL. Publish the new rows with the loading transition.
        shelfState.value = RemoteShelfState(rows, groupRows, visible.associate { book -> book.shelfId to book.groupIds })
        browse.updateShelfBadges()
    }

    fun showMessage(message: String?) = shelfState.update { it.copy(message = message?.takeUnless(String::isBlank)) }

    override fun read(book: Book) { books.firstOrNull { it.shelfId == book.bookUrl }?.let(openBook) }

    override fun manage(book: Book) {
        val target = books.firstOrNull { it.shelfId == book.bookUrl } ?: return
        showBook(ServerSearchResult(target.sourceId, target.bookUrl, target.name, target.author, target.coverUrl), target)
    }

    override fun manageGroups() { actions.manageGroups() }
    override fun search() = search(null)
    fun search(switching: ServerBook?) = browse.searchBooks(switching)
    override fun importLocal() = upload()
    override fun applyLayout() {
        main.viewPagerMain.adapter = null
        activity.recreate()
    }
    override fun bookmarks() { actions.bookmarkOverview() }
    override fun manageSources() = sourceManager()
    fun refreshDiscovery() {
        activity.supportFragmentManager.fragments.filterIsInstance<ExploreFragment>().firstOrNull()?.refreshRemoteSources()
    }
    override fun disconnect() = unpair()

    override fun createMenu(menu: Menu) {
        cancelItem = menu.add(R.string.server_cancel_download).apply { isVisible = downloading }
    }

    override fun onMenu(item: MenuItem) { if (item === cancelItem) cancelDownload() }

    fun setDownloading(value: Boolean) {
        downloading = value
        cancelItem?.isVisible = value
    }

    private fun showResults(view: View, cancel: () -> Unit) {
        (pages.lastOrNull()?.first ?: main.root).isVisible = false
        pages.addLast(view to cancel)
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        ViewCompat.requestApplyInsets(root)
    }

    private fun closeResults() {
        val (view, cancel) = pages.removeLastOrNull() ?: return
        cancel()
        root.removeView(view)
        (pages.lastOrNull()?.first ?: main.root).isVisible = true
        ViewCompat.requestApplyInsets(root)
    }

    fun back(): Boolean {
        if (pages.isNotEmpty()) {
            closeResults()
            return true
        }
        if (main.viewPagerMain.currentItem != 0) {
            main.viewPagerMain.currentItem = 0
            return true
        }
        return activity.supportFragmentManager.fragments.filterIsInstance<BookshelfFragment2>().firstOrNull()?.back() == true
    }

    fun dispose(removePages: Boolean = true) {
        shelfJob?.cancel()
        while (pages.isNotEmpty()) closeResults()
        if (removePages && !activity.supportFragmentManager.isStateSaved) main.viewPagerMain.adapter = null
    }

    private fun showBook(result: ServerSearchResult, initial: ServerBook? = null) {
        val inflater = LayoutInflater.from(activity)
        val detail = ActivityBookInfoBinding.inflate(inflater)
        val title = detail.titleBar
        title.useActivityActionBar = false
        title.title = result.name
        title.toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        title.setNavigationOnClickListener { closeResults() }
        detail.tvName.text = result.name
        detail.tvAuthor.text = activity.getString(R.string.author_show, result.author.orEmpty())
        detail.tvOrigin.text = result.sourceId
        detail.ivWeb.isVisible = false
        detail.icBookLast.isVisible = false
        detail.tvLasted.isVisible = false
        detail.lbKind.isVisible = false
        detail.llToc.isVisible = false
        val intro = inflater.inflate(R.layout.view_book_intro, detail.tvIntroContainer, false) as android.widget.TextView
        detail.tvIntroContainer.addView(intro)
        intro.text = result.intro.orEmpty()
        detail.ivCover.load(result.coverUrl.serverCoverUrl(), result.name, result.author)
        var book = initial ?: books.firstOrNull { it.sourceId == result.sourceId && it.bookUrl == result.bookUrl }
        var details: org.json.JSONObject? = null
        var fetch: Job? = null
        var save: Job? = null
        fun readingBook() = book ?: details?.let { resolved ->
            ServerBook(resolved.optString("name", result.name), resolved.optString("author", result.author.orEmpty()),
                "", result.sourceId, result.bookUrl, 0, resolved.optInt("bookType", 8), 0,
                bookKind = resolved.optString("bookKind"))
        }
        detail.tvTocView.setOnClickListener { readingBook()?.let(openDirectory) }
        detail.tvChangeGroup.setOnClickListener { book?.let { actions.memberships(it) } }
        detail.tvChangeSource.setOnClickListener { book?.let { search(it) } }
        val manage = title.menu.add(R.string.server_book_actions).setOnMenuItemClickListener {
            book?.let(actions::bookActions)
            true
        }
        val download = title.menu.add(R.string.server_downloads).setOnMenuItemClickListener {
            book?.let(offline)
            true
        }
        fun update() {
            detail.tvShelf.setText(if (book == null) R.string.server_add_book else R.string.server_remove_book)
            detail.tvGroup.text = book?.groupNames.orEmpty().joinToString(" · ")
            detail.tvChangeGroup.isVisible = book != null
            detail.tvChangeSource.isVisible = book != null && book?.bookKind != "local"
            detail.llToc.isVisible = readingBook() != null
            detail.tvToc.text = book?.totalChapters?.takeIf { it > 0 }?.let { activity.getString(R.string.toc_s, it.toString()) }
            manage.isVisible = book != null
            download.isVisible = book != null
            detail.tvShelf.isEnabled = book != null || details != null
            detail.tvRead.isEnabled = book != null || details != null
        }
        fun safely(block: suspend () -> Unit): Job = activity.lifecycleScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Toast.makeText(activity, e.message ?: activity.getString(R.string.server_request_failed), Toast.LENGTH_LONG).show()
            }
        }
        detail.tvShelf.setOnClickListener {
            if (save?.isActive == true) return@setOnClickListener
            val current = book
            if (current == null) {
                val resolved = details ?: return@setOnClickListener
                save = safely { book = client.addBook(connection, result, resolved); update(); refreshShelf() }
            } else AlertDialog.Builder(activity).setTitle(current.name).setMessage(R.string.server_remove_book)
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok) { _, _ ->
                    if (save?.isActive != true) save = safely { client.removeBook(connection, current); book = null; update(); refreshShelf() }
                }.show()
        }
        detail.tvRead.setOnClickListener {
            if (save?.isActive == true) return@setOnClickListener
            readingBook()?.let(openBook)
        }
        update()
        showResults(detail.root) { fetch?.cancel(); save?.cancel() }
        fetch = safely {
            val response = client.details(connection, result, initial?.shelfId ?: book?.shelfId)
            details = response
            detail.tvName.text = response.optString("name", result.name)
            detail.tvAuthor.text = activity.getString(R.string.author_show, response.optString("author", result.author.orEmpty()))
            intro.text = response.optString("intro", result.intro.orEmpty())
            detail.ivCover.load(response.optString("coverUrl", result.coverUrl.orEmpty()).serverCoverUrl(), detail.tvName.text.toString(), result.author)
            update()
        }
    }
}

/** Only plain HTTP(S) URLs reach the original cover loader. */
internal fun String?.serverCoverUrl(): String? = this
    ?.takeUnless { it.contains("{{") || it.contains('<') || it.contains(",{") || it.contains("@js:", ignoreCase = true) }
    ?.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }?.toString()
