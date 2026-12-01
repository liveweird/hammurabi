package ch.nokillswit.notifications

import ch.nokillswit.adrs.AdrService
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.MAX_WAIVERS_IN_FORCE
import ch.nokillswit.adrs.WaiverState
import ch.nokillswit.audit.audit
import ch.nokillswit.infra.db.active
import ch.nokillswit.infra.db.nowMillis
import ch.nokillswit.infra.time.MILLIS_PER_DAY
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.LocalDate

private val log = LoggerFactory.getLogger("ch.nokillswit.notifications.WaiverReminders")

/** The most ADRs one candidate page holds; the pass pages until none is left, each ADR in its own transaction. */
private const val CANDIDATE_PAGE = 100

/**
 * The most waivers one transaction reminds: the cap of waivers in force on one ADR, so a due set (every due waiver is in force) always
 * fits in ONE transaction and "one notice per requester, ADR and day" holds (a batch boundary could otherwise split such a group). A
 * larger set (only a seeded one: the cap is judged at approval) takes another turn.
 */
internal const val REMINDER_BATCH = MAX_WAIVERS_IN_FORCE

/** Published once the sweep has built the pass: `NotificationSweepTest`'s handle to run it by hand. A TEST seam; nothing else reads it. */
internal val WaiverRemindersKey = AttributeKey<WaiverReminders>("WaiverReminders")

/**
 * The waivers that are due a reminder, as one `FROM ... WHERE` shared by the candidate scan and the read under the ADR lock; its three
 * parameters are, in order, the first and the last day of the window (the waiver's `until` lies in it, ISO days compare as text) and the
 * window's length in days. A waiver is due when it is `APPROVED` on a live `ACTIVE` ADR, its requester is an active account (nobody is
 * reminded for a deleted one), and, beyond the window, three things hold:
 *  - the ADR does not end first (no `expires_on`, or one AFTER the waiver's last day: when the ADR ends on or before that day the
 *    exemption ends with the ADR's rule, every ending sends Toadie the closing empty set, so the waiver's own day is not what ends it);
 *  - the day was not granted INSIDE the window (an approval or an extension within `reminderDays` of its last day already named that day
 *    in its notice): `until` lies after the grant's UTC day (`COALESCE(extended_at, decided_at)`, the LAST grant) plus the window. The
 *    grant day is built from epoch days with no parsing of a stored day, so a malformed value can never fail the scan;
 *  - the marker does not already hold this very `until` (reminded once per waiver per day; an extension re-arms it).
 * The partial-index predicate (`state`, `marked_as_deleted`) is spelled as literals, like every read of approved waivers.
 */
private val DUE = """
    FROM adr_waivers w
    JOIN adrs a ON a.id = w.adr_id
    JOIN users u ON u.id = w.requested_by
    WHERE w.state = '${WaiverState.APPROVED.name}' AND w.marked_as_deleted = false
      AND a.marked_as_deleted = false AND a.status = '${AdrStatus.ACTIVE.name}' AND u.marked_as_deleted = false
      AND w.until >= CAST(? AS varchar) AND w.until <= CAST(? AS varchar)
      AND (a.expires_on IS NULL OR a.expires_on > w.until)
      AND w.until > to_char(
            DATE '1970-01-01' + CAST(COALESCE(w.extended_at, w.decided_at) / $MILLIS_PER_DAY AS int4) + CAST(? AS int4), 'YYYY-MM-DD')
      AND NOT EXISTS (SELECT 1 FROM adr_waiver_reminders r WHERE r.waiver_id = w.id AND r.until = w.until)"""

/** The ids of the next ADRs holding a due waiver, after [CANDIDATE_PAGE]'s cursor (a parameter after the three of [DUE]). */
private val CANDIDATES = "SELECT DISTINCT w.adr_id $DUE AND w.adr_id > CAST(? AS int4) ORDER BY w.adr_id LIMIT $CANDIDATE_PAGE"

/**
 * One ADR's due waivers (a parameter after the three of [DUE]): ordered by requester and day so the waivers one notice covers sit next
 * to each other (a batch boundary splits at most one such group).
 */
