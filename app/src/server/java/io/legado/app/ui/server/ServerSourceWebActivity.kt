package io.legado.app.ui.server

import android.annotation.SuppressLint
import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.viewbinding.ViewBinding
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.ui.widget.TitleBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** An administrator signs in to the server's source manager independently of device pairing. */
class ServerSourceWebActivity : BaseActivity<ViewBinding>() {
    private val page by lazy { LinearLayout(this).apply { orientation = LinearLayout.VERTICAL } }
    override val binding = ViewBinding { page }
    private var browser: WebView? = null
    private var upload: ValueCallback<Array<Uri>>? = null
    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        upload?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data))
        upload = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onActivityCreated(savedInstanceState: Bundle?) {
        page.addView(TitleBar(this).apply {
            useActivityActionBar = false
            title = getString(R.string.book_source_manage)
            toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            setNavigationOnClickListener { finish() }
        })
        onBackPressedDispatcher.addCallback(this) {
            browser?.takeIf { it.canGoBack() }?.goBack() ?: finish()
        }
        lifecycleScope.launch {
            val base = withContext(Dispatchers.IO) { ServerConnectionStore(this@ServerSourceWebActivity).read()?.url?.toHttpUrlOrNull() }
                ?: return@launch finish()
            val entry = base.newBuilder().encodedPath(base.encodedPath.trimEnd('/') + "/").fragment("sources").build()
            val web = WebView(this@ServerSourceWebActivity).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        if (!request.isForMainFrame) return false
                        val target = request.url.toString().toHttpUrlOrNull() ?: return true
                        return target.scheme != base.scheme || target.host != base.host || target.port != base.port ||
                            !target.encodedPath.startsWith(entry.encodedPath)
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                        if (upload != null) return false
                        upload = callback
                        try { picker.launch(params.createIntent()) }
                        catch (_: android.content.ActivityNotFoundException) {
                            callback.onReceiveValue(null)
                            upload = null
                        }
                        return true
                    }
                }
            }
            browser = web
            page.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
            web.loadUrl(entry.toString())
        }
    }

    override fun onDestroy() {
        upload?.onReceiveValue(null)
        browser?.let { page.removeView(it); it.destroy() }
        super.onDestroy()
    }
}
