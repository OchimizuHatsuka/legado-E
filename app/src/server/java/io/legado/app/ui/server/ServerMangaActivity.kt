package io.legado.app.ui.server

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.R
import io.legado.app.ui.book.toc.RemoteMediaTocResult
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID
import kotlin.math.roundToInt

/** Reads the authenticated server manifest. No source scripts or upstream credentials run on Android. */
class ServerMangaActivity : ComponentActivity() {
    private val directory = registerForActivityResult(RemoteMediaTocResult()) { chapter ->
        if (chapter != null && chapter != chapterIndex) showChapter(chapter)
    }
    private val client = ServerLibraryClient()
    private val storage by lazy { ServerReadingStorage.get(this) }
    private var connection: ServerConnection? = null
    private var book: ServerBook? = null
    private var chapters = emptyList<ServerChapter>()
    private var chapterIndex = 0
    private var loading: Job? = null
    private var delayedSave: Job? = null
    private var download: Job? = null
    private var baseline: ServerNovelState? = null
    private var manifest: ServerMangaManifest? = null
    private var userMoved = false
    private var chapterRequested = false
    private var lastQueued: Pair<String, ServerMangaPosition>? = null
    private var conflictDialog: AlertDialog? = null
    private val saveOrder = Mutex()
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var pages: RecyclerView
    private lateinit var previous: Button
    private lateinit var next: Button
    private lateinit var toc: Button
    private lateinit var retry: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        book = runCatching { GSON.fromJson(intent.getStringExtra(BOOK), ServerBook::class.java) }.getOrNull()
        val item = book ?: return finish()
        if (!item.isManga || item.shelfId.isBlank()) return finish()
        chapterIndex = savedInstanceState?.getInt(CHAPTER) ?: item.chapterIndex
        createLayout()
        title.text = item.name
        previous.setOnClickListener { showChapter(chapterIndex - 1) }
        next.setOnClickListener { showChapter(chapterIndex + 1) }
        toc.setOnClickListener {
            val paired = connection ?: return@setOnClickListener
            if (chapters.isEmpty()) return@setOnClickListener
            directory.launch(item.directory(paired, chapters, chapterIndex))
        }
        retry.setOnClickListener { if (chapters.isEmpty()) loadDirectory() else showChapter(chapterIndex) }
        pages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) userMoved = true
                if (newState == RecyclerView.SCROLL_STATE_IDLE) saveVisible()
            }
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0 && userMoved) {
                    delayedSave?.cancel()
                    delayedSave = lifecycleScope.launch { delay(700); saveVisible() }
                }
            }
        })
        loadDirectory()
    }

    override fun onPause() {
        saveVisible()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(CHAPTER, chapterIndex)
        super.onSaveInstanceState(outState)
    }

    private fun createLayout() {
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        title = TextView(this).apply { textSize = 19f; gravity = Gravity.CENTER; setPadding(8, 6, 8, 6) }
        status = TextView(this).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE; gravity = Gravity.CENTER }
        val nav = LinearLayout(this)
        fun control(label: Int) = Button(this).apply {
            setText(label)
            isEnabled = false
            nav.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        previous = control(R.string.server_manga_previous)
        toc = control(R.string.server_manga_toc)
        next = control(R.string.server_manga_next)
        retry = Button(this).apply { setText(R.string.server_manga_retry); visibility = View.GONE }
        pages = RecyclerView(this).apply { layoutManager = LinearLayoutManager(this@ServerMangaActivity) }
        container.addView(title)
        container.addView(nav)
        container.addView(status)
        container.addView(retry)
        container.addView(Button(this).apply {
            setText(R.string.server_playback_download_chapter)
            setOnClickListener { downloadChapter() }
        })
        container.addView(pages, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(container)
    }

    private fun loadDirectory() {
        val item = book ?: return
        startLoading {
            val credentials = withContext(Dispatchers.IO) { ServerConnectionStore(this@ServerMangaActivity).read() }
                ?: throw ServerClientException(R.string.server_revoked)
            connection = credentials
            val toc = try {
                val current = ServerToc(client.chapters(credentials, item, interactive = true, manga = true), client.progress(credentials, item, manga = true))
                storage.saveToc(credentials, item, current)
                current
            } catch (error: IOException) {
                if (error is ServerClientException) throw error
                storage.toc(credentials, item) ?: throw error
            }
            chapters = toc.chapters
            val state = toc.state
            if (state.sourceId != item.sourceId || state.bookUrl != item.bookUrl || state.sourceVersion != item.sourceVersion) {
                throw ServerClientException(R.string.server_book_changed)
            }
            baseline = state
            val pending = storage.pending(credentials, item.shelfId)
            val local = (pending?.tail ?: pending?.head)?.takeIf { it.manga != null && it.sourceVersion == baseline?.sourceVersion }
            val location = local?.let { ServerPosition(it.chapterUrl, it.chapterIndex, it.chapterTitle, 0.0, null, manga = it.manga) }
                ?: baseline?.progress
            val explicit = intent.getIntExtra(SERVER_OPEN_CHAPTER, -1).takeIf { it in chapters.indices }
            chapterIndex = explicit ?: chapterFor(location)
            renderChapter(item, credentials, location.takeIf { explicit == null })
            if (pending?.conflict != null) showConflict(pending.conflict)
            else if (pending != null) upload(credentials, item)
        }
    }

    private fun showChapter(index: Int) {
        val credentials = connection ?: return
        val item = book ?: return
        if (index !in chapters.indices) return
        saveVisible()
        chapterRequested = chapterRequested || index != chapterIndex
        chapterIndex = index
        manifest = null
        startLoading { renderChapter(item, credentials) }
    }

    private suspend fun renderChapter(item: ServerBook, credentials: ServerConnection, location: ServerPosition? = null) {
        val chapter = chapters[chapterIndex]
        title.text = chapter.title
        val current = try { client.mangaManifest(credentials, item, chapter) }
        catch (error: IOException) {
            if (error is ServerClientException) throw error
            storage.manga(credentials, item, chapter.url) ?: throw error
        }
        manifest = current
        pages.adapter = MangaPages(lifecycleScope, current) { key ->
            storage.readImage(credentials, item, key) ?: client.mangaImage(credentials, key)
        }
        val target = when {
            location?.manga != null -> imageFor(location.manga, current)
            location != null -> ((location.scrollPosition * current.images.size).roundToInt() - 1).coerceIn(current.images.indices)
            else -> 0
        }
        pages.scrollToPosition(target)
        if (chapterRequested) {
            chapterRequested = false
            queuePage(0)
        }
    }

    private fun downloadChapter() {
        val credentials = connection ?: return
        val item = book ?: return
        val chapter = chapters.getOrNull(chapterIndex) ?: return
        val current = manifest ?: return
        if (download?.isActive == true) return
        download = lifecycleScope.launch {
            try {
                var remaining = 200L * 1024 * 1024
                for (image in current.images.distinctBy { it.key }) {
                    val bytes = storage.readImage(credentials, item, image.key) ?: client.mangaImage(credentials, image.key)
                    remaining -= bytes.size
                    if (remaining < 0) throw IOException("Offline chapter exceeds the download limit")
                    storage.saveImage(credentials, item, image.key, bytes)
                }
                storage.saveManga(credentials, item, chapter.url, current)
                if (manifest === current) {
                    status.setText(R.string.server_playback_downloaded)
                    status.visibility = View.VISIBLE
                }
            } catch (error: CancellationException) { throw error }
            catch (_: IOException) {
                status.setText(R.string.server_playback_failed)
                status.visibility = View.VISIBLE
            }
        }
    }

    private fun chapterFor(location: ServerPosition?): Int {
        val exact = chapters.indexOfFirst { it.url == location?.chapterUrl }
        if (exact >= 0) return exact
        val matches = location?.chapterTitle?.let { title -> chapters.indices.filter { chapters[it].title == title }.singleOrNull() }
        return (matches ?: location?.chapterIndex ?: chapterIndex).coerceIn(chapters.indices)
    }

    private fun imageFor(position: ServerMangaPosition, current: ServerMangaManifest): Int {
        if (position.manifestRevision == current.revision) {
            val index = current.images.indexOfFirst { it.index == position.imageIndex && it.key == position.imageKey }
            if (index >= 0) return index
        }
        return current.images.indices.filter { current.images[it].key == position.imageKey }.singleOrNull() ?: 0
    }

    private fun saveVisible() {
        if (!userMoved) return
        val index = (pages.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
        if (index >= 0) queuePage(index)
    }

    private fun queuePage(index: Int) {
        val base = baseline ?: return
        val credentials = connection ?: return
        val item = book ?: return
        val current = manifest ?: return
        val image = current.images.getOrNull(index) ?: return
        val chapter = chapters.getOrNull(chapterIndex) ?: return
        val position = ServerMangaPosition(image.index, image.key, current.revision)
        val fingerprint = chapter.url to position
        if (fingerprint == lastQueued) return
        lastQueued = fingerprint
        userMoved = false
        val write = NovelWrite(base.sourceId, base.bookUrl, base.sourceVersion, base.version, UUID.randomUUID().toString(),
            chapter.url, chapterIndex, chapter.title, null, base.progress?.takeIf { base.version == 0L }?.updatedAt, position)
        ServerProgressQueue.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                saveOrder.withLock {
                    storage.amend(credentials, item.shelfId) { old -> old?.copy(tail = write) ?: NovelQueue(write) }
                }
                upload(credentials, item)
            } catch (error: CancellationException) { throw error }
            catch (_: IOException) { /* The shelf flushes pending writes after reconnect. */ }
            catch (error: Exception) { withContext(Dispatchers.Main) { status.text = error.message; status.visibility = View.VISIBLE } }
        }
    }

    private suspend fun upload(credentials: ServerConnection, item: ServerBook) {
        val result = ServerProgressQueue.flush(client, storage, credentials, item.shelfId) ?: return
        withContext(Dispatchers.Main) {
            if (result.applied) {
                val state = result.state.copy(version = result.acknowledgedVersion ?: result.state.version)
                baseline = state
                storage.saveToc(credentials, item, ServerToc(chapters, state))
            }
            else if (!isFinishing && !isDestroyed) showConflict(result.state)
        }
    }

    private fun showConflict(server: ServerNovelState) {
        val credentials = connection ?: return
        val item = book ?: return
        if (conflictDialog?.isShowing == true) return
        val dialog = AlertDialog.Builder(this).setTitle(R.string.server_progress_conflict)
            .setNegativeButton(R.string.server_use_server_progress) { _, _ ->
                lifecycleScope.launch {
                    storage.amend(credentials, item.shelfId) { null }
                    baseline = server
                    if (server.sourceVersion != item.sourceVersion) finish()
                    else {
                        chapterIndex = chapterFor(server.progress)
                        startLoading { renderChapter(item, credentials, server.progress) }
                    }
                }
            }.setNeutralButton(android.R.string.cancel, null)
        if (server.sourceVersion == item.sourceVersion) {
            dialog.setPositiveButton(R.string.server_keep_local_progress) { _, _ ->
                lifecycleScope.launch {
                    storage.amend(credentials, item.shelfId) { pending -> pending?.let {
                        NovelQueue((it.tail ?: it.head).copy(expectedVersion = server.version,
                            expectedLegacyAt = server.progress?.takeIf { server.version == 0L }?.updatedAt))
                    } }
                    try { upload(credentials, item) } catch (_: IOException) { /* Keep the local queue. */ }
                }
            }
        }
        conflictDialog = dialog.show()
    }

    private fun startLoading(action: suspend () -> Unit) {
        loading?.cancel()
        delayedSave?.cancel()
        manifest = null
        userMoved = false
        pages.adapter = null
        status.visibility = View.VISIBLE
        status.setText(R.string.server_working)
        retry.visibility = View.GONE
        previous.isEnabled = false
        next.isEnabled = false
        toc.isEnabled = false
        loading = lifecycleScope.launch {
            try {
                action()
                status.visibility = View.GONE
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                status.text = error.message ?: getString(R.string.server_request_failed)
                retry.visibility = View.VISIBLE
            }
            previous.isEnabled = chapterIndex > 0 && chapters.isNotEmpty()
            next.isEnabled = chapterIndex + 1 < chapters.size
            toc.isEnabled = chapters.isNotEmpty()
        }
    }

    companion object {
        internal const val BOOK = "server_manga_book"
        private const val CHAPTER = "server_manga_chapter"
    }
}

