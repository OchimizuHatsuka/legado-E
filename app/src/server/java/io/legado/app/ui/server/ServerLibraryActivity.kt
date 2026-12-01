package io.legado.app.ui.server

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import io.legado.app.BuildConfig
import io.legado.app.R
import io.legado.app.model.EXTRA_REMOTE_NOVEL
import io.legado.app.model.ReadBook
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.receiver.NetworkChangedListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.IOException

class ServerLibraryActivity : ComponentActivity() {
    private val store by lazy { ServerConnectionStore(this) }
    private val cache by lazy { ServerReadingStorage.get(this) }
    private val client = ServerLibraryClient()
    private val network by lazy { NetworkChangedListener(this) }
    private var pairedConnection: ServerConnection? = null
    private var download: Job? = null
    private var conflictDialog: AlertDialog? = null
    private var selectedGroup: Long? = null
    private var refreshShelf: Button? = null
    private lateinit var screen: LinearLayout
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        screen = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val padding = (16 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(screen) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left + padding, bars.top + padding, bars.right + padding, bars.bottom + padding)
            insets
        }
        setContentView(ScrollView(this).apply { addView(screen) })
        reset()
        network.onNetworkChanged = { lifecycleScope.launch { pairedConnection?.let { uploadPending(it, false) } } }
        network.register()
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

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch { pairedConnection?.let { uploadPending(it, true) } }
    }

    override fun onRestart() {
        super.onRestart()
        refreshShelf?.takeIf { it.isEnabled }?.performClick()
    }

    override fun onDestroy() {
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
        refreshShelf = null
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
        pairedConnection = paired
        reset()
        screen.addView(TextView(this).apply { text = paired.url })
        val refresh = Button(this).apply { setText(R.string.server_refresh) }
        refreshShelf = refresh
        val disconnect = Button(this).apply { setText(R.string.server_disconnect) }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val actions = ServerLibraryActions(this, lifecycleScope, client, paired, { showBookshelf(paired) }) { book, mark ->
            runRequest(emptyList()) { openBook(paired, book, mark) }
        }
        val tools = LinearLayout(this)
        fun tool(title: Int, action: () -> Unit) = Button(this).apply {
            setText(title); setOnClickListener { action() }
            tools.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
        }
        tool(R.string.server_search) { actions.search() }
        tool(R.string.server_discover) { actions.discovery() }
        tool(R.string.server_bookmarks) { actions.bookmarkOverview() }
        tool(R.string.server_groups) { actions.manageGroups() }
        screen.addView(tools)
        val filter = Button(this).apply { setText(R.string.server_group_filter) }
        screen.addView(filter)
        screen.addView(refresh)
        screen.addView(disconnect)
        screen.addView(list)
        refresh.setOnClickListener {
            runRequest(listOf(refresh, disconnect)) {
                val books = try {
                    client.bookshelf(paired).also { cache.saveShelf(paired, it) }
                } catch (error: IOException) {
                    if (error is ServerClientException && error.status?.let { it in 400..499 } != false) throw error
                    val saved = cache.shelf(paired) ?: throw error
                    status.setText(R.string.server_offline_shelf)
                    saved
                }
                list.removeAllViews()
                val groups = try { client.groups(paired).also { cache.saveGroups(paired, it) } } catch (_: IOException) { cache.groups(paired) }
                val hidden = groups.filter { it.hidden }.map { it.id }.toSet()
                if (selectedGroup != null && groups.none { it.id == selectedGroup && !it.hidden }) selectedGroup = null
                filter.text = groups.find { it.id == selectedGroup }?.name ?: getString(R.string.server_group_filter)
                filter.setOnClickListener {
                    val visibleGroups = groups.filterNot { it.hidden }
                    val options = listOf(getString(R.string.server_group_filter)) + visibleGroups.map { it.name }
                    AlertDialog.Builder(this@ServerLibraryActivity).setTitle(R.string.server_groups).setItems(options.toTypedArray()) { _, index ->
                        selectedGroup = visibleGroups.getOrNull(index - 1)?.id
                        showBookshelf(paired)
                    }.show()
                }
                val displayed = books.filter { book -> book.groupIds.none { it in hidden } && (selectedGroup == null || selectedGroup in book.groupIds) }
                if (displayed.isEmpty()) status.setText(R.string.server_empty_bookshelf)
                for (book in displayed) {
                    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    val read = Button(this).apply {
                        text = if (book.author.isBlank()) book.name else "${book.name} · ${book.author}"
                        isAllCaps = false
                        textSize = 18f
                        setOnClickListener {
                            if (book.shelfId.isBlank()) {
                                status.setText(R.string.server_unsupported)
                            } else if (book.bookType and ServerLibraryClient.MEDIA_TYPES != 0) {
                                status.setText(R.string.server_only_novels)
                            } else {
                                val controls = listOf(refresh, disconnect) + (0 until list.childCount).map(list::getChildAt)
                                runRequest(controls) {
                                    openBook(paired, book)
                                }
                            }
                        }
                    }
                    row.addView(Button(this).apply {
                        setText(R.string.server_book_actions)
                        setOnClickListener { actions.bookActions(book) }
                    })
                    row.addView(read, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    if (book.shelfId.isNotBlank() && book.bookType and ServerLibraryClient.MEDIA_TYPES == 0) {
                        row.addView(Button(this).apply {
                            setText(R.string.server_downloads)
                            setOnClickListener { offlineActions(paired, book, listOf(refresh, disconnect, read, this)) }
                        })
                    }
                    list.addView(row)
                }
                uploadPending(paired, true)
            }
        }
        disconnect.setOnClickListener {
            store.clear()
            pairedConnection = null
            showPairing()
        }
        refresh.performClick()
    }

    private suspend fun openBook(connection: ServerConnection, book: ServerBook, bookmark: ServerBookmark? = null) {
        if (book.bookType and ServerLibraryClient.MEDIA_TYPES != 0) throw ServerClientException(R.string.server_only_novels)
        val toc = openToc(connection, book)
        val session = ServerNovel(client, connection, book, cache, toc, cache.pending(connection, book.shelfId), bookmark)
        ReadBook.remoteNovel = session
        startActivity(Intent(this, ReadBookActivity::class.java).putExtra(EXTRA_REMOTE_NOVEL, true).putExtra("bookUrl", session.book.bookUrl))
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
        AlertDialog.Builder(this).setTitle(book.name).setItems(arrayOf(
            getString(R.string.server_download_3), getString(R.string.server_download_10), getString(R.string.server_clear_download),
        )) { _, choice ->
            if (choice == 2) {
                if (download?.isActive != true) runRequest(controls) {
                    cache.clearDownload(connection, book)
                    status.setText(R.string.server_download_cleared)
                }
                return@setItems
            }
            if (download?.isActive == true) return@setItems
            val cancel = Button(this).apply { setText(R.string.server_cancel_download) }
            screen.addView(cancel, 2)
            controls.forEach { it.isEnabled = false }
            cancel.setOnClickListener { download?.cancel() }
            download = lifecycleScope.launch {
                try {
                    val toc = openToc(connection, book, requireNetwork = true)
                    val current = (toc.state.progress?.chapterIndex ?: book.chapterIndex).coerceIn(toc.chapters.indices)
                    val chapters = toc.chapters.drop(current).take(if (choice == 0) 3 else 10)
                    status.text = getString(R.string.server_download_status, 0, chapters.size)
                    ServerNovel.download(client, connection, book, cache, chapters) { count ->
                        status.text = getString(R.string.server_download_status, count, chapters.size)
                    }
                } catch (error: CancellationException) {
                    status.setText(R.string.server_download_cancelled)
                    throw error
                } catch (error: IOException) {
                    status.text = error.message ?: getString(R.string.server_request_failed)
                } finally {
                    screen.removeView(cancel)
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

    private fun runRequest(controls: List<View>, action: suspend () -> Unit) {
        val message = status
        controls.forEach { it.isEnabled = false }
        message.setText(R.string.server_working)
        lifecycleScope.launch {
            try {
                message.text = ""
                action()
            } catch (error: ServerClientException) {
                message.setText(error.messageId)
            } catch (_: JSONException) {
                message.setText(R.string.server_invalid_response)
            } catch (_: IOException) {
                message.setText(R.string.server_request_failed)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                message.setText(R.string.server_request_failed)
            } finally {
                controls.forEach { it.isEnabled = true }
            }
        }
    }
}
