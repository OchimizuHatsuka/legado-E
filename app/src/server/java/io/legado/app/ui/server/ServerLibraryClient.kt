package io.legado.app.ui.server

import io.legado.app.BuildConfig
import io.legado.app.R
import androidx.annotation.Keep
import io.legado.app.utils.GSON
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.callbackFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import splitties.init.appCtx
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class ServerConnection(
    val url: String,
    val instanceId: String,
    val token: String,
)

@Keep internal data class ServerBook(
    val name: String,
    val author: String,
    val shelfId: String,
    val sourceId: String,
    val bookUrl: String,
    val chapterIndex: Int,
    val bookType: Int,
    val sourceVersion: Long,
    val completed: Boolean = false,
    val groupIds: List<Long> = emptyList(),
    val groupNames: List<String> = emptyList(),
    val variable: String? = null,
    val bookKind: String? = null,
    val coverUrl: String? = null,
    val totalChapters: Int = 0,
    val lastReadAt: Long = 0,
) {
    val isManga: Boolean
        get() = bookType and ServerLibraryClient.IMAGE_TYPE != 0 || bookType and (4 or 32) == 0 && bookKind == "comic"
    val playbackMedium: String?
        get() = when {
            isManga -> null
            bookType and 32 != 0 -> "audio"
            bookType and 4 != 0 -> "video"
            bookKind == "audio" -> "audio"
            else -> null
        }
}

@Keep internal data class ServerChapter(val url: String, val title: String)

internal class ServerClientException(val messageId: Int, val status: Int? = null) : IOException(appCtx.getString(messageId))

internal class ServerLibraryClient {
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun pair(address: String, code: String, allowHttp: Boolean): ServerConnection = withContext(Dispatchers.IO) {
        val url = address.trim().toHttpUrlOrNull()
        if (url == null || url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null ||
            url.fragment != null || (!url.isHttps && !(BuildConfig.DEBUG && allowHttp))) {
            throw ServerClientException(R.string.server_invalid_address)
        }
        if (!PAIRING_CODE.matches(code)) throw ServerClientException(R.string.server_invalid_code)
        val instanceId = instanceId(url)
        val pairing = JSONObject().put("instanceId", instanceId).put("code", code)
        val credentials = JSONObject(request(url, "api/devices/redeem", pairing))
        ServerConnection(url.toString(), instanceId, credentials.getString("token"))
    }

    suspend fun bookshelf(connection: ServerConnection): List<ServerBook> = withContext(Dispatchers.IO) {
        val url = connection.url.toHttpUrlOrNull() ?: throw ServerClientException(R.string.server_invalid_address)
        if (instanceId(url) != connection.instanceId) throw ServerClientException(R.string.server_revoked)
        val books = JSONArray(request(url, "api/bookshelf", token = connection.token))
        List(books.length()) { index ->
            val item = books.getJSONObject(index)
            parseShelfBook(item)
        }
    }

    fun search(connection: ServerConnection, keyword: String, sourceIds: List<String> = emptyList(), groups: List<String> = emptyList()) = callbackFlow<ServerSearchEvent> {
        val url = connection.url.toHttpUrlOrNull()!!
        val socket = http.newWebSocket(Request.Builder().url(endpoint(url, "api/search/stream"))
            .header("Authorization", "Bearer ${connection.token}").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val payload = JSONObject().put("keyword", keyword)
                if (sourceIds.isNotEmpty()) payload.put("sourceIds", JSONArray(sourceIds))
                if (groups.isNotEmpty()) payload.put("groups", JSONArray(groups))
                webSocket.send(payload.toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val value = JSONObject(text)
                    when (value.optString("type")) {
                        "results" -> trySendBlocking(ServerSearchEvent(value.getJSONArray("results").mapObjects(::parseResult)))
                        "start", "progress" -> trySend(ServerSearchEvent(total = value.optInt("totalSources"), completed = value.optInt("completedSources")))
                        "done" -> { webSocket.close(1000, null); close() }
                        "error" -> close(IOException(value.optString("message")))
                    }
                } catch (error: JSONException) { close(error) }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { if (code == 1000) close() else close(IOException(reason)) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { close(t) }
        })
        awaitClose { socket.cancel() }
    }

