package io.legado.app.ui.server

import android.content.Context
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import io.legado.app.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

internal class ServerLibraryActions(
    private val context: Context,
    private val scope: CoroutineScope,
    private val client: ServerLibraryClient,
    private val connection: ServerConnection,
    private val changed: () -> Unit,
    private val switchSearch: (ServerBook) -> Unit,
    private val read: (ServerBook, ServerBookmark?) -> Unit,
) {
    private fun label(id: Int) = context.getString(id)

    private fun perform(block: suspend () -> Unit) = scope.launch {
        try { block() }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) { Toast.makeText(context, error.message ?: label(R.string.server_request_failed), Toast.LENGTH_LONG).show() }
    }

    fun preview(result: ServerSearchResult, switching: ServerBook? = null) = perform {
        val details = client.details(connection, result)
        AlertDialog.Builder(context).setTitle(details.optString("name", result.name))
            .setMessage(listOfNotNull(result.author, details.optString("intro").takeIf(String::isNotBlank)).joinToString("\n\n"))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(if (switching == null) R.string.server_add_book else R.string.server_switch_source) { _, _ ->
                perform {
                    if (switching == null) client.addBook(connection, result, details)
                    else client.switchSource(connection, switching, result, details)
                    changed()
                }
            }.show()
    }

    fun bookActions(book: ServerBook) {
        val entries = listOf(R.string.server_edit_book, R.string.server_groups,
            if (book.completed) R.string.server_mark_reading else R.string.server_mark_completed,
            R.string.server_switch_source, R.string.server_bookmarks, R.string.server_remove_book)
        choose(R.string.server_book_actions, entries.map(::label)) { index ->
            when (index) {
                0 -> editBook(book)
                1 -> memberships(book)
                2 -> perform { client.setCompleted(connection, book, !book.completed); changed() }
                3 -> switchSearch(book)
                4 -> perform { markList(client.bookmarks(connection, book.shelfId), book) { bookActions(book) } }
                5 -> confirm(R.string.server_remove_book, book.name) { perform { client.removeBook(connection, book); changed() } }
            }
        }
    }

    private fun editBook(book: ServerBook) {
        val name = input(R.string.server_book_name, book.name)
        val author = input(R.string.server_book_author, book.author)
        val variable = input(R.string.server_book_variable, runCatching { JSONObject(book.variable.orEmpty()).optString("custom") }.getOrDefault(""))
        val form = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(name); addView(author); addView(variable) }
        AlertDialog.Builder(context).setTitle(R.string.server_edit_book).setView(form).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val title = name.text.toString().trim()
                if (title.isNotBlank()) perform { client.updateBook(connection, book, title, author.text.toString(), variable.text.toString()); changed() }
            }.show()
    }

    fun memberships(book: ServerBook) = perform {
        val groups = client.groups(connection)
        val selected = book.groupIds.toMutableSet()
        AlertDialog.Builder(context).setTitle(R.string.server_groups)
            .setMultiChoiceItems(groups.map { it.name }.toTypedArray(), BooleanArray(groups.size) { groups[it].id in selected }) { _, index, enabled ->
                if (enabled) selected.add(groups[index].id) else selected.remove(groups[index].id)
            }.setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok) { _, _ ->
                perform { client.setGroups(connection, book, selected); changed() }
            }.show()
    }

    fun manageGroups(): Job = perform {
        val groups = client.groups(connection)
        choose(R.string.server_groups, listOf(label(R.string.server_create_group)) + groups.map { it.name }) { index ->
            if (index == 0) ask(R.string.server_create_group) { name -> perform { client.createGroup(connection, name); changed(); manageGroups() } }
            else {
                val group = groups[index - 1]
                val operations = listOf(R.string.server_rename_group, if (group.hidden) R.string.server_show_group else R.string.server_hide_group,
                    R.string.server_move_group_up, R.string.server_move_group_down, R.string.server_delete_group)
                choose(R.string.server_groups, operations.map(::label)) { action ->
                    val save: suspend () -> Unit = { changed(); manageGroups() }
                    when (action) {
                        0 -> ask(R.string.server_rename_group, group.name) { name -> perform { client.renameGroup(connection, group, name); save() } }
                        1 -> perform { client.groupPrivacy(connection, group); save() }
                        2, 3 -> {
                            val position = index - 1
                            val target = position + if (action == 2) -1 else 1
                            if (target in groups.indices) perform {
                                val ordered = groups.toMutableList(); ordered.add(target, ordered.removeAt(position))
                                client.orderGroups(connection, ordered); save()
                            }
                        }
                        4 -> confirm(R.string.server_delete_group, group.name) { perform { client.deleteGroup(connection, group); save() } }
                    }
                }
            }
        }
    }

    fun bookmarkOverview() = perform {
        val books = client.bookmarkBooks(connection)
        choose(R.string.server_bookmarks, books.map { listOfNotNull(it.bookName, it.bookAuthor, it.count.toString()).joinToString(" · ") }) { index ->
            val book = books[index]
            perform {
                val shelf = client.bookshelf(connection).let { items ->
                    if (book.shelfId != null) items.firstOrNull { it.shelfId == book.shelfId }
                    else items.singleOrNull { it.name == book.bookName && it.author == book.bookAuthor.orEmpty() }
                }
                markList(client.bookmarks(connection, book), shelf, ::bookmarkOverview)
            }
        }
    }

    private fun markList(marks: List<ServerBookmark>, book: ServerBook?, refresh: () -> Unit) {
        choose(R.string.server_bookmarks, marks.map { listOfNotNull(it.chapterName, it.content?.ifBlank { null }, it.bookText).joinToString(" · ") }) { index ->
            val mark = marks[index]
            val options = listOf(R.string.server_bookmark_open, R.string.server_bookmark_edit, R.string.server_bookmark_delete)
            choose(R.string.server_bookmarks, options.map(::label)) { action ->
                when (action) {
                    0 -> if (book != null) read(book, mark) else Toast.makeText(context, R.string.server_book_changed, Toast.LENGTH_SHORT).show()
                    1 -> ask(R.string.server_bookmark_edit, mark.content.orEmpty(), allowEmpty = true) { value ->
                        perform { client.editBookmark(connection, mark, value); refresh() }
                    }
                    2 -> confirm(R.string.server_bookmark_delete, mark.chapterName.orEmpty()) { perform { client.deleteBookmark(connection, mark); refresh() } }
                }
            }
        }
    }

    private fun choose(title: Int, items: List<String>, select: (Int) -> Unit) {
        val builder = AlertDialog.Builder(context).setTitle(title).setNegativeButton(android.R.string.cancel, null)
        if (items.isEmpty()) builder.setMessage(R.string.server_no_results)
        else builder.setItems(items.toTypedArray()) { _, index -> select(index) }
        builder.show()
    }

    private fun ask(title: Int, value: String = "", allowEmpty: Boolean = false, accept: (String) -> Unit) {
        val field = input(title, value)
        AlertDialog.Builder(context).setTitle(title).setView(field).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> field.text.toString().trim().takeIf { allowEmpty || it.isNotBlank() }?.let(accept) }.show()
    }

    private fun confirm(title: Int, description: String, accept: () -> Unit) {
        AlertDialog.Builder(context).setTitle(title).setMessage(description).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> accept() }.show()
    }

    private fun input(hint: Int, initial: String) = EditText(context).apply { setHint(hint); setText(initial); setSingleLine() }
}
