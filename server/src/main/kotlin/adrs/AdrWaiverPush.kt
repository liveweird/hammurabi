package ch.nokillswit.adrs

import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager

/**
 * The ADR side of the delivery of the waiver SET to Toadie (1.7.0, `adr-model.md` "Waivers" > "Delivery"; `toadie_outbox.kind`
 * `WAIVERS`, `UNIQUE (adr_id, kind)`): the revision of the set and the row that owes it. The sweep that sends is a later commit of 1.7.0
 * and leases `RULE` rows only until then (`toadie/ToadieOutbox.kt`), so a `WAIVERS` row waits.
 */

/** `toadie_outbox.kind` of the waiver set of one ADR (no CHECK on the column, the V5 rule). */
internal const val WAIVERS_KIND = "WAIVERS"

/**
 * The set's revision moves by one, in the caller's transaction and under the ADR row lock the caller holds, so it is monotonic whoever
 * writes. It never moves `adrs.revision` (waivers are not part of the document). The text is constant; the parameter is cast.
 */
private const val BUMP = "UPDATE adrs SET waiver_revision = waiver_revision + 1 WHERE id = CAST(? AS int4)"

private const val RETURNING_REVISION = " RETURNING waiver_revision"

/** [BUMP] for a change of the set of approved waivers: the set is owed whatever it held before. */
private const val ANNOUNCE = BUMP + RETURNING_REVISION

/**
 * [BUMP] for the ADR LEAVING `ACTIVE` or being deleted: only an ADR that ever held a set (`waiver_revision > 0`) owes Toadie the closing
 * `[]`; one that never did owes nothing.
 */
private const val CLOSE = "$BUMP AND waiver_revision > 0$RETURNING_REVISION"

/**
 * The waiver set's outbox as an ADR write uses it: every function runs in the CALLER's transaction with the `adrs` row locked
 * (`FOR NO KEY UPDATE`), so the bump and the owed push commit or roll back with the change that made them, and two writers of one ADR
 * serialise on the row and take two distinct, ordered revisions. `persistence.md` "Waivers (V26)", "The Toadie outbox (V24)".
 */
internal object AdrWaiverOutbox {
    private suspend fun bump(sql: String, adrId: UInt): Long? =
        TransactionManager.current().exec(
            sql, listOf(IntegerColumnType() to adrId.toInt()), explicitStatementType = StatementType.SELECT,
        ) { it.get(0, Long::class.javaObjectType) }?.toList().orEmpty().filterNotNull().singleOrNull()

    /**
     * The set of approved waivers changed (an approval, a revocation, the expiry pass): bumps the revision and owes Toadie the set.
     * Answers the new revision.
     */
    suspend fun announce(adrId: UInt, stamp: Long): Long {
        val revision = checkNotNull(bump(ANNOUNCE, adrId)) { "ADR $adrId has no row to announce waivers for" }
        AdrRuleOutbox.enqueue(adrId, stamp, WAIVERS_KIND)
        return revision
    }

    /**
     * The ADR leaves `ACTIVE` (withdrawn, superseded, expired) or is deleted: Toadie is owed the closing `[]` at a higher revision, but
     * only when this ADR ever held a set. Answers the new revision, or null when it never did (nothing is owed).
     */
    suspend fun close(adrId: UInt, stamp: Long): Long? {
        val revision = bump(CLOSE, adrId) ?: return null
        AdrRuleOutbox.enqueue(adrId, stamp, WAIVERS_KIND)
        return revision
    }
}