    suspend fun discoverySources(connection: ServerConnection): List<ServerDiscoverySource> = libraryRequest(connection, "api/explore/sources")
        .let(::JSONArray).mapObjects { ServerDiscoverySource(it.getString("id"), it.getString("name"), it.textOrNull("group")) }

    suspend fun searchSources(connection: ServerConnection): List<io.legado.app.data.entities.BookSourcePart> =
        JSONObject(libraryRequest(connection, "api/sources/picker")).getJSONArray("items").mapObjects { source ->
            io.legado.app.data.entities.BookSourcePart(bookSourceUrl = source.getString("id"),
                bookSourceName = source.getString("name"), bookSourceGroup = source.textOrNull("group"))
        }

    suspend fun discovery(connection: ServerConnection, source: String): List<ServerCategory> {
        val data = JSONObject(libraryRequest(connection, "api/explore/categories", query = mapOf("sourceId" to source)))
        return data.getJSONArray("categories").mapObjects(::parseCategory)
    }

    suspend fun discoveryAction(connection: ServerConnection, source: String, row: ServerCategory, value: String) {
        val reply = JSONObject(libraryRequest(connection, "api/explore/action", JSONObject().put("action", row.action).put("infoMap", JSONObject().put(row.title, value)),
            query = mapOf("sourceId" to source)))
        if (!reply.optBoolean("success")) throw IOException(reply.optString("error").ifBlank { appCtx.getString(R.string.server_request_failed) })
    }

    suspend fun discoverBooks(connection: ServerConnection, source: String, category: String, page: Int): List<ServerSearchResult> =
        JSONArray(libraryRequest(connection, "api/explore/books", query = mapOf("sourceId" to source, "url" to category, "page" to page.toString())))
            .mapObjects(::parseResult)

    suspend fun details(connection: ServerConnection, result: ServerSearchResult, shelfId: String? = null): JSONObject = withContext(Dispatchers.IO) {
        val payload = JSONObject().put("sourceId", result.sourceId).put("bookUrl", result.bookUrl).put("shelfId", shelfId)
        JSONObject(readWithInteraction(connection, "api/books/details", payload, true))
    }

    suspend fun addBook(connection: ServerConnection, result: ServerSearchResult, details: JSONObject): ServerBook =
        parseShelfBook(JSONObject(libraryRequest(connection, "api/bookshelf", shelfPayload(result, details))))

    suspend fun switchSource(connection: ServerConnection, old: ServerBook, result: ServerSearchResult, details: JSONObject): ServerBook =
        parseShelfBook(JSONObject(libraryRequest(connection, "api/bookshelf/switch-source", JSONObject().put("oldSourceId", old.sourceId)
            .put("oldBookUrl", old.bookUrl).put("book", shelfPayload(result, details)))))

    private fun shelfPayload(item: ServerSearchResult, details: JSONObject) = JSONObject()
        .put("sourceId", item.sourceId).put("bookUrl", item.bookUrl).put("name", details.optString("name").ifBlank { item.name })
        .put("author", details.textOrNull("author") ?: item.author).put("tocUrl", details.optString("tocUrl").ifBlank { item.bookUrl })
        .put("coverUrl", details.textOrNull("coverUrl") ?: item.coverUrl).put("bookKind", details.textOrNull("bookKind"))

    suspend fun removeBook(connection: ServerConnection, book: ServerBook) {
        libraryRequest(connection, "api/bookshelf", method = "DELETE", query = mapOf("sourceId" to book.sourceId, "bookUrl" to book.bookUrl))
    }

    suspend fun setCompleted(connection: ServerConnection, book: ServerBook, completed: Boolean) {
        libraryRequest(connection, "api/bookshelf/status", book.identity().put("completed", completed), "PUT")
    }

    suspend fun updateBook(connection: ServerConnection, book: ServerBook, name: String, author: String, variable: String) {
        libraryRequest(connection, "api/bookshelf/info", book.identity().put("name", name).put("author", author)
            .put("customVariable", variable), "PUT")
    }

