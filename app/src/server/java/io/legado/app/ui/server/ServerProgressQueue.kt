package io.legado.app.ui.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal object ServerProgressQueue {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transfers = Mutex()
    private val retries = ConcurrentHashMap.newKeySet<String>()

    suspend fun flush(client: ServerLibraryClient, storage: ServerReadingStorage, connection: ServerConnection, shelfId: String): NovelReply? = transfers.withLock {
        var last: NovelReply? = null
        while (true) {
            val queue = storage.pending(connection, shelfId) ?: return@withLock last
            queue.conflict?.let { return@withLock NovelReply(it, false, null) }
            val response = try { client.saveProgress(connection, shelfId, queue.head) }
            catch (error: IOException) {
                if (error is ServerClientException && error.status?.let { it in 400..499 } == true) throw error
                return@withLock last
            }
            storage.amend(connection, shelfId) { current ->
                if (current?.head?.operationId != queue.head.operationId) return@amend current
                if (!response.applied) return@amend current.copy(conflict = response.state)
                val tail = current.tail ?: return@amend null
                val predecessor = current.head
                val next = if (tail.sourceVersion == predecessor.sourceVersion && tail.expectedVersion == predecessor.expectedVersion) {
                    tail.copy(expectedVersion = response.acknowledgedVersion ?: tail.expectedVersion)
                } else tail
                NovelQueue(next)
            }
            if (!response.applied) return@withLock response
            last = response
        }
        @Suppress("UNREACHABLE_CODE")
        last
    }

    fun retry(connection: ServerConnection, shelfId: String, attempt: suspend () -> Boolean) {
        val key = "${connection.instanceId}/$shelfId"
        if (!retries.add(key)) return
        scope.launch {
            try {
                for (seconds in listOf(2L, 4L, 8L, 16L, 32L)) {
                    delay(seconds * 1000)
                    if (attempt()) break
                }
            } catch (_: IOException) {
                // A rejected or revoked device needs a new session before retrying.
            } finally {
                retries.remove(key)
            }
        }
    }
}
