package io.legado.app.ui.book.source.edit

import io.legado.app.data.entities.BookSource

/** Binds the original source form to a remote administrator session. */
internal interface RemoteSourceEditor {
    suspend fun load(): BookSource?
    suspend fun save(source: BookSource)
    fun groups(): List<String>

    companion object { const val EXTRA = "remoteSourceEditor" }
}
