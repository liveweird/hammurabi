package ch.nokillswit.adrs

import ch.nokillswit.infra.db.nowMillis
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.jvm.javaio.toOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** How many ADRs the bulk export reads (and holds in memory) at a time. */
internal const val EXPORT_BATCH_SIZE = 25

/** What the watchdog cancels the stream with: the archive ran past `adrs.export.deadlineSeconds` (a stalled reader, or a stalled read). */
internal class ExportDeadlineException(deadlineMillis: Long) :
    RuntimeException("The export ran past its ${deadlineMillis / MILLIS} s deadline")

private const val MILLIS = 1000L

/**
 * [writeArchive] on a blocking IO thread under a WATCHDOG: when [deadlineMillis] passes it calls [onDeadline] (the audit), cancels the
 * channel with an [ExportDeadlineException] (a write parked behind a reader that stopped reading fails, so the blocked thread is freed,
 * and the engine drops the connection without a clean end) and cancels the writer (a batch read that stalled is a suspension point), then
 * throws that exception. A reader that never reads would otherwise hold its slot, and a blocking IO thread, for ever.
 */
internal suspend fun ByteWriteChannel.writeArchiveWithin(
    deadlineMillis: Long,
    rows: List<AdrExportRow>,
    exports: AdrExportService,
    exportedOn: LocalDate,
    onDeadline: () -> Unit,
) {
    val channel = this
    val expired = AtomicBoolean(false)
    coroutineScope {
        val writer = launch(Dispatchers.IO) { channel.writeArchive(rows, exports, exportedOn) }
        val watchdog = launch {
            delay(deadlineMillis)
            expired.set(true)
            onDeadline()
            val cause = ExportDeadlineException(deadlineMillis)
            channel.cancel(cause)
            writer.cancel(CancellationException("The export ran past its deadline", cause))
        }
        writer.join()
        watchdog.cancel()
    }
    if (expired.get()) throw ExportDeadlineException(deadlineMillis)
}

/**
 * One file per ADR (`ADR-0042-slug.md`) and, last, the `index.md` of what was actually written (an ADR deleted meanwhile is skipped).
 * Only a COMPLETE archive is finished: when a batch fails the channel is cancelled with the cause (the engine then drops the connection
 * without a clean end, so the client's download fails) and the zip is never finished, so no central directory is ever written. A
 * `use {}` here would finish it on the way out and serve a valid-looking archive of the batches before the failure.
 */
internal suspend fun ByteWriteChannel.writeArchive(rows: List<AdrExportRow>, exports: AdrExportService, exportedOn: LocalDate) {
    val zip = ZipOutputStream(toOutputStream())
    try {
        val written = mutableListOf<AdrIndexEntry>()
        for (batch in rows.chunked(EXPORT_BATCH_SIZE)) {
            for (document in exports.documents(batch.map { it.id })) {
                zip.addFile(adrExportFileName(document.number, document.name), renderAdrMarkdown(document, exportedOn), document.updatedAt)
                written += AdrIndexEntry(document.number, document.name, document.status)
            }
            zip.flush()
        }
        zip.addFile("index.md", renderAdrIndex(written, exportedOn), nowMillis())
    } catch (failure: Throwable) {
        cancel(failure)
        // Releases the deflater; the cancelled channel refuses the bytes `close` would write, which is the point.
        val _ = runCatching { zip.close() } // best-effort: the original failure is the one that propagates
        throw failure
    }
    zip.close()
}

private fun ZipOutputStream.addFile(name: String, text: String, modifiedAt: Long) {
    putNextEntry(ZipEntry(name).apply { time = modifiedAt })
    write(text.toByteArray(Charsets.UTF_8))
    closeEntry()
}
