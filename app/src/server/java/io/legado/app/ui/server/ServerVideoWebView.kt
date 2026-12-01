package io.legado.app.ui.server

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException

/** Renders only the local HTML player. Media requests are authenticated outside the document. */
@SuppressLint("SetJavaScriptEnabled")
internal class ServerVideoWebView(
    context: Context,
    connection: ServerConnection,
    private val media: Uri,
    private val mime: String?,
    private val startMs: Long,
    private val report: (Long, Boolean, Boolean) -> Unit,
) {
    private val origin = checkNotNull(connection.url.toHttpUrlOrNull())
    private val playerPage = origin.newBuilder().addPathSegment("__legado_android_video_player").build()
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
    private val headersAllowed = setOf("accept-ranges", "content-length", "content-range")
    private var closed = false
    val view = WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.mediaPlaybackRequiresUserGesture = true
        webChromeClient = WebChromeClient()
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val url = request.url.toString().toHttpUrlOrNull() ?: return rejected(403, "Forbidden")
                if (request.isForMainFrame && url == playerPage && request.method == "GET") {
                    return WebResourceResponse("text/html", "UTF-8", ByteArrayInputStream(document().toByteArray(Charsets.UTF_8)))
                }
                val prefix = origin.encodedPath.trimEnd('/')
                val path = url.encodedPath.removePrefix(prefix)
                if (url.scheme != origin.scheme || url.host != origin.host || url.port != origin.port ||
                    !path.matches(Regex("/api/media/device/[a-f0-9-]{36}")) || request.method != "GET") {
                    return rejected(403, "Forbidden")
                }
                return try {
                    val target = url.newBuilder().encodedPath(prefix + path).build()
                    val builder = Request.Builder().url(target).header("Authorization", "Bearer ${connection.token}")
                    request.requestHeaders.entries.firstOrNull { it.key.equals("Range", true) }?.let { builder.header("Range", it.value) }
                    val response = client.newCall(builder.build()).execute()
                    val content = response.body.contentType()
                    if (!response.isSuccessful || content?.type == "text" && content.subtype == "html") {
                        response.close()
                        return rejected(502, "Media unavailable")
                    }
                    val output = response.headers.toMultimap().filterKeys { it.lowercase() in headersAllowed }
                        .mapValues { (_, values) -> values.joinToString(", ") }
                    WebResourceResponse(content?.let { "${it.type}/${it.subtype}" } ?: "application/octet-stream", null,
                        response.code, if (response.code == 206) "Partial Content" else "OK", output,
                        object : FilterInputStream(response.body.byteStream()) {
                            override fun close() { response.close() }
                        })
                } catch (_: IOException) { rejected(502, "Media unavailable") }
            }
        }
    }

    fun start() {
        view.loadUrl(playerPage.toString())
        view.postDelayed(::reportState, 750)
    }

    private fun document(): String {
        val url = escape(media.toString())
        val type = escape(mime.orEmpty())
        return """
            <!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; media-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; base-uri 'none'">
            <style>html,body{background:#000;margin:0;height:100%;overflow:hidden}video{width:100%;height:100%}</style>
            <video id="movie" controls playsinline preload="metadata"><source src="$url" type="$type"></video>
            <script>
              const v = document.getElementById('movie'); let ready=false, changed=false, failed=false, restoring=false;
              v.addEventListener('loadedmetadata', () => {
                ready=true;
                if (${startMs.coerceAtLeast(0)} > 0) { restoring=true; v.currentTime=${startMs.coerceAtLeast(0)} / 1000; }
              }, {once:true});
              v.addEventListener('playing', () => changed=true);
              v.addEventListener('seeked', () => { if (restoring) restoring=false; else changed=true; });
              v.addEventListener('error', () => failed=true, true);
              function playbackState() { return JSON.stringify([ready, Math.round((v.currentTime || 0) * 1000),changed,failed]); }
            </script>
        """.trimIndent().replace(" type=\"\"", "")
    }

    private fun reportState() {
        if (closed || !view.isAttachedToWindow) return
        view.evaluateJavascript("typeof playbackState === 'function' ? playbackState() : null") { value ->
            if (closed) return@evaluateJavascript
            val state = runCatching { JSONArray(JSONTokener(value).nextValue() as String) }.getOrNull()
            if (state != null && (state.optBoolean(0) || state.optBoolean(3))) {
                report(state.optLong(1), state.optBoolean(2), state.optBoolean(3))
            }
            view.postDelayed(::reportState, 750)
        }
    }

    fun pause() { view.evaluateJavascript("document.getElementById('movie')?.pause()", null) }

    fun destroy() {
        closed = true
        client.dispatcher.cancelAll()
        view.stopLoading()
        view.destroy()
    }

    private fun rejected(code: Int, reason: String) = WebResourceResponse("text/plain", "UTF-8", code, reason, emptyMap(), ByteArrayInputStream(byteArrayOf()))
    private fun escape(value: String) = value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
}