    suspend fun groups(connection: ServerConnection): List<ServerGroup> = JSONArray(libraryRequest(connection, "api/bookshelf/groups"))
        .mapObjects { ServerGroup(it.getLong("id"), it.getString("name"), it.optBoolean("isPrivate")) }

    suspend fun createGroup(connection: ServerConnection, name: String) { libraryRequest(connection, "api/bookshelf/groups", JSONObject().put("name", name)) }
    suspend fun renameGroup(connection: ServerConnection, group: ServerGroup, name: String) {
        libraryRequest(connection, "api/bookshelf/groups/rename", JSONObject().put("oldName", group.name).put("newName", name), "PUT")
    }
    suspend fun groupPrivacy(connection: ServerConnection, group: ServerGroup) {
        libraryRequest(connection, "api/bookshelf/groups/privacy", JSONObject().put("name", group.name).put("isPrivate", !group.hidden), "PUT")
    }
    suspend fun orderGroups(connection: ServerConnection, groups: List<ServerGroup>) {
        libraryRequest(connection, "api/bookshelf/groups/order", JSONObject().put("groupNames", JSONArray(groups.map { it.name })), "PUT")
    }
    suspend fun deleteGroup(connection: ServerConnection, group: ServerGroup) {
        libraryRequest(connection, "api/bookshelf/groups", method = "DELETE", query = mapOf("name" to group.name))
    }
    suspend fun setGroups(connection: ServerConnection, book: ServerBook, ids: Collection<Long>) {
        libraryRequest(connection, "api/bookshelf/group", book.identity().put("groupIds", JSONArray(ids)), "PUT")
    }

    suspend fun bookmarks(connection: ServerConnection, shelfId: String): List<ServerBookmark> = JSONObject(libraryRequest(connection, "api/bookmarks", query = mapOf("shelfId" to shelfId)))
        .getJSONArray("items").mapObjects { GSON.fromJson(it.toString(), ServerBookmark::class.java) }
    suspend fun bookmarkBooks(connection: ServerConnection): List<ServerBookmarkBook> = JSONObject(libraryRequest(connection, "api/bookmarks/overview"))
        .getJSONArray("items").mapObjects { GSON.fromJson(it.toString(), ServerBookmarkBook::class.java) }
    suspend fun bookmarks(connection: ServerConnection, book: ServerBookmarkBook): List<ServerBookmark> =
        if (book.shelfId != null) bookmarks(connection, book.shelfId) else JSONObject(libraryRequest(connection, "api/bookmarks", query = mapOf("bookName" to book.bookName, "bookAuthor" to book.bookAuthor.orEmpty())))
            .getJSONArray("items").mapObjects { GSON.fromJson(it.toString(), ServerBookmark::class.java) }
    suspend fun addBookmark(connection: ServerConnection, book: ServerBook, chapter: ServerChapter, index: Int, position: Int, anchor: NovelAnchor, note: String) {
        libraryRequest(connection, "api/bookmarks", JSONObject().put("shelfId", book.shelfId).put("bookName", book.name)
            .put("chapterUrl", chapter.url).put("chapterName", chapter.title).put("chapterIndex", index).put("chapterPos", position)
            .put("anchor", JSONObject(GSON.toJson(anchor))).put("bookText", anchor.quote).put("content", note))
    }

    suspend fun editBookmark(connection: ServerConnection, bookmark: ServerBookmark, note: String, text: String? = null) {
        val payload = JSONObject().put("content", note)
        text?.let { payload.put("bookText", it) }
        libraryRequest(connection, "api/bookmarks/${bookmark.id}", payload, "PUT")
    }
    suspend fun deleteBookmark(connection: ServerConnection, bookmark: ServerBookmark) {
        libraryRequest(connection, "api/bookmarks/${bookmark.id}", method = "DELETE")
    }

