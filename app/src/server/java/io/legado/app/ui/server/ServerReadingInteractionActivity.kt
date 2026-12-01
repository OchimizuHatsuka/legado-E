package io.legado.app.ui.server

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import splitties.init.appCtx
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

internal data class ServerReadingPage(val url: HttpUrl, val title: String?, val captureBody: Boolean)

internal object ServerReadingInteraction {
    class Pending(val page: ServerReadingPage, val complete: suspend (String?) -> Unit) {
        val confirmed = CompletableDeferred<Boolean>()
        var activity: WeakReference<ServerReadingInteractionActivity>? = null
    }

    private val pending = ConcurrentHashMap<String, Pending>()
    fun get(id: String?) = id?.let(pending::get)

    suspend fun show(page: ServerReadingPage, complete: suspend (String?) -> Unit) {
        val key = UUID.randomUUID().toString()
        val request = Pending(page, complete)
        pending[key] = request
        try {
            withContext(Dispatchers.Main) {
                appCtx.startActivity(Intent(appCtx, ServerReadingInteractionActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("readingInteraction", key))
            }
            if (!request.confirmed.await()) throw ServerClientException(R.string.server_reading_interaction_cancelled)
        } finally {
            pending.remove(key)
            withContext(NonCancellable + Dispatchers.Main) { request.activity?.get()?.takeUnless { it.isFinishing }?.finish() }
        }
    }
}

class ServerReadingInteractionActivity : ComponentActivity() {
    private var pending: ServerReadingInteraction.Pending? = null
    private var browser: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = ServerReadingInteraction.get(intent.getStringExtra("readingInteraction")) ?: return finish()
        pending = request
        request.activity = WeakReference(this)
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left + 12, bars.top + 12, bars.right + 12, bars.bottom + 12)
            insets
        }
        val title = TextView(this).apply {
            text = request.page.title?.takeIf { it.isNotBlank() } ?: getString(R.string.server_reading_interaction)
            textSize = 20f
        }
        val status = TextView(this).apply { setText(R.string.server_reading_interaction_hint); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.allowContentAccess = false
            settings.allowFileAccess = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, navigation: WebResourceRequest): Boolean {
                    val url = navigation.url.toString().toHttpUrlOrNull() ?: return true
                    val page = request.page.url
                    val proxyPrefix = page.encodedPath.substringBeforeLast('/') + "/"
                    return navigation.isForMainFrame || url.scheme != page.scheme || url.host != page.host ||
                        url.port != page.port || !url.encodedPath.startsWith(proxyPrefix)
                }
            }
        }
        browser = web
        val cancel = Button(this).apply { setText(android.R.string.cancel); setOnClickListener { finish() } }
        val proceed = Button(this).apply { setText(R.string.server_reading_interaction_continue) }
        container.addView(title)
        container.addView(status)
        container.addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        container.addView(proceed)
        container.addView(cancel)
        setContentView(container)

        // Only this local document is evaluated by the application. The untrusted page gets a
        // sandboxed frame and never receives a Java interface or the device's Authorization header.
        val url = request.page.url
        val marker = url.toString().replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
        val localOrigin = "${url.scheme}://legado-reader.invalid/"
        web.loadDataWithBaseURL(localOrigin, """
            <!doctype html><html><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>html,body,iframe{box-sizing:border-box;width:100%;height:100%;margin:0;border:0}</style>
            <iframe id="page" sandbox="allow-scripts allow-forms" referrerpolicy="no-referrer" src="$marker"></iframe>
            <script>
              var frame = document.getElementById('page'), expected = '', result = null;
              window.addEventListener('message', function(e) {
                var data = e.data;
                if (e.source !== frame.contentWindow || e.origin !== 'null' || !data || data.type !== 'legado-reading-result' || data.nonce !== expected) return;
                if (typeof data.body === 'string') result = data.body;
              });
              function capture(nonce) {
                expected = nonce; result = null;
                frame.contentWindow.postMessage({type:'legado-reading-capture',nonce:nonce}, '*');
              }
            </script></html>
        """.trimIndent(), "text/html", "UTF-8", null)
        proceed.setOnClickListener {
            proceed.isEnabled = false
            status.setText(R.string.server_working)
            lifecycleScope.launch {
                try {
                    val body = if (request.page.captureBody) capture(web) else null
                    request.complete(body)
                    request.confirmed.complete(true)
                    finish()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    status.text = error.message ?: getString(R.string.server_request_failed)
                } finally {
                    proceed.isEnabled = true
                }
            }
        }
    }

    private suspend fun capture(web: WebView): String {
        evaluate(web, "capture(${JSONObject.quote(UUID.randomUUID().toString())})")
        repeat(12) {
            val result = evaluate(web, "result")
            if (result.isNotBlank() && result != "null") {
                val body = JSONArray("[$result]").optString(0)
                if (body.isNotBlank()) return body
                throw ServerClientException(R.string.server_reading_interaction_capture_failed)
            }
            delay(200)
        }
        throw ServerClientException(R.string.server_reading_interaction_capture_failed)
    }

    private suspend fun evaluate(web: WebView, script: String): String = suspendCancellableCoroutine { continuation ->
        web.evaluateJavascript(script) { if (continuation.isActive) continuation.resume(it.orEmpty()) }
    }

    override fun onDestroy() {
        if (isFinishing) pending?.confirmed?.complete(false)
        browser?.destroy()
        browser = null
        super.onDestroy()
    }
}