private val DUE_ROWS =
    "SELECT w.id, w.requested_by, w.until $DUE AND w.adr_id = CAST(? AS int4) ORDER BY w.requested_by, w.until, w.id LIMIT $REMINDER_BATCH"

/**
 * Stamps the markers and answers the ids THIS call made due: a first reminder inserts, a waiver the marker already holds the day of
 * changes nothing (no row returned), and a CHANGED day (an extension) overwrites it and re-arms the reminder - but at most once per
 * waiver per UTC day: the marker holds only the last day, so without the day gate an Approver extending the day A, B, A would re-arm a
 * reminder at every hourly pass. Parameters: the stamp, the waiver ids, their days, the start of today (UTC, epoch millis).
 */
private const val MARK_REMINDED = """
INSERT INTO adr_waiver_reminders (waiver_id, until, sent_at)
SELECT u.w, u.d, CAST(? AS int8) FROM unnest(CAST(? AS int4[]), CAST(? AS varchar[])) AS u(w, d)
ON CONFLICT (waiver_id) DO UPDATE SET until = EXCLUDED.until, sent_at = EXCLUDED.sent_at
WHERE adr_waiver_reminders.until <> EXCLUDED.until AND adr_waiver_reminders.sent_at < CAST(? AS int8)
RETURNING waiver_id"""

/** The bound parameters [DUE] takes: the window's first and last day and its length. */
private typealias Window = List<Pair<IColumnType<*>, Any?>>

/** One due waiver as the lock-held read sees it. */
private data class DueWaiver(val id: Int, val requesterId: UInt, val until: String)

/** What one ADR's transaction did: the ADR's number (for the audit), the waivers it marked and the notices really inserted. */
private data class Reminded(val number: Int, val waivers: Int, val recipients: Int)

/**
 * The waiver expiry reminder (1.8.0, `adr-model.md` "Notifications"; [ExpiryReminders]' shape, per waiver): a waiver in force whose last
 * exempt day (`until`) falls within the next [reminderDays] days (today up to that many days ahead, UTC) tells its REQUESTER, once per
 * waiver and day, that it ends (a system notice, `WAIVER_EXPIRY_REMINDER`, `detail` = the day). Only the requester (nobody when that
 * account is deleted); never the Driver or the Approver, who decided it. Nothing is made for a waiver that is no longer `APPROVED`
 * (revoked, expired), for an ADR that is not live and `ACTIVE`, for one that ends on or before the waiver's day, or for a day that was
 * granted inside the window (its approval or extension notice already named it); [DUE] has the rules. [integrationEnabled] false (the
 * conformance integration is off: a waiver is requested, and honoured, only with it) or [reminderDays] 0 makes the pass do nothing, with
 * no query at all.
 *
 * **One notice per requester, ADR and day** (a requester's several waivers ending the same day make one), so a pass is one multi-row
 * insert per ADR. **The dedupe** is the marker `adr_waiver_reminders` (V28, one row per waiver holding the day it was reminded for),
 * stamped in the same transaction as the notices, so an extension re-arms the reminder (at most once a UTC day, [MARK_REMINDED]) and a
 * crash between the two repeats nothing. Idempotent and safe on several replicas: the candidate scan is only a filter, each ADR is
 * re-read under its row lock and the marker's upsert is what decides.
 *
 * **Lock order, as every write that can make notices:** the notices are charged to the ADR's Approver (no actor), so their mail-budget
 * row is the FIRST lock ([NotificationService.reserve]), then the ADR row `FOR NO KEY UPDATE`, exactly like `AdrWaiverExpiry`; no row of
 * `adr_waivers` is locked (the ADR row already serialises its waivers) and the pass never writes one. At most [REMINDER_BATCH] waivers a
 * transaction; "today" is the injected [clock], so tests run it deterministically.
 */
