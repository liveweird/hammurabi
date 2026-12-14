package ch.nokillswit.adrs

import ch.nokillswit.infra.db.nowMillis
import ch.nokillswit.infra.time.MILLIS_PER_SECOND
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.jvm.javaio.toOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** How many ADRs the bulk export reads (and holds in memory) at a time. */
internal const val EXPORT_BATCH_SIZE = 25

/** What the watchdog cancels the stream with: the archive ran past `adrs.export.deadlineSeconds` (a stalled reader, or a stalled read). */
internal class ExportDeadlineException(deadlineMillis: Long) :
    RuntimeException("The export ran past its ${deadlineMillis / MILLIS_PER_SECOND} s deadline")

/** The one state of a stream: the writer claims [FINISHED], the watchdog claims [EXPIRED], whoever gets there first (a compareAndSet). */
private const val STREAMING = 0
private const val FINISHED = 1
private const val EXPIRED = 2

/**
 * [writeArchive] on a blocking IO thread under a WATCHDOG. One atomic state decides the stream's end: the writer claims `FINISHED` when
 * the archive is complete, the watchdog claims `EXPIRED` when [deadlineMillis] passes, and only the claimant acts, so a deadline that
 * loses the race to a finished archive neither audits nor cancels. The watchdog that wins CUTS FIRST - it cancels the channel with an
 * [ExportDeadlineException] (a write parked behind a reader that stopped reading fails, so the blocked thread is freed, and the engine
 * drops the connection without a clean end) and the writer (a stalled batch read is a suspension point) - and only then calls
 * [onDeadline] (the audit), so the cut never depends on the log call. A cut stream ENDS HERE, quietly: it returns normally (whatever the
 * writer failed with is the cut's own echo, and an ERROR "Unhandled exception" line is the 500 line, `observability.md`); the channel
 * is already cancelled, so the client sees a failed download, never a short archive. Any other failure still propagates.
 */
internal suspend fun ByteWriteChannel.writeArchiveWithin(
    deadlineMillis: Long,
    rows: List<AdrExportRow>,
    exports: AdrExportService,
    exportedOn: LocalDate,
    onDeadline: () -> Unit,
) {
    val channel = this
    val state = AtomicInteger(STREAMING)
    try {
        coroutineScope {
            val writer = launch(Dispatchers.IO) {
                channel.writeArchive(rows, exports, exportedOn)
                state.compareAndSet(STREAMING, FINISHED)
            }
            val watchdog = launch {
                delay(deadlineMillis)
                if (state.compareAndSet(STREAMING, EXPIRED)) {
                    channel.cancel(ExportDeadlineException(deadlineMillis))
                    writer.cancel(CancellationException("The export ran past its deadline"))
                    onDeadline()
                }
            }
            writer.join()
            watchdog.cancel()
        }
    } catch (failure: Throwable) {
        if (state.get() != EXPIRED) throw failure
        // The cut's own echo (the cancelled channel failing the writer): not the caller's cancellation, which still propagates.
        currentCoroutineContext().ensureActive()
    }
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
