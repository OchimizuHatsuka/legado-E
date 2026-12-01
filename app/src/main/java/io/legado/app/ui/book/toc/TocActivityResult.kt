package io.legado.app.ui.book.toc

import android.app.Activity.RESULT_OK
import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContract
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.IntentData
import java.util.UUID

class TocActivityResult : ActivityResultContract<String, Array<Any>?>() {

    override fun createIntent(context: Context, input: String): Intent {
        return Intent(context, TocActivity::class.java)
            .putExtra("bookUrl", input)
    }

    override fun parseResult(resultCode: Int, intent: Intent?): Array<Any>? {
        if (resultCode == RESULT_OK) {
            intent?.let {
                return arrayOf(
                    it.getIntExtra("index", 0),
                    it.getIntExtra("chapterPos", 0),
                    it.getBooleanExtra("chapterChanged", false),
                    it.getIntExtra("durVolumeIndex", 0),
                    it.getIntExtra("chapterInVolumeIndex", 0),
                    it.getLongExtra("remoteBookmark", -1L),
                )
            }
        }
        return null
    }
}

/** A chapter-only directory for media whose manifest belongs to the server. */
internal data class RemoteMediaDirectory(val book: Book, val chapters: List<BookChapter>)

internal class RemoteMediaTocResult : ActivityResultContract<RemoteMediaDirectory, Int?>() {
    override fun createIntent(context: Context, input: RemoteMediaDirectory): Intent = Intent(context, TocActivity::class.java)
        .putExtra("remoteMediaDirectory", IntentData.put(UUID.randomUUID().toString(), input))

    override fun parseResult(resultCode: Int, intent: Intent?): Int? =
        intent?.takeIf { resultCode == RESULT_OK && it.hasExtra("index") }?.getIntExtra("index", 0)
}
