package io.legado.app.ui.server

import android.view.MenuItem
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.widget.SearchView
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.R
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.SearchKeyword
import io.legado.app.data.appDb
import io.legado.app.data.entities.SearchBook
import io.legado.app.databinding.ActivityBookSearchBinding
import io.legado.app.databinding.ActivityExploreShowBinding
import io.legado.app.databinding.ViewLoadMoreBinding
import io.legado.app.lib.theme.primaryTextColor
import io.legado.app.ui.book.explore.ExploreShowAdapter
import io.legado.app.ui.book.search.BookAdapter
import io.legado.app.ui.book.search.HistoryKeyAdapter
import io.legado.app.ui.book.search.SearchScope
import io.legado.app.ui.book.search.SearchScopeDialog
import io.legado.app.ui.main.RemoteCategory
import io.legado.app.ui.main.RemoteExplore
import io.legado.app.ui.widget.recycler.LoadMoreView
import io.legado.app.ui.widget.recycler.VerticalDivider
import io.legado.app.ui.widget.number.NumberPickerDialog
import io.legado.app.utils.applyTint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.appcompat.app.AppCompatActivity
import com.google.android.flexbox.FlexboxLayoutManager

internal class ServerBrowseResults(
    private val activity: AppCompatActivity,
    private val scope: CoroutineScope,
    private val client: ServerLibraryClient,
    private val connection: ServerConnection,
    private val inShelf: (String, String) -> Boolean,
    private val preview: (ServerSearchResult, ServerBook?) -> Unit,
    private val showResults: (View, () -> Unit) -> Unit,
    private val closeResults: () -> Unit,
    private val suggestions: () -> List<Book>,
    private val openSuggestion: (Book) -> Unit,
    private val manageSources: () -> Unit,
) : RemoteExplore {
    private val context = activity
    private val inflater = activity.layoutInflater
    private var activeResults: BookRows? = null
    private var scopeSelection: ((SearchScope) -> Unit)? = null

    fun changeScope(selection: SearchScope) { scopeSelection?.invoke(selection) }

    override suspend fun sources() = client.discoverySources(connection).map { source ->
        BookSourcePart(bookSourceUrl = source.id, bookSourceName = source.name, bookSourceGroup = source.group, hasExploreUrl = true)
    }

    override suspend fun categories(source: String) = client.discovery(connection, source)
    override suspend fun action(source: String, category: RemoteCategory, value: String) = client.discoveryAction(connection, source, category, value)
    override fun search(source: String) = searchBooks(null, source)

    override fun open(source: String, category: RemoteCategory) {
        val url = category.url ?: return
        val list = ActivityExploreShowBinding.inflate(inflater)
        val footer = LoadMoreView(context)
        val books = BookRows()
        list.titleBar.useActivityActionBar = false
        list.titleBar.title = category.displayLabel ?: category.title
        list.titleBar.toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        list.titleBar.setNavigationOnClickListener { closeResults() }
        attachRows(list.recyclerView, books, footer)
        var page = 1
        var job: Job? = null
        var exhausted = false
        var canAutoLoad = false
        var currentPage = 1
        val pageMenu = list.titleBar.menu.add(context.getString(R.string.menu_page, 1)).apply {
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        fun loadNext() {
            if (exhausted || job?.isActive == true) return
            footer.hasMore()
            job = scope.launch {
                try {
                    val next = client.discoverBooks(connection, source, url, page)
                    if (!books.append(next)) {
                        exhausted = true
                        footer.noMore(if (books.count == 0) context.getString(R.string.empty) else null)
                    } else {
                        currentPage = page
                        pageMenu.title = context.getString(R.string.menu_page, currentPage)
                        page++
                        footer.noMore(context.getString(R.string.server_next_results))
                        canAutoLoad = true
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    canAutoLoad = false
                    footer.error(e.message ?: context.getString(R.string.server_request_failed))
                }
            }
        }
        pageMenu.setOnMenuItemClickListener {
            NumberPickerDialog(context).setTitle(context.getString(R.string.change_page))
                .setMinValue(1).setMaxValue(999).setValue(currentPage).show { selected ->
                    if (currentPage == selected && books.count > 0) return@show
                    job?.cancel()
                    job = null
                    exhausted = false
                    canAutoLoad = false
                    page = selected
                    currentPage = selected
                    pageMenu.title = context.getString(R.string.menu_page, currentPage)
                    books.clear()
                    list.recyclerView.scrollToPosition(0)
                    loadNext()
                }
            true
        }
        footer.setOnClickListener { loadNext() }
        list.recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0 && !recyclerView.canScrollVertically(1) && canAutoLoad) loadNext()
            }
        })
        showResults(list.root) { job?.cancel(); activeResults = null }
        activeResults = books
        loadNext()
    }

    fun searchBooks(switching: ServerBook?, source: String? = null) {
        val page = ActivityBookSearchBinding.inflate(inflater)
        val field = page.titleBar.findViewById<SearchView>(R.id.search_view)
        val books = BookRows(switching)
        val footer = LoadMoreView(context)
        var request: Job? = null
        var historyJob: Job? = null
        var revision = 0
        var searchScope = if (source == null) SearchScope("") else SearchScope(BookSourcePart(bookSourceUrl = source, bookSourceName = source))
        page.titleBar.useActivityActionBar = false
        page.titleBar.toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        page.titleBar.setNavigationOnClickListener { closeResults() }
        page.recyclerView.layoutManager = LinearLayoutManager(context)
        attachRows(page.recyclerView, books, footer)
        footer.isVisible = false
        val history = HistoryKeyAdapter(activity, object : HistoryKeyAdapter.CallBack {
            override fun searchHistory(key: String) { field.setQuery(key, true) }
            override fun deleteHistory(searchKeyword: SearchKeyword) {
                scope.launch(Dispatchers.IO) { appDb.searchKeywordDao.delete(searchKeyword) }
            }
        })
        val shelfSuggestions = BookAdapter(context, object : BookAdapter.CallBack {
            override fun showBookInfo(book: Book) { openSuggestion(book) }
        })
        page.rvHistoryKey.layoutManager = FlexboxLayoutManager(context)
        page.rvHistoryKey.adapter = history
        page.rvBookshelfSearch.layoutManager = FlexboxLayoutManager(context)
        page.rvBookshelfSearch.adapter = shelfSuggestions
        fun inputHelp(value: String) {
            val term = value.trim()
            val matches = if (term.isEmpty()) emptyList() else suggestions().filter { it.name.contains(term, true) || it.author.contains(term, true) }
            page.tvBookShow.isVisible = matches.isNotEmpty()
            page.rvBookshelfSearch.isVisible = matches.isNotEmpty()
            shelfSuggestions.setItems(matches)
            historyJob?.cancel()
            historyJob = scope.launch {
                val dao = appDb.searchKeywordDao
                (if (term.isEmpty()) dao.flowByTime() else dao.flowSearch(term)).flowOn(Dispatchers.IO).collect { keys ->
                    history.setItems(keys)
                    page.tvClearHistory.isVisible = keys.isNotEmpty()
                }
            }
        }
        page.tvClearHistory.setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(context).setMessage(R.string.sure_clear_search_history)
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok) { _, _ ->
                    scope.launch(Dispatchers.IO) { appDb.searchKeywordDao.deleteAll() }
                }.show()
        }
        fun endSearch() {
            page.fbStartStop.isVisible = false
            page.refreshProgressBar.isAutoLoading = false
            page.refreshProgressBar.clean()
        }
        fun submit(value: String) {
            val query = value.trim()
            if (query.isEmpty()) return
            val expected = ++revision
            request?.cancel()
            context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(field.windowToken, 0)
            field.clearFocus()
            page.llInputHelp.isVisible = false
            books.clear()
            footer.isVisible = true
            footer.hasMore()
            page.fbStartStop.isVisible = true
            page.refreshProgressBar.isAutoLoading = true
            request = scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val dao = appDb.searchKeywordDao
                        val known = dao.get(query)
                        if (known == null) dao.insert(SearchKeyword(query, 1)) else {
                            known.usage++
                            known.lastUseTime = System.currentTimeMillis()
                            dao.update(known)
                        }
                    }
                    val selected = searchScope
                    val ids = if (selected.isSource()) listOf(selected.toString().substringAfter("::")) else emptyList()
                    val groups = if (selected.isSource()) emptyList() else selected.displayNames
                    client.search(connection, query, ids, groups).collect { event ->
                        books.append(event.items)
                        if (event.total > 0) {
                            page.refreshProgressBar.isAutoLoading = false
                            page.refreshProgressBar.maxProgress = event.total
                            page.refreshProgressBar.setDurProgress(event.completed)
                        }
                    }
                    footer.noMore(context.getString(R.string.server_result_count, books.count))
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { footer.error(e.message ?: context.getString(R.string.server_request_failed)) }
                finally { if (revision == expected) endSearch() }
            }
        }
        page.fbStartStop.setOnClickListener {
            revision++
            request?.cancel()
            endSearch()
            footer.noMore(context.getString(R.string.server_result_count, books.count))
        }
        field.queryHint = context.getString(if (switching == null) R.string.search else R.string.server_switch_source)
        field.applyTint(context.primaryTextColor)
        field.isSubmitButtonEnabled = true
        field.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextChange(newText: String?): Boolean {
                if (field.hasFocus() || newText.isNullOrBlank()) {
                    page.llInputHelp.isVisible = true
                    inputHelp(newText.orEmpty())
                }
                return false
            }
            override fun onQueryTextSubmit(query: String?): Boolean {
                submit(query.orEmpty())
                return true
            }
        })
        field.setOnQueryTextFocusChangeListener { _, focused ->
            if (focused) {
                page.llInputHelp.isVisible = true
                inputHelp(field.query.toString())
            }
        }
        page.titleBar.toolbar.inflateMenu(R.menu.book_search)
        page.titleBar.menu.findItem(R.id.menu_precision_search)?.isVisible = false
        page.titleBar.menu.findItem(R.id.menu_log)?.isVisible = false
        page.titleBar.menu.findItem(R.id.menu_source_manage)?.setOnMenuItemClickListener { manageSources(); true }
        page.titleBar.menu.findItem(R.id.menu_search_scope)?.setOnMenuItemClickListener {
            SearchScopeDialog().show(context.supportFragmentManager, "server_search_scope")
            true
        }
        showResults(page.root) {
            revision++
            request?.cancel()
            historyJob?.cancel()
            field.clearFocus()
            scopeSelection = null
            activeResults = null
        }
        activeResults = books
        scopeSelection = { selection ->
            searchScope = selection
            field.queryHint = selection.display
            if (field.query.isNotBlank()) submit(field.query.toString())
        }
        page.llInputHelp.isVisible = true
        inputHelp("")
        if (switching != null) field.setQuery(switching.name, true)
        else field.post {
            if (page.root.isShown) {
                field.isIconified = false
                field.findViewById<View>(androidx.appcompat.R.id.search_src_text)?.let { editor ->
                    editor.requestFocus()
                    context.getSystemService(InputMethodManager::class.java)?.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
    }

    private fun attachRows(recycler: RecyclerView, books: BookRows, footer: LoadMoreView) {
        recycler.addItemDecoration(VerticalDivider(context))
        recycler.adapter = books.adapter
        books.adapter.addFooterView {
            footer.layoutParams = RecyclerView.LayoutParams(-1, -2)
            ViewLoadMoreBinding.bind(footer)
        }
    }

    fun updateShelfBadges() {
        activeResults?.let { it.adapter.notifyItemRangeChanged(0, it.count, bundleOf("isInBookshelf" to true)) }
    }

    private inner class BookRows(private val switching: ServerBook? = null) : ExploreShowAdapter.CallBack {
        private val items = linkedMapOf<Pair<String, String>, ServerSearchResult>()
        private var rows = emptyList<ServerSearchResult>()
        val adapter = ExploreShowAdapter(context, this)
        val count get() = rows.size

        private fun item(book: SearchBook) = book.bookUrl.toIntOrNull()?.let(rows::getOrNull)
        override fun isInBookshelf(book: SearchBook) = item(book)?.let { inShelf(it.sourceId, it.bookUrl) } == true
        override fun showBookInfo(book: SearchBook) { item(book)?.let { preview(it, switching) } }

        fun append(results: List<ServerSearchResult>): Boolean {
            val previousSize = items.size
            for (item in results) {
                if (switching?.sourceId == item.sourceId && switching.bookUrl == item.bookUrl) continue
                items.putIfAbsent(item.sourceId to item.bookUrl, item)
            }
            if (previousSize == items.size) return false
            rows = items.values.toList()
            adapter.setItems(rows.mapIndexed { index, item ->
                SearchBook(bookUrl = index.toString(), origin = "", name = item.name, author = item.author.orEmpty(),
                    coverUrl = item.coverUrl.serverCoverUrl(), intro = item.intro, latestChapterTitle = item.latestChapterTitle)
            })
            return true
        }

        fun clear() {
            rows = emptyList()
            items.clear()
            adapter.clearItems()
        }
    }
}
