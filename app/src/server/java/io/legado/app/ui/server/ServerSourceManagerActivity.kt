package io.legado.app.ui.server

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Menu
import android.view.MenuItem
import android.webkit.CookieManager
import android.widget.EditText
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SearchView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.BookSource
import io.legado.app.databinding.ActivityBookSourceBinding
import io.legado.app.help.IntentData
import io.legado.app.lib.theme.primaryTextColor
import io.legado.app.ui.book.source.manage.BookSourceAdapter
import io.legado.app.ui.book.source.manage.BookSourceSort
import io.legado.app.ui.book.source.edit.BookSourceEditActivity
import io.legado.app.ui.book.source.edit.RemoteSourceEditor
import io.legado.app.ui.widget.SelectActionBar
import io.legado.app.ui.widget.recycler.VerticalDivider
import io.legado.app.utils.applyTint
import io.legado.app.utils.GSON
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/** The native source list renders the administrator's server library, never the phone's source DAO. */
class ServerSourceManagerActivity : BaseActivity<ActivityBookSourceBinding>(), BookSourceAdapter.CallBack, SelectActionBar.CallBack {
    override val binding by viewBinding(ActivityBookSourceBinding::inflate)
    private val adapter by lazy { BookSourceAdapter(this, this, binding.recyclerView) }
    private val search by lazy { binding.titleBar.findViewById<SearchView>(R.id.search_view) }
    private var api: SourceAdminApi? = null
    private var operation: Job? = null
    private var sources = emptyList<BookSourcePart>()
    private var filter: String? = null
    override val usesLocalSourceLogin = false
    override var sort = BookSourceSort.Name
        private set
    override var sortAscending = true
        private set
    private val editor = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) perform { setResult(RESULT_OK); refresh(it) }
    }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        perform { admin ->
            val document = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { input ->
                    val text = StringBuilder()
                    val buffer = CharArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (text.length + count > 8 * 1024 * 1024) throw IOException(getString(R.string.server_source_file_too_large))
                        text.append(buffer, 0, count)
                    }
                    text.toString()
                } ?: throw IOException(getString(R.string.error))
            }
            preview(admin.post("sources/import-json/preview", JSONObject().put("content", document)))
        }
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.addItemDecoration(VerticalDivider(this))
        binding.recyclerView.adapter = adapter
        binding.selectActionBar.setCallBack(this)
        binding.selectActionBar.setMainActionText(R.string.server_book_actions)
        search.applyTint(primaryTextColor)
        search.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?) = false
            override fun onQueryTextChange(newText: String?): Boolean { render(); return false }
        })
        lifecycleScope.launch {
            val address = withContext(Dispatchers.IO) { ServerConnectionStore(this@ServerSourceManagerActivity).read()?.url?.toHttpUrlOrNull() }
                ?: return@launch finish()
            api = SourceAdminApi(address)
            perform { admin -> if (admin.restore()) refresh(admin) else login() }
        }
    }

    override fun onCompatCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.book_source, menu)
        val available = setOf(R.id.action_sort, R.id.menu_group, R.id.menu_add_book_source, R.id.menu_import_local, R.id.menu_import_onLine)
        for (index in 0 until menu.size()) menu.getItem(index).let { it.isVisible = it.itemId in available }
        menu.add(R.string.server_source_web).setOnMenuItemClickListener { openWeb(); true }
        return super.onCompatCreateOptionsMenu(menu)
    }

    override fun onMenuOpened(featureId: Int, menu: Menu): Boolean {
        menu.findItem(R.id.menu_group)?.subMenu?.apply {
            clear()
            add(R.string.all).setOnMenuItemClickListener { filter = null; render(); true }
            add(R.string.server_source_enabled).setOnMenuItemClickListener { filter = ENABLED; render(); true }
            add(R.string.server_source_disabled).setOnMenuItemClickListener { filter = DISABLED; render(); true }
            sources.mapNotNull { it.bookSourceGroup }.distinct().forEach { group ->
                add(group).setOnMenuItemClickListener { filter = group; render(); true }
            }
        }
        val supported = setOf(R.id.menu_sort_desc, R.id.menu_sort_name, R.id.menu_sort_url, R.id.menu_sort_time, R.id.menu_sort_enable)
        menu.findItem(R.id.action_sort)?.subMenu?.let { child ->
            for (index in 0 until child.size()) child.getItem(index).let { it.isVisible = it.itemId in supported }
        }
        return super.onMenuOpened(featureId, menu)
    }

    override fun onCompatOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_sort_desc -> { sortAscending = !sortAscending; render() }
            R.id.menu_sort_name -> { sort = BookSourceSort.Name; render() }
            R.id.menu_sort_url -> { sort = BookSourceSort.Url; render() }
            R.id.menu_sort_time -> { sort = BookSourceSort.Update; render() }
            R.id.menu_sort_enable -> { sort = BookSourceSort.Enable; render() }
            R.id.menu_add_book_source -> openEditor(null)
            R.id.menu_import_local -> picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
            R.id.menu_import_onLine -> ask(R.string.import_on_line, "https://") { url ->
                perform { preview(it.post("sources/import-url/preview", JSONObject().put("url", url))) }
            }
            else -> return super.onCompatOptionsItemSelected(item)
        }
        return true
    }

    private fun perform(block: suspend (SourceAdminApi) -> Unit) {
        val admin = api ?: return
        if (operation?.isActive == true) { render(); return }
        operation = lifecycleScope.launch {
            try { block(admin) }
            catch (e: CancellationException) { throw e }
            catch (e: SourceAdminException) {
                if (e.status == 401 && !isFinishing) login() else toastOnUi(e.message.orEmpty())
                render()
            }
            catch (e: Exception) { toastOnUi(e.message ?: getString(R.string.error)); render() }
        }
    }

    private fun login() {
        val password = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        AlertDialog.Builder(this).setTitle(R.string.server_source_admin_login).setView(password)
            .setNegativeButton(android.R.string.cancel) { _, _ -> if (sources.isEmpty()) finish() }
            .setNeutralButton(R.string.server_source_web) { _, _ -> openWeb() }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val value = password.text.toString()
                password.text.clear()
                perform { admin -> admin.login(value); refresh(admin) }
            }.show()
    }

    private suspend fun refresh(admin: SourceAdminApi) {
        val list = admin.list()
        sources = (0 until list.length()).map { index ->
            val entry = list.getJSONObject(index)
            BookSourcePart(bookSourceUrl = entry.getString("id"), bookSourceName = entry.getString("name"),
                bookSourceGroup = entry.optString("group").takeUnless { it.isBlank() || it == "null" },
                enabled = entry.optBoolean("enabled"), hasLoginUrl = entry.optBoolean("hasLogin"), lastUpdateTime = entry.optLong("updatedAt"))
        }
        render()
    }

    private fun render() {
        val query = search.query.toString().trim()
        val visible = sources.filter { source ->
            (query.isBlank() || source.getDisPlayNameGroup().contains(query, true) || source.bookSourceUrl.contains(query, true)) &&
                when (filter) { null -> true; ENABLED -> source.enabled; DISABLED -> !source.enabled; else -> source.bookSourceGroup == filter }
        }.let { list -> when (sort) {
            BookSourceSort.Url -> list.sortedBy { it.bookSourceUrl }
            BookSourceSort.Update -> list.sortedBy { it.lastUpdateTime }
            BookSourceSort.Enable -> list.sortedBy { !it.enabled }
            else -> list.sortedBy { it.bookSourceName }
        } }
        adapter.setItems((if (sortAscending) visible else visible.asReversed()).map { it.copy() })
    }

    private fun preview(response: JSONObject) {
        val rows = response.getJSONArray("sources")
        val valid = (0 until rows.length()).map(rows::getJSONObject).filter { it.optString("status") != "invalid" }
        if (valid.isEmpty()) { toastOnUi(R.string.server_no_results); return }
        val selected = BooleanArray(valid.size) { true }
        AlertDialog.Builder(this).setTitle(R.string.book_source_manage)
            .setMultiChoiceItems(valid.map { it.getString("name") }.toTypedArray(), selected) { _, index, enabled -> selected[index] = enabled }
            .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok) { _, _ ->
                val items = valid.filterIndexed { index, _ -> selected[index] }.map { it.getInt("index") }
                if (items.isNotEmpty()) perform { admin ->
                    admin.post("sources/import-url/commit", JSONObject().put("token", response.getString("token")).put("selected", JSONArray(items)))
                    setResult(RESULT_OK)
                    refresh(admin)
                }
            }.show()
    }

    private fun openEditor(id: String?) {
        val admin = api ?: return
        val sourceGroups = sources.mapNotNull { it.bookSourceGroup }.distinct()
        val session = object : RemoteSourceEditor {
            private var version = 0L
            private var raw: JSONObject? = null
            private var base: JSONObject? = null
            override suspend fun load(): BookSource? {
                val record = id?.let { admin.source(it) } ?: return null
                val original = record.getString("json")
                raw = JSONObject(original)
                version = record.getLong("version")
                return GSON.fromJson(original, BookSource::class.java).also { base = JSONObject(GSON.toJson(it)) }
            }
            override suspend fun save(source: BookSource) {
                val edited = JSONObject(GSON.toJson(source))
                if (id == null) {
                    admin.post("sources", JSONObject().put("json", edited.toString()))
                } else {
                    val previous = checkNotNull(base)
                    if (previous.optString("bookSourceUrl") != source.bookSourceUrl) throw IOException(getString(R.string.server_source_id_unchanged))
                    val payload = JSONObject(checkNotNull(raw).toString())
                    mergeSourceEdits(payload, previous, edited)
                    admin.save(id, JSONObject().put("json", payload.toString()).put("version", version))
                }
            }
            override fun groups() = sourceGroups
        }
        editor.launch(Intent(this, BookSourceEditActivity::class.java)
            .putExtra(RemoteSourceEditor.EXTRA, IntentData.put(UUID.randomUUID().toString(), session)))
    }

    private fun ask(title: Int, value: String, submit: (String) -> Unit) {
        val field = EditText(this).apply {
            setText(value)
            setSingleLine()
        }
        AlertDialog.Builder(this).setTitle(title).setView(field).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> field.text.toString().trim().takeIf(String::isNotEmpty)?.let(submit) }.show()
    }

    private fun batch(rows: List<BookSourcePart>, action: String, group: String? = null) = perform { admin ->
        admin.post("sources/batch", JSONObject().put("action", action).put("ids", JSONArray(rows.map { it.bookSourceUrl })).put("group", group))
        setResult(RESULT_OK)
        refresh(admin)
    }

    private fun openWeb() { startActivity(Intent(this, ServerSourceWebActivity::class.java)) }
    override fun enable(enable: Boolean, bookSource: BookSourcePart) { batch(listOf(bookSource), if (enable) "enable" else "disable") }
    override fun edit(bookSource: BookSourcePart) = openEditor(bookSource.bookSourceUrl)
    override fun del(bookSource: BookSourcePart) {
        AlertDialog.Builder(this).setTitle(R.string.sure_del).setMessage(bookSource.bookSourceName)
            .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok) { _, _ -> batch(listOf(bookSource), "delete") }.show()
    }
    override fun searchBook(bookSource: BookSourcePart) {
        setResult(RESULT_OK, Intent().putExtra("serverSource", bookSource.bookSourceUrl))
        finish()
    }
    override fun debug(bookSource: BookSourcePart) = openWeb()
    override fun toTop(bookSource: BookSourcePart) = Unit
    override fun toBottom(bookSource: BookSourcePart) = Unit
    override fun upOrder(items: List<BookSourcePart>) = Unit
    override fun enableExplore(enable: Boolean, bookSource: BookSourcePart) = openWeb()
    override fun getSourceHost(origin: String): String = origin.toHttpUrlOrNull()?.host.orEmpty()
    override fun upCountView() { binding.selectActionBar.upCountView(adapter.selection.size, adapter.itemCount) }
    override fun selectAll(selectAll: Boolean) { if (selectAll) adapter.selectAll() else adapter.clearSelection() }
    override fun revertSelection() { adapter.revertSelection() }
    override fun onClickSelectBarMainAction() {
        val selected = adapter.selection
        if (selected.isEmpty()) return
        val labels = listOf(R.string.server_source_enabled, R.string.server_source_disabled, R.string.server_groups, R.string.delete)
        AlertDialog.Builder(this).setItems(labels.map(::getString).toTypedArray()) { _, index ->
            when (index) {
                0 -> batch(selected, "enable")
                1 -> batch(selected, "disable")
                2 -> ask(R.string.server_groups, "") { batch(selected, "set_group", it) }
                3 -> AlertDialog.Builder(this).setTitle(R.string.sure_del).setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ -> batch(selected, "delete") }.show()
            }
        }.show()
    }

    private companion object { const val ENABLED = "\u0000enabled"; const val DISABLED = "\u0000disabled" }
}