private class MangaPages(private val scope: CoroutineScope, private val manifest: ServerMangaManifest,
                         private val fetch: suspend (String) -> ByteArray) : RecyclerView.Adapter<MangaPages.Page>() {
    private val attached = mutableSetOf<Page>()

    override fun getItemCount() = manifest.images.size
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Page(parent.context)
    override fun onBindViewHolder(holder: Page, position: Int) {
        attached.add(holder)
        val image = manifest.images[position]
        holder.load(scope, image, position + 1, fetch)
    }
    override fun onViewRecycled(holder: Page) {
        attached.remove(holder)
        holder.recycle()
    }
    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        attached.forEach(Page::recycle)
        attached.clear()
    }

    class Page(context: Context) : RecyclerView.ViewHolder(FrameLayout(context)) {
        private val frame = itemView as FrameLayout
        private val image = ImageView(context).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER }
        private val loading = ProgressBar(context)
        private val retry = Button(context)
        private var job: Job? = null

        init {
            frame.layoutParams = RecyclerView.LayoutParams(-1, -2)
            frame.addView(image, FrameLayout.LayoutParams(-1, -2))
            frame.addView(loading, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            frame.addView(retry, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }

        fun load(scope: CoroutineScope, entry: ServerMangaImage, index: Int, fetch: suspend (String) -> ByteArray) {
            recycle()
            val context = frame.context
            val metrics = context.resources.displayMetrics
            frame.minimumHeight = if (entry.width > 0 && entry.height > 0) {
                (entry.height.toDouble() * metrics.widthPixels / entry.width).toInt().coerceIn(100, metrics.heightPixels * 4)
            } else metrics.heightPixels / 2
            image.contentDescription = context.getString(R.string.server_manga_image, index)
            retry.visibility = View.GONE
            loading.visibility = View.VISIBLE
            job = scope.launch {
                try {
                    val bytes = fetch(entry.key)
                    val bitmap = withContext(Dispatchers.Default) { decode(bytes, metrics.widthPixels) }
                    frame.minimumHeight = 0
                    image.setImageBitmap(bitmap)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    retry.text = context.getString(R.string.server_manga_image_error, index)
                    retry.setOnClickListener { load(scope, entry, index, fetch) }
                    retry.visibility = View.VISIBLE
                }
                loading.visibility = View.GONE
            }
        }

        fun recycle() {
            job?.cancel()
            image.setImageDrawable(null)
            retry.setOnClickListener(null)
        }

        private fun decode(bytes: ByteArray, width: Int): Bitmap {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            require(options.outWidth > 0 && options.outHeight > 0)
            var sample = 1
            while ((options.outWidth / sample > width * 2) || (options.outHeight / sample > 4096) ||
                ((options.outWidth / sample).toLong() * (options.outHeight / sample) > 3_000_000)) sample *= 2
            options.inSampleSize = sample
            options.inJustDecodeBounds = false
            return requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
        }
    }
}