internal class WaiverReminders(
    private val database: R2dbcDatabase,
    private val notices: NotificationService,
    private val reminderDays: Int,
    private val integrationEnabled: Boolean,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val adrs = AdrService.Adrs

    /** Reminds every candidate; answers how many waivers THIS call reminded. One ADR's failure is logged and does not stop the rest. */
    suspend fun run(): Int {
        if (reminderDays <= 0 || !integrationEnabled) return 0
        val today = LocalDate.now(clock)
        val window = listOf(
            TextColumnType() to today.toString(),
            TextColumnType() to today.plusDays(reminderDays.toLong()).toString(),
            IntegerColumnType() to reminderDays,
        )
        var after = 0
        var reminded = 0
        while (true) {
            val ids = candidateIds(window, after)
            if (ids.isEmpty()) return reminded
            reminded += ids.sumOf { remindQuietly(it, window) }
            after = ids.last()
        }
    }

    private suspend fun candidateIds(window: Window, after: Int): List<Int> = suspendTransaction(database) {
        TransactionManager.current().exec(
            CANDIDATES,
            window + (IntegerColumnType() to after),
            explicitStatementType = StatementType.SELECT,
        ) { it.get(0, Int::class.javaObjectType)!! }?.toList().orEmpty().filterNotNull()
    }

    /** One ADR's due waivers, a batch a transaction until one is not full; a failure is logged (class only) and ends this ADR's turn. */
    private suspend fun remindQuietly(adrId: Int, window: Window): Int {
        var total = 0
        try {
            while (true) {
                val done = remind(adrId, window) ?: return total
                total += done.waivers
                audit(
                    "adr.waiver_expiry_reminded",
                    "adrId" to adrId.toLong(),
                    "number" to done.number,
                    "count" to done.waivers,
                    "recipients" to done.recipients,
                )
                if (done.waivers < REMINDER_BATCH) return total
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Not the message: a driver message can carry bound values (observability.md "The 500 line").
            log.warn("Could not remind about the waivers of ADR {}: {}", adrId, failure.javaClass.name)
            return total
        }
    }

    /** One batch for one ADR in one transaction; null when nothing was due under the lock (the ADR moved, a replica was first). */
    private suspend fun remind(adrId: Int, window: Window): Reminded? = suspendTransaction(database) {
        // The notices are charged to the ADR's Approver (no actor): their budget row is the first lock, as in a user write.
        notices.reserve(null, adrId.toUInt())
        val number = adrs.select(adrs.number).where { (adrs.id eq adrId.toUInt()) and adrs.active() }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate).toList().singleOrNull()?.get(adrs.number)
            ?: return@suspendTransaction null
        val transaction = TransactionManager.current()
        val due = transaction.exec(DUE_ROWS, window + (IntegerColumnType() to adrId), explicitStatementType = StatementType.SELECT) {
            val requester = it.get(1, Long::class.javaObjectType)!!.toUInt()
            DueWaiver(it.get(0, Int::class.javaObjectType)!!, requester, it.get(2, String::class.java)!!)
        }?.toList().orEmpty().filterNotNull()
        if (due.isEmpty()) return@suspendTransaction null
        val stamp = nowMillis()
        val marked = transaction.exec(
            MARK_REMINDED,
            listOf(
                LongColumnType() to stamp,
                ArrayColumnType<Int, List<Int>>(IntegerColumnType()) to due.map { it.id },
                ArrayColumnType<String, List<String>>(TextColumnType()) to due.map { it.until },
                LongColumnType() to stamp - stamp % MILLIS_PER_DAY,
            ),
            explicitStatementType = StatementType.SELECT,
        ) { it.get(0, Int::class.javaObjectType)!! }?.toList().orEmpty().filterNotNull().toSet()
        val reminded = due.filter { it.id in marked }
        if (reminded.isEmpty()) return@suspendTransaction null
        val plans = reminded.map { it.requesterId to it.until }.distinct().map { (requesterId, day) ->
            NoticePlan(NotificationType.WAIVER_EXPIRY_REMINDER, adrId.toUInt(), Audience.Person(requesterId), detail = day)
        }
        Reminded(number, reminded.size, notices.makeAll(plans, null, stamp).size)
    }
}