    private suspend fun libraryRequest(connection: ServerConnection, path: String, payload: JSONObject? = null,
                                       method: String = if (payload == null) "GET" else "POST", query: Map<String, String> = emptyMap()) = withContext(Dispatchers.IO) {
        execute(connection.url.toHttpUrlOrNull()!!, path, payload, connection.token, query, method).use { response ->
            if (!response.isSuccessful) throw requestFailure(response.code, path, connection.token)
            response.body.string()
        }
    }

    private fun parseResult(item: JSONObject) = ServerSearchResult(item.getString("sourceId"), item.getString("bookUrl"),
        item.getString("name"), item.textOrNull("author"), item.textOrNull("coverUrl"), item.textOrNull("intro"), item.textOrNull("latestChapterTitle"))

    private fun parseCategory(item: JSONObject): ServerCategory = ServerCategory(item.getString("title"), item.textOrNull("url"),
        item.textOrNull("action"), item.textOrNull("default"), item.optJSONArray("chars")?.mapStrings().orEmpty(),
        item.optJSONArray("subCategories")?.mapObjects(::parseCategory).orEmpty(), item.optString("type"), item.textOrNull("displayLabel"),
        item.optJSONObject("style")?.let { style ->
            io.legado.app.data.entities.rule.FlexChildStyle(
                style.optDouble("layout_flexGrow", 0.0).toFloat(), style.optDouble("layout_flexShrink", 1.0).toFloat(),
                style.optString("layout_alignSelf", "auto"), style.optDouble("layout_flexBasisPercent", -1.0).toFloat(),
                style.optBoolean("layout_wrapBefore"), style.optString("layout_justifySelf", "auto"),
            )
        })

    private fun parseShelfBook(item: JSONObject) = ServerBook(
        item.getString("name"), item.textOrNull("author").orEmpty(), item.optString("shelfId"), item.getString("sourceId"),
        item.getString("bookUrl"), item.optInt("chapterIndex"), item.optInt("bookType", 8), item.optLong("sourceVersion"),
        item.optBoolean("completed"), item.optJSONArray("groupIds")?.let { ids -> List(ids.length()) { ids.getLong(it) } }.orEmpty(),
        item.optJSONArray("groupNames")?.mapStrings().orEmpty(), item.textOrNull("variable"), item.textOrNull("bookKind"),
        item.textOrNull("coverUrl"), item.optInt("totalChapters"), item.optLong("lastReadAt"),
    )

    private fun JSONObject.textOrNull(key: String): String? = optString(key).takeUnless { it.isBlank() || it == "null" }
    private fun JSONArray.mapStrings() = List(length()) { getString(it) }
    private fun <T> JSONArray.mapObjects(transform: (JSONObject) -> T) = List(length()) { transform(getJSONObject(it)) }

    suspend fun chapters(connection: ServerConnection, book: ServerBook, interactive: Boolean, manga: Boolean = false, playback: Boolean = false): List<ServerChapter> = withContext(Dispatchers.IO) {
        val payload = book.identity()
        if (book.shelfId.isBlank()) {
            payload.remove("shelfId")
            payload.put("preview", true)
        }
        val result = JSONObject(readWithInteraction(connection, "api/books/chapters", payload, interactive))
        val type = result.optInt("bookType", 8)
        if (manga) {
            if (!book.isManga && (type and IMAGE_TYPE) == 0) throw ServerClientException(R.string.server_manga_invalid)
        } else if (!playback && type and MEDIA_TYPES != 0) throw ServerClientException(R.string.server_only_novels)
        val chapters = result.getJSONArray("chapters")
        if (chapters.length() == 0) throw ServerClientException(R.string.server_empty_toc)
        List(chapters.length()) { index ->
            val chapter = chapters.getJSONObject(index)
            ServerChapter(chapter.getString("url"), chapter.getString("title"))
        }
    }

    suspend fun mangaManifest(connection: ServerConnection, book: ServerBook, chapter: ServerChapter): ServerMangaManifest {
        val payload = book.identity().put("chapterUrl", chapter.url)
        val manifest = JSONObject(libraryRequest(connection, "api/books/images/manifest", payload))
        val images = manifest.getJSONArray("images").mapObjects { image ->
            ServerMangaImage(image.getString("key"), image.getInt("index"), image.optInt("width"), image.optInt("height"))
        }.sortedBy { it.index }
        if (images.isEmpty()) throw ServerClientException(R.string.server_manga_empty)
        return ServerMangaManifest(manifest.getString("revision"), images)
    }

