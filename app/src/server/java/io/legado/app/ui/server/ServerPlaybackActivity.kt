package io.legado.app.ui.server

import android.content.ComponentName
import android.os.Bundle
import android.net.Uri
import android.util.Log
import android.widget.TextView
import android.widget.SeekBar
import android.widget.FrameLayout
import android.view.View
import android.view.MenuItem
import androidx.activity.addCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.viewbinding.ViewBinding
import com.shuyu.gsyvideoplayer.listener.GSYSampleCallBack
import com.shuyu.gsyvideoplayer.video.base.GSYVideoView
import com.google.common.util.concurrent.ListenableFuture
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.databinding.ActivityAudioPlayBinding
import io.legado.app.databinding.ActivityVideoPlayerBinding
import io.legado.app.model.BookCover
import io.legado.app.ui.widget.TitleBar
import io.legado.app.ui.book.toc.RemoteMediaTocResult
import io.legado.app.ui.widget.seekbar.SeekBarChangeListener
import io.legado.app.utils.dpToPx
import io.legado.app.utils.toDurationTime
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.io.IOException

@OptIn(UnstableApi::class)
class ServerPlaybackActivity : BaseActivity<ViewBinding>() {
    private val container by lazy { FrameLayout(this) }
    override val binding = ViewBinding { container }
    private val client = ServerLibraryClient()
    private val storage by lazy { ServerReadingStorage.get(this) }
    private val saves = Mutex()
    private lateinit var book: ServerBook
    private lateinit var connection: ServerConnection
    private lateinit var base: ServerNovelState
    private lateinit var medium: String
    private lateinit var status: TextView
    private var audio: ActivityAudioPlayBinding? = null
    private var video: ActivityVideoPlayerBinding? = null
    private var web: ServerVideoWebView? = null
    private var videoTrack: MediaItem? = null
    private var videoStart = 0L
    private var webPosition: Long? = null
    private var videoGeneration = 0
    private var adjustAudio = false
    private var timer: Job? = null
    private val chapterPicker = registerForActivityResult(RemoteMediaTocResult()) { target ->
        if (target != null && target != index) showChapter(target)
    }
    private var future: ListenableFuture<MediaController>? = null
    private var player: MediaController? = null
    private var chapters = emptyList<ServerChapter>()
    private var index = 0
    private var load: Job? = null
    private var ready = false
    private var moved = false
    private var chapterSelected = false
    private var legacyRatio: Double? = null
    private var last: Pair<String, ServerPlaybackPosition>? = null
    private var conflictDialog: AlertDialog? = null
    private var download: Job? = null

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        book = runCatching { GSON.fromJson(intent.getStringExtra(ServerMangaActivity.BOOK), ServerBook::class.java) }.getOrNull() ?: return finish()
        medium = book.playbackMedium ?: return finish()
        ViewCompat.setOnApplyWindowInsetsListener(container) { target, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            target.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }
        if (medium == "video") setupVideo() else setupAudio()
        onBackPressedDispatcher.addCallback(this) {
            if (video?.playerView?.backFromFull(this@ServerPlaybackActivity) != true) finish()
        }
        open()
        lifecycleScope.launch {
            while (true) {
                delay(500)
                renderAudioProgress()
                if (player?.isPlaying == true || nativeVideoPlaying()) {
                    moved = true
                    savePeriodically()
                }
            }
        }
    }

    private var lastSaveAt = 0L
    private fun savePeriodically() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastSaveAt >= 2000) { lastSaveAt = now; save() }
    }

    private fun setupToolbar(titleBar: TitleBar) {
        titleBar.useActivityActionBar = false
        titleBar.title = book.name
        titleBar.toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        titleBar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        fun menu(label: Int, action: () -> Unit) = titleBar.menu.add(label).setOnMenuItemClickListener { action(); true }
        menu(R.string.server_manga_toc, ::chooseChapter)
        menu(R.string.server_manga_retry) { if (chapters.isEmpty()) open() else showChapter(index, resume = true) }
        menu(R.string.server_playback_download_chapter, ::downloadChapter)
        if (medium == "video") {
            menu(R.string.server_playback_webview, ::showWebVideo).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            menu(R.string.server_playback_native, ::showNativeVideo)
        }
    }

    private fun chooseChapter() {
        if (chapters.isEmpty()) return
        chapterPicker.launch(book.directory(connection, chapters, index))
    }

    private fun setupAudio() {
        val layout = ActivityAudioPlayBinding.inflate(layoutInflater)
        audio = layout
        status = layout.tvSubTitle
        setupToolbar(layout.titleBar)
        layout.lyricViewX.isVisible = false
        layout.ivPlayMode.isVisible = false
        val cover = book.coverUrl.serverCoverUrl()
        BookCover.load(this, cover) { BookCover.loadBlur(this, cover).into(layout.ivBg) }.into(layout.ivCover)
        layout.fabPlayStop.isEnabled = false
        layout.fabPlayStop.setOnClickListener { player?.let { if (it.playWhenReady) it.pause() else it.play() } }
        layout.ivSkipPrevious.setOnClickListener { player?.takeIf { it.hasPreviousMediaItem() }?.seekToPreviousMediaItem() ?: showChapter(index - 1) }
        layout.ivSkipNext.setOnClickListener { player?.takeIf { it.hasNextMediaItem() }?.seekToNextMediaItem() ?: showChapter(index + 1) }
        layout.ivChapter.setOnClickListener { chooseChapter() }
        layout.ivSpeedControl.setOnClickListener {
            val speeds = listOf(.75f, 1f, 1.25f, 1.5f, 2f)
            AlertDialog.Builder(this).setItems(speeds.map { "$it×" }.toTypedArray()) { _, item ->
                player?.setPlaybackSpeed(speeds[item])
                layout.tvSpeed.text = "${speeds[item]}×"
            }.show()
        }
        layout.ivTimer.setOnClickListener {
            val minutes = listOf(0, 15, 30, 60)
            AlertDialog.Builder(this).setItems(minutes.map { if (it == 0) getString(android.R.string.cancel) else "$it min" }.toTypedArray()) { _, item ->
                timer?.cancel()
                if (item != 0) timer = lifecycleScope.launch { delay(minutes[item] * 60_000L); player?.pause() }
            }.show()
        }
        layout.playerProgress.setOnSeekBarChangeListener(object : SeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar) { adjustAudio = true }
            override fun onStopTrackingTouch(seekBar: SeekBar) { adjustAudio = false; player?.seekTo(seekBar.progress.toLong()) }
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) layout.tvDurTime.text = progress.toDurationTime()
            }
        })
        container.addView(layout.root)
    }

    private fun renderAudioProgress() {
        val layout = audio ?: return
        val active = player ?: return
        val duration = active.duration.takeIf { it >= 0 }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0
        if (!adjustAudio) {
            layout.playerProgress.max = duration
            val current = active.currentPosition.coerceIn(0, duration.toLong()).toInt()
            layout.playerProgress.progress = current
            layout.tvDurTime.text = current.toDurationTime()
        }
        layout.tvAllTime.text = duration.toDurationTime()
    }

    private fun setupVideo() {
        val layout = ActivityVideoPlayerBinding.inflate(layoutInflater)
        video = layout
        setupToolbar(layout.titleBar)
        layout.tvName.text = book.name
        layout.tvAuthor.text = book.author
        layout.ivCover.load(book.coverUrl.serverCoverUrl(), book.name, book.author)
        layout.volumes.isVisible = false
        val text = TextView(this).apply { setPadding(8.dpToPx(), 8.dpToPx(), 8.dpToPx(), 8.dpToPx()) }
        layout.tvIntroContainer.addView(text)
        status = text
        layout.ivChapter.setOnClickListener { chooseChapter() }
        layout.playerView.usesRemoteProgress = true
        resizeVideoSurface()
        layout.playerView.fullscreenButton.setOnClickListener { layout.playerView.startWindowFullscreen(this, false, true) }
        container.addView(layout.root)
    }

    private fun resizeVideoSurface() {
        val surface = video?.playerView ?: return
        val screen = resources.displayMetrics
        val width = surface.width.takeIf { it > 0 } ?: screen.widthPixels
        val videoWidth = surface.currentVideoWidth
        val videoHeight = surface.currentVideoHeight
        val height = if (videoWidth > 0 && videoHeight > 0) width * videoHeight / videoWidth else width * 9 / 16
        val params = surface.layoutParams
        params.height = height.coerceAtMost(screen.heightPixels / 2)
        surface.layoutParams = params
    }

    private fun open() = runLoad {
        connection = withContext(Dispatchers.IO) { ServerConnectionStore(this@ServerPlaybackActivity).read() }
            ?: throw ServerClientException(R.string.server_revoked)
        val directory = try {
            val fresh = ServerToc(client.chapters(connection, book, interactive = true, playback = true), client.progress(connection, book, medium = medium))
            storage.saveToc(connection, book, fresh)
            fresh
        } catch (error: IOException) {
            if (error is ServerClientException) throw error
            storage.toc(connection, book) ?: throw error
        }
        chapters = directory.chapters
        base = directory.state
        if (base.sourceVersion != book.sourceVersion || base.sourceId != book.sourceId || base.bookUrl != book.bookUrl) {
            chapters = emptyList()
            throw ServerClientException(R.string.server_book_changed)
        }
        val start = chapters.indexOfFirst { it.url == base.progress?.chapterUrl }.takeIf { it >= 0 }
            ?: (base.progress?.chapterIndex ?: book.chapterIndex).coerceIn(chapters.indices)
        index = start
        val pending = ServerProgressQueue.flush(client, storage, connection, book.shelfId)
        if (pending?.applied == true) base = pending.state
        val queued = storage.pending(connection, book.shelfId)?.let { it.tail ?: it.head }
            ?.takeIf { it.sourceVersion == base.sourceVersion && it.medium == medium && it.playback != null }
        val explicit = intent.getIntExtra(SERVER_OPEN_CHAPTER, -1).takeIf { it in chapters.indices }
        val location = (queued?.let { ServerPosition(it.chapterUrl, it.chapterIndex, it.chapterTitle, 0.0, null, playback = it.playback) }
            ?: base.progress).takeIf { explicit == null }
        val target = explicit ?: chapters.indexOfFirst { it.url == location?.chapterUrl }.takeIf { it >= 0 } ?: start
        if (video != null) {
            lifecycleScope.launch { showChapter(target, resume = explicit == null, location = location) }
            pending?.takeUnless { it.applied }?.let { showConflict(it.state) }
            return@runLoad
        }
        future?.let(MediaController::releaseFuture)
        val attach = MediaController.Builder(this@ServerPlaybackActivity,
            SessionToken(this@ServerPlaybackActivity, ComponentName(this@ServerPlaybackActivity, ServerPlaybackService::class.java))).buildAsync()
        future = attach
        attach.addListener({
            if (isDestroyed || future !== attach) return@addListener
            runCatching { attach.get() }.onSuccess { controller ->
                player = controller
                controller.addListener(events)
                showChapter(target, resume = explicit == null, location = location)
                pending?.takeUnless { it.applied }?.let { showConflict(it.state) }
            }.onFailure {
                Log.w("ServerPlayback", "Media controller connection failed: ${it.javaClass.simpleName}")
                status.setText(R.string.server_playback_failed)
            }
        }, ContextCompat.getMainExecutor(this@ServerPlaybackActivity))
    }

    private val events = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!ready) return
            if (isPlaying) moved = true else save()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            audio?.fabPlayStop?.setImageResource(if (playWhenReady) R.drawable.ic_pause_24dp else R.drawable.ic_play_24dp)
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (ready && legacyRatio == null && reason == Player.DISCONTINUITY_REASON_SEEK) { moved = true; save() }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val active = player ?: return
            if (playbackState == Player.STATE_READY) {
                val ratio = legacyRatio
                if (ratio != null && active.duration != C.TIME_UNSET) {
                    active.seekTo((active.duration * ratio.coerceIn(0.0, 1.0)).toLong())
                    legacyRatio = null
                }
                ready = true
                audio?.fabPlayStop?.isEnabled = true
                if (chapterSelected) {
                    chapterSelected = false
                    moved = true
                    save()
                }
            } else if (playbackState == Player.STATE_ENDED && ready && index + 1 < chapters.size) {
                showChapter(index + 1, play = true)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val http = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
            status.setText(if (http?.responseCode == 401) R.string.server_revoked else R.string.server_playback_failed)
            audio?.fabPlayStop?.isEnabled = false
        }
    }

    private fun showChapter(target: Int, resume: Boolean = false, play: Boolean = player?.isPlaying == true, location: ServerPosition? = null) {
        val chapter = chapters.getOrNull(target) ?: return
        val active = player
        if (active == null && video == null) return
        save()
        chapterSelected = !resume && target != index
        ready = false
        audio?.fabPlayStop?.isEnabled = false
        moved = false
        active?.pause()
        active?.clearMediaItems()
        val useWeb = web != null
        releaseVideo()
        videoTrack = null
        index = target
        runLoad {
            val items = try { client.playbackItems(connection, book, chapter, target) }
            catch (error: IOException) {
                if (error is ServerClientException) throw error
                val cached = storage.playback(connection, book, chapter.url) ?: throw error
                cached.tracks.map { track ->
                    val file = storage.trackFile(connection, book, chapter.url, track.key)
                    if (!file.isFile) throw error
                    MediaItem.Builder().setUri(Uri.fromFile(file)).setMediaId(track.key).setMimeType(track.mime).build()
                }
            }
            if (items.isEmpty()) throw ServerClientException(R.string.server_playback_failed)
            val saved = (location ?: base.progress)?.takeIf { resume && (it.chapterUrl == chapter.url || it.chapterUrl.isBlank() && it.chapterIndex == target) }
            val exact = saved?.playback
            val match = exact?.let { position ->
                val matching = items.indices.filter { items[it].mediaId == position.trackKey }
                position.segmentIndex?.takeIf { it in matching } ?: matching.singleOrNull()
            } ?: -1
            val ms = if (exact != null) {
                if (match >= 0) exact.positionMs else 0L
            } else if (medium == "audio") saved?.positionMs ?: 0L else 0L
            legacyRatio = saved?.takeIf { medium == "video" && exact == null && it.scrollPosition > 0 }?.scrollPosition
            status.text = chapter.title
            if (video != null) {
                videoTrack = items.first()
                videoStart = ms
                renderVideoChapters()
                if (useWeb) showWebVideo() else startNativeVideo(play)
                return@runLoad
            }
            active?.setMediaItems(items, match.coerceAtLeast(0), ms)
            active?.prepare()
            active?.playWhenReady = play
        }
    }

    private fun renderVideoChapters() {
        val list = video?.chapters ?: return
        if (list.adapter == null) list.adapter = object : androidx.recyclerview.widget.RecyclerView.Adapter<EpisodeRow>() {
            override fun getItemCount() = chapters.size
            override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int) = EpisodeRow(
                io.legado.app.databinding.ItemVideoChapterBinding.inflate(layoutInflater, parent, false),
            )
            override fun onBindViewHolder(holder: EpisodeRow, position: Int) {
                holder.binding.tvChapterName.text = chapters[position].title
                holder.binding.tvChapterName.isSelected = position == index
                holder.binding.tvChapterName.setOnClickListener {
                    val selected = holder.bindingAdapterPosition
                    if (selected >= 0 && selected != index) showChapter(selected, play = true)
                }
            }
        } else list.adapter?.notifyDataSetChanged()
        list.scrollToPosition(index)
    }

    private class EpisodeRow(val binding: io.legado.app.databinding.ItemVideoChapterBinding) :
        androidx.recyclerview.widget.RecyclerView.ViewHolder(binding.root)

    private fun nativeVideoPlaying() = video?.playerView?.currentPlayer?.currentState == GSYVideoView.CURRENT_STATE_PLAYING

    private fun videoPosition(): Long = webPosition ?: video?.playerView?.currentPlayer?.currentPositionWhenPlaying
        ?.takeIf { ready } ?: videoStart

    private fun showNativeVideo() {
        if (videoTrack == null || web == null) return
        videoStart = videoPosition()
        save()
        releaseVideo()
        startNativeVideo(false)
    }

    private fun startNativeVideo(autoplay: Boolean) {
        val config = videoTrack?.localConfiguration ?: return
        val surface = video?.playerView ?: return
        val generation = ++videoGeneration
        surface.isVisible = true
        surface.overrideExtension = when (config.mimeType) {
            "application/x-mpegURL" -> "m3u8"
            "application/dash+xml" -> "mpd"
            else -> null
        }
        surface.setVideoAllCallBack(object : GSYSampleCallBack() {
            override fun onPrepared(url: String?, vararg objects: Any?) {
                if (generation != videoGeneration) return
                resizeVideoSurface()
                legacyRatio?.let { ratio ->
                    surface.currentPlayer.gsyVideoManager.seekTo((surface.currentPlayer.duration * ratio.coerceIn(0.0, 1.0)).toLong())
                    legacyRatio = null
                }
                ready = true
                status.text = chapters.getOrNull(index)?.title
            }

            override fun onPlayError(url: String?, vararg objects: Any?) {
                if (generation == videoGeneration) status.setText(R.string.server_native_video_failed)
            }

            override fun onAutoComplete(url: String?, vararg objects: Any?) {
                if (generation == videoGeneration) showChapter(index + 1, play = true)
            }
        })
        val headers = if (config.uri.scheme == "file") emptyMap() else mapOf("Authorization" to "Bearer ${connection.token}")
        surface.mapHeadData = headers
        surface.seekOnStart = videoStart
        surface.setUp(config.uri.toString(), false, null, chapters.getOrNull(index)?.title ?: book.name)
        if (autoplay) surface.startPlayLogic()
    }

    private fun showWebVideo() {
        val layout = video ?: return
        val configuration = videoTrack?.localConfiguration ?: return
        if (web != null) return
        if (configuration.uri.scheme == "file") { status.setText(R.string.server_web_video_online_only); return }
        if (configuration.mimeType == "application/dash+xml") { status.setText(R.string.server_web_video_dash); return }
        videoStart = videoPosition()
        save()
        releaseVideo()
        layout.playerView.isVisible = false
        val browser = ServerVideoWebView(this, connection, configuration.uri, configuration.mimeType, videoStart) { ms, changed, failed ->
            if (web == null) return@ServerVideoWebView
            if (failed) { status.setText(R.string.server_native_video_failed); return@ServerVideoWebView }
            webPosition = ms
            ready = true
            if (changed) { moved = true; savePeriodically() }
        }
        web = browser
        layout.root.addView(browser.view, layout.root.indexOfChild(layout.playerView) + 1,
            android.widget.LinearLayout.LayoutParams(-1, (resources.displayMetrics.widthPixels * 9 / 16).coerceAtMost(360.dpToPx())))
        browser.start()
    }

    private fun releaseVideo() {
        videoGeneration++
        if (video != null) ready = false
        web?.let { browser -> video?.root?.removeView(browser.view); browser.destroy() }
        web = null
        webPosition = null
        video?.playerView?.let { it.backFromFull(this); it.release() }
    }

    private fun downloadChapter() {
        val chapter = chapters.getOrNull(index) ?: return
        if (download?.isActive == true || !::base.isInitialized) return
        val chapterIndex = index
        download = lifecycleScope.launch {
            try {
                val items = client.playbackItems(connection, book, chapter, chapterIndex)
                if (items.isEmpty() || items.any { it.localConfiguration?.mimeType in setOf("application/x-mpegURL", "application/dash+xml") }) {
                    throw ServerClientException(R.string.server_playback_offline_format)
                }
                var remaining = 200L * 1024 * 1024
                val tracks = items.map { item ->
                    val file = storage.trackFile(connection, book, chapter.url, item.mediaId)
                    remaining -= client.downloadTrack(connection, item) { storage.saveTrack(file, it, remaining) }
                    OfflineTrack(item.mediaId, item.localConfiguration?.mimeType)
                }
                storage.savePlayback(connection, book, chapter.url, OfflinePlayback(tracks))
                storage.saveToc(connection, book, ServerToc(chapters, base))
                if (index == chapterIndex) status.setText(R.string.server_playback_downloaded)
            } catch (error: CancellationException) { throw error }
            catch (error: ServerClientException) { status.setText(error.messageId) }
            catch (_: IOException) { status.setText(R.string.server_playback_failed) }
        }
    }

    private fun runLoad(action: suspend () -> Unit) {
        load?.cancel()
        load = lifecycleScope.launch {
            status.setText(R.string.server_playback_loading)
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: ServerClientException) { status.setText(e.messageId) }
            catch (e: Exception) {
                Log.w("ServerPlayback", "Cannot load media: ${e.javaClass.simpleName}")
                status.setText(R.string.server_playback_failed)
            }
        }
    }

    private fun save() {
        if (!ready || !moved) return
        val chapter = chapters.getOrNull(index) ?: return
        val chapterIndex = index
        val position = if (video != null) {
            val track = videoTrack ?: return
            ServerPlaybackPosition(track.mediaId, videoPosition().coerceAtLeast(0), 0)
        } else {
            val active = player ?: return
            val key = active.currentMediaItem?.mediaId ?: return
            ServerPlaybackPosition(key, active.currentPosition.coerceAtLeast(0), active.currentMediaItemIndex)
        }
        val fingerprint = chapter.url to position
        if (last == fingerprint) return
        last = fingerprint
        ServerProgressQueue.scope.launch(Dispatchers.Main) {
            saves.withLock {
                val write = NovelWrite(base.sourceId, base.bookUrl, base.sourceVersion, base.version, UUID.randomUUID().toString(),
                    chapter.url, chapterIndex, chapter.title, null, base.progress?.updatedAt, playback = position, medium = medium)
                storage.amend(connection, book.shelfId) { it?.copy(tail = write) ?: NovelQueue(write) }
                runCatching { flush() }.onFailure { error ->
                    if (!isDestroyed && error is ServerClientException && error.status == 401) status.setText(R.string.server_revoked)
                }
            }
        }
    }

    private suspend fun flush() {
        val result = ServerProgressQueue.flush(client, storage, connection, book.shelfId)
        if (result?.applied == true) {
            base = result.state
            storage.saveToc(connection, book, ServerToc(chapters, base))
        }
        else if (result != null) showConflict(result.state)
        else ServerProgressQueue.retry(connection, book.shelfId) {
            withContext(Dispatchers.Main) {
                val retry = ServerProgressQueue.flush(client, storage, connection, book.shelfId)
                if (retry?.applied == true) base = retry.state else retry?.let { showConflict(it.state) }
                retry != null || storage.pending(connection, book.shelfId) == null
            }
        }
    }

    private fun showConflict(state: ServerNovelState) {
        if (isDestroyed || isFinishing || conflictDialog?.isShowing == true) return
        player?.pause()
        video?.playerView?.currentPlayer?.onVideoPause()
        web?.pause()
        val sameBook = state.sourceVersion == book.sourceVersion && state.sourceId == book.sourceId && state.bookUrl == book.bookUrl
        val dialog = AlertDialog.Builder(this).setMessage(R.string.server_playback_conflict)
            .setNegativeButton(R.string.server_playback_use_server) { _, _ ->
                lifecycleScope.launch { storage.amend(connection, book.shelfId) { null }; finish() }
            }
        if (sameBook) dialog.setPositiveButton(R.string.server_playback_keep_local) { _, _ ->
            lifecycleScope.launch {
                saves.withLock {
                    storage.amend(connection, book.shelfId) { queue ->
                        (queue?.tail ?: queue?.head)?.copy(expectedVersion = state.version, expectedLegacyAt = state.progress?.updatedAt,
                            operationId = UUID.randomUUID().toString())?.let(::NovelQueue)
                    }
                    base = state
                    runCatching { flush() }
                }
            }
        }
        conflictDialog = dialog.show()
    }

    override fun onStop() {
        video?.playerView?.currentPlayer?.onVideoPause()
        web?.pause()
        save()
        super.onStop()
    }

    override fun onDestroy() {
        save()
        player?.removeListener(events)
        if (isFinishing) { player?.pause(); player?.clearMediaItems() }
        releaseVideo()
        future?.let(MediaController::releaseFuture)
        super.onDestroy()
    }
}
