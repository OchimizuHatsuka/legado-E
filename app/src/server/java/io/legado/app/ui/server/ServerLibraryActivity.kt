package io.legado.app.ui.server

import android.content.Intent
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.viewbinding.ViewBinding
import io.legado.app.BuildConfig
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.model.EXTRA_REMOTE_NOVEL
import io.legado.app.model.ReadBook
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.receiver.NetworkChangedListener
import io.legado.app.ui.main.RemoteLibraryHost
import io.legado.app.ui.book.search.SearchScope
import io.legado.app.ui.book.search.SearchScopeDialog
import io.legado.app.ui.book.toc.RemoteMediaTocResult
import io.legado.app.ui.main.RemoteExplore
import io.legado.app.ui.main.RemoteProfile
import io.legado.app.ui.main.RemoteShelf
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.IOException

class ServerLibraryActivity : BaseActivity<ViewBinding>(), RemoteLibraryHost, SearchScopeDialog.Callback {
    private val container by lazy { FrameLayout(this) }
    override val binding = ViewBinding { container }
    private val store by lazy { ServerConnectionStore(this) }
    private val cache by lazy { ServerReadingStorage.get(this) }
    private val client = ServerLibraryClient()
    private val network by lazy { NetworkChangedListener(this) }
    private var pairedConnection: ServerConnection? = null
    private var download: Job? = null
    private var openingBook: Job? = null
    private var conflictDialog: AlertDialog? = null
    private var home: ServerHomeView? = null
    override val remoteShelf: RemoteShelf? get() = home
    override val remoteExplore: RemoteExplore? get() = home?.browse
    override val remoteProfile: RemoteProfile? get() = home
    override val isRemoteSearchScope = true
    override fun onSearchScopeOk(searchScope: SearchScope) { home?.browse?.changeScope(searchScope) }
    override suspend fun remoteSearchSources(): List<io.legado.app.data.entities.BookSourcePart> =
        pairedConnection?.let { client.searchSources(it) }.orEmpty()
    private var restoredTab: Int? = null
    private lateinit var screen: LinearLayout
    private lateinit var pairingView: ScrollView
    private lateinit var status: TextView
    private var directoryBook: ServerBook? = null
    private val sourceManager = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            home?.refreshDiscovery()
            result.data?.getStringExtra("serverSource")?.let { home?.browse?.search(it) }
        }
    }
    private val directory = registerForActivityResult(RemoteMediaTocResult()) { chapter ->
        val selected = directoryBook
        directoryBook = null
        val paired = pairedConnection
        if (chapter != null && selected != null && paired != null) requestOpen(paired, selected, chapter = chapter)
    }
    private val localUpload = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val paired = pairedConnection
        if (uri != null && paired != null) runRequest(emptyList()) {
            val filename = withContext(Dispatchers.IO) {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }
            if (filename?.substringAfterLast('.')?.lowercase() !in setOf("txt", "epub")) throw ServerClientException(R.string.server_local_format)
            client.uploadLocalBook(paired, contentResolver, uri, requireNotNull(filename))
            home?.showMessage(getString(R.string.server_local_uploaded))
            home?.refreshShelf()
        }
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        screen = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val padding = (16 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(screen) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left + padding, bars.top + padding, bars.right + padding, bars.bottom + padding)
            insets
        }
        pairingView = ScrollView(this).apply { addView(screen) }
        showView(pairingView)
        onBackPressedDispatcher.addCallback(this) {
            if (home?.back() != true) finish()
        }
        reset()
        network.onNetworkChanged = { lifecycleScope.launch { pairedConnection?.let { uploadPending(it, false) } } }
        network.register()
        if (savedInstanceState?.containsKey(SELECTED_TAB) == true) {
            directoryBook = savedInstanceState.getString(DIRECTORY_BOOK)?.let { GSON.fromJson(it, ServerBook::class.java) }
            restoredTab = savedInstanceState.getInt(SELECTED_TAB)
            // Restore the pager container before the FragmentManager starts its saved views.
            val connection = runCatching { runBlocking(Dispatchers.IO) { store.read() } }.getOrNull()
            if (connection != null) {
                showBookshelf(connection)
                return
            }
            supportFragmentManager.beginTransaction().also { transaction ->
                supportFragmentManager.fragments.forEach(transaction::remove)
            }.commitNowAllowingStateLoss()
        }
        lifecycleScope.launch {
            val connection = try {
                withContext(Dispatchers.IO) { store.read() }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                store.clear()
                showPairing(R.string.server_revoked)
                return@launch
            }
            connection?.let(::showBookshelf) ?: showPairing()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        home?.tab()?.let { outState.putInt(SELECTED_TAB, it) }
        directoryBook?.let { outState.putString(DIRECTORY_BOOK, GSON.toJson(it)) }
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch { pairedConnection?.let { uploadPending(it, true) } }
    }

    override fun onRestart() {
        super.onRestart()
        home?.refreshShelf()
    }

    override fun onDestroy() {
        home?.dispose(removePages = false)
        network.unRegister()
        super.onDestroy()
    }

    private fun reset() {
        screen.removeAllViews()
        screen.addView(TextView(this).apply { setText(R.string.server_app_name); textSize = 24f })
        status = TextView(this).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        screen.addView(status)
    }

    private fun showPairing(initialMessage: Int? = null) {
        home?.dispose()
        home = null
        showView(pairingView)
        reset()
        initialMessage?.let(status::setText)
        screen.addView(TextView(this).apply { setText(R.string.server_pairing_hint) })
        val address = EditText(this).apply {
            setHint(R.string.server_address)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        val code = EditText(this).apply {
            setHint(R.string.server_pairing_code)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine(true)
        }
        val allowHttp = CheckBox(this).apply { setText(R.string.server_allow_http) }
        val pair = Button(this).apply { setText(R.string.server_pair) }
        screen.addView(address)
        screen.addView(code)
        if (BuildConfig.DEBUG) screen.addView(allowHttp)
        screen.addView(pair)
        pair.setOnClickListener {
            runRequest(listOf(address, code, allowHttp, pair)) {
                val paired = client.pair(address.text.toString(), code.text.toString().trim(), allowHttp.isChecked)
                withContext(Dispatchers.IO) { store.save(paired) }
                showBookshelf(paired)
            }
        }
    }

    private fun showBookshelf(paired: ServerConnection) {
        if (pairedConnection === paired && home != null) {
            home?.refreshShelf()
            return
        }
        pairedConnection = paired
        val actions = ServerLibraryActions(this, lifecycleScope, client, paired, changed = { showBookshelf(paired) },
            switchSearch = { home?.search(it) }, read = { book, mark -> requestOpen(paired, book, mark) })
        val view = ServerHomeView(this, paired, client, cache, actions,
            openBook = { book -> requestOpen(paired, book) },
            openDirectory = { book -> requestDirectory(paired, book) },
            sourceManager = { sourceManager.launch(Intent(this, ServerSourceManagerActivity::class.java)) },
            offline = { book -> offlineActions(paired, book, emptyList()) },
            sync = { uploadPending(paired, true) },
            upload = { localUpload.launch(arrayOf("*/*")) },
            cancelDownload = { download?.cancel() },
            unpair = {
                download?.cancel()
                store.clear()
                pairedConnection = null
                showPairing()
            })
        home = view
        showView(view.root)
        view.attachPages(restoredTab)
        restoredTab = null
        view.refreshShelf()
    }

    private fun showView(view: View) {
        container.removeAllViews()
        container.addView(view, FrameLayout.LayoutParams(-1, -1))
    }

    private suspend fun openBook(connection: ServerConnection, book: ServerBook, bookmark: ServerBookmark? = null, chapter: Int? = null) {
        if (book.shelfId.isBlank()) {
            if (book.isManga || book.playbackMedium != null || book.bookType and ServerLibraryClient.MEDIA_TYPES != 0) {
                throw ServerClientException(R.string.server_media_preview_requires_shelf)
            }
            val chapters = client.chapters(connection, book, interactive = true)
            val state = ServerNovelState("", book.sourceId, book.bookUrl, 0, 0, null)
            launchNovel(ServerNovel(client, connection, book, cache, ServerToc(chapters, state), null, explicitChapter = chapter))
            return
        }
        if (book.playbackMedium != null) {
            startActivity(Intent(this, ServerPlaybackActivity::class.java).putExtra(ServerMangaActivity.BOOK, GSON.toJson(book))
                .putExtra(SERVER_OPEN_CHAPTER, chapter ?: -1))
            return
        }
        if (book.isManga) {
            startActivity(Intent(this, ServerMangaActivity::class.java).putExtra(ServerMangaActivity.BOOK, GSON.toJson(book))
                .putExtra(SERVER_OPEN_CHAPTER, chapter ?: -1))
            return
        }
        if (book.bookType and ServerLibraryClient.MEDIA_TYPES != 0) throw ServerClientException(R.string.server_only_novels)
        val toc = openToc(connection, book)
        launchNovel(ServerNovel(client, connection, book, cache, toc, cache.pending(connection, book.shelfId), bookmark, chapter))
    }

    private fun launchNovel(session: ServerNovel) {
        ReadBook.remoteNovel = session
        startActivity(Intent(this, ReadBookActivity::class.java).putExtra(EXTRA_REMOTE_NOVEL, true).putExtra("bookUrl", session.book.bookUrl))
    }

    private fun requestOpen(connection: ServerConnection, book: ServerBook, bookmark: ServerBookmark? = null, chapter: Int? = null) {
        if (openingBook?.isActive != true) openingBook = runRequest(emptyList()) { openBook(connection, book, bookmark, chapter) }
    }

    private fun requestDirectory(connection: ServerConnection, book: ServerBook) {
        if (openingBook?.isActive == true || directoryBook != null) return
        openingBook = runRequest(emptyList()) {
            val chapters = try { client.chapters(connection, book, interactive = true, manga = book.isManga, playback = book.playbackMedium != null) }
            catch (error: IOException) {
                if (book.shelfId.isBlank() || error is ServerClientException) throw error
                cache.toc(connection, book)?.chapters ?: throw error
            }
            directoryBook = book
            directory.launch(book.directory(connection, chapters, book.chapterIndex))
        }
    }

    private suspend fun openToc(connection: ServerConnection, book: ServerBook, requireNetwork: Boolean = false): ServerToc {
        try {
            val result = ServerProgressQueue.flush(client, cache, connection, book.shelfId)
            val state = result?.state ?: client.progress(connection, book)
            if (state.sourceId != book.sourceId || state.bookUrl != book.bookUrl || state.sourceVersion != book.sourceVersion) {
                throw ServerClientException(R.string.server_book_changed)
            }
            return ServerToc(client.chapters(connection, book, interactive = !requireNetwork), state).also { cache.saveToc(connection, book, it) }
        } catch (error: IOException) {
            if (requireNetwork || error is ServerClientException && error.status?.let { it in 400..499 } != false) throw error
            return cache.toc(connection, book) ?: throw ServerClientException(R.string.server_not_downloaded)
        }
    }

    private fun offlineActions(connection: ServerConnection, book: ServerBook, controls: List<View>) {
        val homeView = home ?: return
        val media = book.isManga || book.playbackMedium != null
        val options = if (media) arrayOf(getString(R.string.server_clear_media_download)) else arrayOf(
            getString(R.string.server_download_3), getString(R.string.server_download_10), getString(R.string.server_clear_download),
        )
        AlertDialog.Builder(this).setTitle(book.name).setItems(options) { _, choice ->
            if (media || choice == 2) {
                if (download?.isActive != true) runRequest(controls) {
                    cache.clearDownload(connection, book)
                    homeView.showMessage(getString(R.string.server_download_cleared))
                }
                return@setItems
            }
            if (download?.isActive == true) return@setItems
            homeView.setDownloading(true)
            controls.forEach { it.isEnabled = false }
            download = lifecycleScope.launch {
                try {
                    val toc = openToc(connection, book, requireNetwork = true)
                    val current = (toc.state.progress?.chapterIndex ?: book.chapterIndex).coerceIn(toc.chapters.indices)
                    val chapters = toc.chapters.drop(current).take(if (choice == 0) 3 else 10)
                    homeView.showMessage(getString(R.string.server_download_status, 0, chapters.size))
                    ServerNovel.download(client, connection, book, cache, chapters) { count ->
                        homeView.showMessage(getString(R.string.server_download_status, count, chapters.size))
                    }
                } catch (error: CancellationException) {
                    homeView.showMessage(getString(R.string.server_download_cancelled))
                    throw error
                } catch (error: IOException) {
                    homeView.showMessage(error.message ?: getString(R.string.server_request_failed))
                } finally {
                    homeView.setDownloading(false)
                    controls.forEach { it.isEnabled = true }
                }
            }
        }.show()
    }

    private suspend fun uploadPending(connection: ServerConnection, showConflict: Boolean) {
        try {
            val active = ReadBook.remoteNovel as? ServerNovel
            active?.syncProgress()
            for (id in cache.pendingIds(connection)) {
                val response = ServerProgressQueue.flush(client, cache, connection, id) ?: continue
                if (showConflict && !response.applied && conflictDialog?.isShowing != true) {
                    val queue = cache.pending(connection, id) ?: continue
                    val local = queue.tail ?: queue.head
                    val server = response.state
                    val builder = AlertDialog.Builder(this).setTitle(R.string.server_progress_conflict)
                        .setMessage(getString(R.string.server_conflict_positions, local.chapterTitle, server.progress?.chapterTitle ?: "—"))
                        .setNegativeButton(R.string.server_use_server_progress) { _, _ ->
                            lifecycleScope.launch { cache.amend(connection, id) { null }; showBookshelf(connection) }
                        }.setNeutralButton(android.R.string.cancel, null)
                    if (local.sourceVersion == server.sourceVersion && local.sourceId == server.sourceId && local.bookUrl == server.bookUrl) {
                        builder.setPositiveButton(R.string.server_keep_local_progress) { _, _ ->
                            lifecycleScope.launch {
                                cache.amend(connection, id) { NovelQueue(local.copy(expectedVersion = server.version,
                                    expectedLegacyAt = server.progress?.takeIf { server.version == 0L }?.updatedAt)) }
                                showBookshelf(connection)
                            }
                        }
                    }
                    conflictDialog = builder.show()
                    break
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: IOException) {
            // Keep the queued writes for the next network or foreground event.
        }
    }

    private fun runRequest(controls: List<View>, action: suspend () -> Unit): Job {
        val pairingStatus = status
        val homeView = home
        fun showMessage(value: String?) {
            if (homeView != null) homeView.showMessage(value) else pairingStatus.text = value.orEmpty()
        }
        controls.forEach { it.isEnabled = false }
        showMessage(getString(R.string.server_working))
        return lifecycleScope.launch {
            try {
                showMessage(null)
                action()
            } catch (error: ServerClientException) {
                showMessage(getString(error.messageId))
            } catch (_: JSONException) {
                showMessage(getString(R.string.server_invalid_response))
            } catch (_: IOException) {
                showMessage(getString(R.string.server_request_failed))
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                showMessage(getString(R.string.server_request_failed))
            } finally {
                controls.forEach { it.isEnabled = true }
            }
        }
    }

    private companion object {
        const val SELECTED_TAB = "server_home_tab"
        const val DIRECTORY_BOOK = "server_directory_book"
    }
}
