package io.legado.app.ui.server

import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException

@OptIn(UnstableApi::class)
class ServerPlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val connection = ServerConnectionStore(this).read() ?: return
        val base = connection.url.toHttpUrlOrNull() ?: return
        val prefix = base.encodedPath.trimEnd('/')
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).addInterceptor { chain ->
            val incoming = chain.request()
            val url = incoming.url
            val path = url.encodedPath.removePrefix(prefix)
            if (url.scheme != base.scheme || url.host != base.host || url.port != base.port ||
                !(path.startsWith("/api/audio/") || path.startsWith("/api/media/device/"))) {
                throw IOException("Invalid server media URL")
            }
            val normalized = url.newBuilder().encodedPath(prefix + path).build()
            chain.proceed(incoming.newBuilder().url(normalized).header("Authorization", "Bearer ${connection.token}").build())
        }.build()
        val data = DefaultDataSource.Factory(this, OkHttpDataSource.Factory(http))
        val player = ExoPlayer.Builder(this).setMediaSourceFactory(DefaultMediaSourceFactory(data))
            .setAudioAttributes(AudioAttributes.DEFAULT, true).setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL).build()
        session = MediaSession.Builder(this, player).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        session?.let { it.player.release(); it.release() }
        session = null
        super.onDestroy()
    }
}