    suspend fun mangaImage(connection: ServerConnection, key: String): ByteArray = withContext(Dispatchers.IO) {
        if (!MANGA_IMAGE_KEY.matches(key)) throw ServerClientException(R.string.server_invalid_response)
        execute(connection.url.toHttpUrlOrNull()!!, "api/images/$key", token = connection.token).use { response ->
            if (!response.isSuccessful) throw requestFailure(response.code, "api/images", connection.token)
            limitedImage(response) ?: throw ServerClientException(R.string.server_invalid_response)
        }
    }

    suspend fun content(connection: ServerConnection, book: ServerBook, chapterUrl: String, interactive: Boolean): ServerBody = withContext(Dispatchers.IO) {
        val payload = book.identity().put("chapterUrl", chapterUrl)
        if (book.shelfId.isBlank()) {
            payload.remove("shelfId")
            payload.put("preview", true)
        }
        val result = JSONObject(readWithInteraction(connection, "api/books/content", payload, interactive))
        if (result.optString("contentType", "text") != "text") throw ServerClientException(R.string.server_only_novels)
        if ((result.optJSONArray("hostActions")?.length() ?: 0) > 0) throw ServerClientException(R.string.server_source_action_required)
        val text = result.getString("content").takeIf { it.isNotBlank() } ?: throw ServerClientException(R.string.server_invalid_response)
        ServerBody(text, result.getString("contentRevision"))
    }

    suspend fun progress(connection: ServerConnection, book: ServerBook, manga: Boolean = false, medium: String = if (manga) "manga" else "novel"): ServerNovelState = withContext(Dispatchers.IO) {
        val json = request(connection.url.toHttpUrlOrNull()!!, "api/bookshelf/${book.shelfId}/$medium-progress", token = connection.token)
        GSON.fromJson(json, ServerNovelState::class.java)
    }

    suspend fun saveProgress(connection: ServerConnection, shelfId: String, position: NovelWrite): NovelReply = withContext(Dispatchers.IO) {
        val medium = position.medium ?: if (position.manga != null) "manga" else "novel"
        val payload = JSONObject(GSON.toJson(position)).apply { remove("medium") }
        execute(connection.url.toHttpUrlOrNull()!!, "api/bookshelf/$shelfId/$medium-progress", payload, connection.token, method = "PUT").use {
            if (!it.isSuccessful && it.code != 409) throw ServerClientException(R.string.server_request_failed, it.code)
            GSON.fromJson(it.body.string(), NovelReply::class.java)
        }
    }