private class SourceAdminException(val status: Int, message: String) : IOException(message)

/** Preserve server-only fields and apply only changes made by the native form. */
private fun mergeSourceEdits(target: JSONObject, before: JSONObject, after: JSONObject) {
    val keys = (before.keys().asSequence() + after.keys().asSequence()).toSet()
    for (key in keys) {
        val old = before.opt(key)
        val new = after.opt(key)
        if (old?.toString() == new?.toString()) continue
        if (old is JSONObject && new is JSONObject && target.optJSONObject(key) != null) {
            mergeSourceEdits(target.getJSONObject(key), old, new)
        } else if (after.has(key)) target.put(key, new)
        else target.remove(key)
    }
}

private class SourceAdminApi(private val origin: HttpUrl) {
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
    private var csrf: String? = null
    private fun url(path: String) = origin.newBuilder().encodedPath("${origin.encodedPath.trimEnd('/')}/api/$path").build()
    suspend fun restore() = JSONObject(request(url("auth/session"))).optString("csrfToken").takeUnless { it.isBlank() || it == "null" }
        .also { csrf = it } != null
    suspend fun login(password: String) { csrf = post("auth/login", JSONObject().put("password", password)).getString("csrfToken") }
    suspend fun post(path: String, body: JSONObject) = JSONObject(request(url(path), "POST", body))
    suspend fun list() = JSONArray(request(url("sources")))
    suspend fun source(id: String) = JSONObject(request(url("sources").newBuilder().addPathSegment(id).build()))
    suspend fun save(id: String, body: JSONObject) { request(url("sources").newBuilder().addPathSegment(id).build(), "PUT", body) }

    private suspend fun request(target: HttpUrl, method: String = "GET", payload: JSONObject? = null): String = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(target).method(method, payload?.toString()?.toRequestBody("application/json".toMediaType()))
        val cookies = CookieManager.getInstance()
        cookies.getCookie(target.toString())?.let { request.header("Cookie", it) }
        csrf?.let { request.header("X-CSRF-Token", it) }
        http.newCall(request.build()).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) throw SourceAdminException(response.code,
                runCatching { JSONObject(text).getString("message") }.getOrDefault("HTTP ${response.code}"))
            response.headers.values("Set-Cookie").forEach { cookies.setCookie(target.toString(), it) }
            text
        }
    }
}
