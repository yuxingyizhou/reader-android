package top.yuxingyizhou.reader

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/** One authenticated transfer. The store owns and removes the temporary file. */
internal class OnlinePreview(
    scope: CoroutineScope, store: ReaderStore, private val api: ReaderApi,
    private val selection: ReadingSelection
) {
    private val ready = CompletableDeferred<File>()
    @Volatile var progress: ((Float) -> Unit)? = null
    private val transfer = scope.launch {
        try {
            store.withOnlineBook(api, selection, { progress?.invoke(it) }) {
                ready.complete(it)
                awaitCancellation()
            }
        } catch (e: Exception) {
            ready.completeExceptionally(e)
        }
    }
    private val expiry = scope.launch {
        delay(60_000)
        close()
    }

    fun matches(session: ReaderApi, target: ReadingSelection) =
        transfer.isActive && api === session && target.book.owner == selection.book.owner &&
            target.book.bookId == selection.book.bookId && target.remote == selection.remote

    suspend fun consume(report: (Float) -> Unit, display: suspend (File) -> Unit) {
        expiry.cancel()
        progress = report
        try {
            display(ready.await())
        } finally {
            close()
        }
    }

    fun close() {
        progress = null
        expiry.cancel()
        transfer.cancel()
    }
}