    suspend fun playbackItems(connection: ServerConnection, book: ServerBook, chapter: ServerChapter, index: Int): List<androidx.media3.common.MediaItem> {
        val payload = book.identity().put("chapterUrl", chapter.url).put("chapterIndex", index)
        val video = book.playbackMedium == "video"
        if (video) payload.remove("chapterIndex")
        val manifest = withContext(Dispatchers.IO) {
            JSONObject(readWithInteraction(connection, if (video) "api/books/video" else "api/books/audio", payload, true))
        }
        val base = connection.url.toHttpUrlOrNull()!!
        fun item(key: String, path: String, mime: String? = null): androidx.media3.common.MediaItem {
            if (!MANGA_IMAGE_KEY.matches(key) || !path.startsWith("/api/")) throw ServerClientException(R.string.server_invalid_response)
            val resolved = base.resolve(path) ?: throw ServerClientException(R.string.server_invalid_response)
            val url = resolved.newBuilder().encodedPath(base.encodedPath.trimEnd('/') + resolved.encodedPath).build().toString()
            return androidx.media3.common.MediaItem.Builder().setMediaId(key).setUri(url).setMimeType(mime)
                .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setTitle(chapter.title).setAlbumTitle(book.name).build()).build()
        }
        return if (video) listOf(item(manifest.getString("key"), manifest.getString("path"), manifest.textOrNull("mimeType")))
        else manifest.getJSONArray("tracks").mapObjects { track -> track }.sortedBy { it.optInt("segmentIndex") }.map {
            val key = it.getString("key")
            item(key, "/api/audio/$key")
        }
    }

    suspend fun downloadTrack(connection: ServerConnection, item: androidx.media3.common.MediaItem, save: (java.io.InputStream) -> Long): Long = withContext(Dispatchers.IO) {
        val base = connection.url.toHttpUrlOrNull()!!
        val url = item.localConfiguration?.uri?.toString()?.toHttpUrlOrNull() ?: throw ServerClientException(R.string.server_invalid_response)
        val relative = url.encodedPath.removePrefix(base.encodedPath.trimEnd('/'))
        if (url.scheme != base.scheme || url.host != base.host || url.port != base.port ||
            !(relative.startsWith("/api/audio/") || relative.startsWith("/api/media/device/"))) {
            throw ServerClientException(R.string.server_invalid_response)
        }
        http.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${connection.token}").build()).execute().use { response ->
            if (!response.isSuccessful) throw requestFailure(response.code, relative, connection.token)
            val type = response.body.contentType()?.toString().orEmpty().lowercase()
            if (!(type.startsWith("audio/") || type.startsWith("video/") || type == "application/octet-stream")) {
                throw ServerClientException(R.string.server_playback_offline_format)
            }
            response.body.byteStream().use(save)
        }
    }

    suspend fun uploadLocalBook(connection: ServerConnection, resolver: android.content.ContentResolver, uri: android.net.Uri, name: String) = withContext(Dispatchers.IO) {
        val maximum = 20 * 1024 * 1024
        val bytes = resolver.openInputStream(uri)?.use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > maximum) throw ServerClientException(R.string.server_local_size)
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } ?: throw ServerClientException(R.string.server_invalid_response)
        val body = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart("file", name, bytes.toRequestBody("application/octet-stream".toMediaType())).build()
        val path = "api/bookshelf/import-local"
        val request = Request.Builder().url(endpoint(connection.url.toHttpUrlOrNull()!!, path))
            .header("Authorization", "Bearer ${connection.token}").post(body).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw requestFailure(response.code, path, connection.token)
            val summary = JSONObject(response.body.string())
            if (summary.optInt("imported") != 1) throw IOException(summary.optJSONArray("results")?.optJSONObject(0)?.optString("error"))
        }
    }

    suspend fun illustration(connection: ServerConnection, book: ServerBook, chapterUrl: String, src: String): ByteArray? = withContext(Dispatchers.IO) {
        val query = mapOf("shelfId" to book.shelfId, "sourceId" to book.sourceId, "bookUrl" to book.bookUrl,
            "chapterUrl" to chapterUrl, "url" to src)
        execute(connection.url.toHttpUrlOrNull()!!, "api/books/images/illustration", token = connection.token, query = query).use { response ->
            if (response.isSuccessful) limitedImage(response) else null
        }
    }

    private fun limitedImage(response: Response): ByteArray? {
        if (!response.header("Content-Type").orEmpty().startsWith("image/")) return null
        val source = response.body.source()
        return if (source.request(MAX_IMAGE_BYTES + 1)) null else source.readByteArray()
    }

    private fun ServerBook.identity(): JSONObject = JSONObject().put("shelfId", shelfId).put("sourceId", sourceId).put("bookUrl", bookUrl)

    private suspend fun readWithInteraction(connection: ServerConnection, path: String, payload: JSONObject, interactive: Boolean): String {
        val base = connection.url.toHttpUrlOrNull()!!
        var resume = "auto"
        repeat(4) { attempt ->
            val interaction = execute(base, path, payload, connection.token, readingTicket = resume).use { response ->
                if (response.isSuccessful) return response.body.string()
                if (response.code != 409) throw requestFailure(response.code, path, connection.token)
                val result = JSONObject(response.body.string())
                result.optJSONObject("interaction")?.takeIf { result.optString("code") == "reading_interaction_required" }
                    ?: throw ServerClientException(R.string.server_source_action_required, response.code)
            }
            val id = interaction.getString("id")
            if (!READING_TICKET.matches(id)) throw ServerClientException(R.string.server_invalid_response)
            val endpoint = "api/books/reading-interactions/$id"
            try {
                if (!interactive || attempt == 3) throw ServerClientException(R.string.server_source_action_required, 409)
                val rawPath = interaction.getString("pagePath")
                val pathUrl = base.resolve(rawPath)?.takeIf {
                    rawPath.startsWith("/api/sources/") && it.scheme == base.scheme && it.host == base.host && it.port == base.port &&
                        it.encodedPath.matches(READING_PAGE)
                } ?: throw ServerClientException(R.string.server_invalid_response)
                val pageUrl = pathUrl.newBuilder().encodedPath(base.encodedPath.removeSuffix("/") + pathUrl.encodedPath).build()
                val title = interaction.optString("title").takeUnless { it == "null" }
                ServerReadingInteraction.show(ServerReadingPage(pageUrl, title, interaction.optBoolean("captureBody"))) { body ->
                    withContext(Dispatchers.IO) { request(base, "$endpoint/complete", JSONObject().put("body", body), connection.token) }
                }
                resume = id
            } catch (error: Exception) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { execute(base, endpoint, token = connection.token, method = "DELETE").close() }
                }
                throw error
            }
        }
        throw ServerClientException(R.string.server_source_action_required, 409)
    }

    private fun instanceId(url: HttpUrl): String {
        val info = try {
            JSONObject(request(url, "api/devices/capabilities"))
        } catch (_: JSONException) {
            throw ServerClientException(R.string.server_unsupported)
        }
        val features = info.optJSONArray("features")
        val instance = info.optString("instanceId")
        if (info.optInt("protocolVersion") != 1 || instance.isBlank() || features == null ||
            (0 until features.length()).none { features.optString(it) == "bookshelf" }) {
            throw ServerClientException(R.string.server_unsupported)
        }
        return instance
    }

    private fun request(base: HttpUrl, path: String, json: JSONObject? = null, token: String? = null): String {
        return execute(base, path, json, token).use { response ->
            if (!response.isSuccessful) throw requestFailure(response.code, path, token)
            response.body.string()
        }
    }

    private fun requestFailure(status: Int, path: String, token: String?): ServerClientException = ServerClientException(when {
        status == 401 && token != null -> R.string.server_revoked
        status == 400 && path == "api/devices/redeem" -> R.string.server_invalid_code
        status == 404 && path == "api/devices/capabilities" -> R.string.server_unsupported
        status == 404 && path.startsWith("api/books/") -> R.string.server_book_changed
        else -> R.string.server_request_failed
    }, status)

    private fun execute(base: HttpUrl, path: String, json: JSONObject? = null, token: String? = null,
                        query: Map<String, String> = emptyMap(), method: String = if (json == null) "GET" else "POST",
                        readingTicket: String? = null): Response {
        val url = endpoint(base, path).newBuilder().apply { query.forEach { (key, value) -> addQueryParameter(key, value) } }.build()
        val builder = Request.Builder().url(url)
        builder.method(method, json?.toString()?.toRequestBody(JSON))
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (readingTicket != null) builder.header("X-Legado-Reading-Interaction", readingTicket)
        return http.newCall(builder.build()).execute()
    }

    private fun endpoint(base: HttpUrl, path: String): HttpUrl = base.newBuilder()
        .encodedPath("${base.encodedPath.removeSuffix("/")}/$path").build()

    companion object {
        private val PAIRING_CODE = Regex("[A-Za-z0-9_-]{22}")
        private val READING_TICKET = Regex("[0-9a-f-]{36}")
        private val READING_PAGE = Regex("/api/sources/[^/]+/browser/page")
        private val MANGA_IMAGE_KEY = Regex("[0-9a-f]{64}")
        private val JSON = "application/json; charset=utf-8".toMediaType()
        internal const val MEDIA_TYPES = 4 or 32 or 64 or 128
        internal const val IMAGE_TYPE = 64
        private const val MAX_IMAGE_BYTES = 5L * 1024 * 1024
    }
}
