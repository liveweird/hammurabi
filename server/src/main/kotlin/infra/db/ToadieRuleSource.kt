package ch.nokillswit.infra.db

import ch.nokillswit.adrs.AdrAutomated
import ch.nokillswit.adrs.AdrEnforcement
import ch.nokillswit.adrs.AdrEnforcementMode
import ch.nokillswit.adrs.AdrManual
import ch.nokillswit.adrs.AdrOverride
import ch.nokillswit.adrs.AdrRuleReader
import ch.nokillswit.adrs.AdrWaiverReader
import ch.nokillswit.adrs.adrKey
import ch.nokillswit.toadie.AutomatedEnforcement
import ch.nokillswit.toadie.EnforcementMode
import ch.nokillswit.toadie.EntityIdentity
import ch.nokillswit.toadie.ManualEnforcement
import ch.nokillswit.toadie.RuleEnforcement
import ch.nokillswit.toadie.RuleInput
import ch.nokillswit.toadie.RuleOverride
import ch.nokillswit.toadie.RuleSource
import ch.nokillswit.toadie.WaiverInput
import ch.nokillswit.toadie.WaiverRow
import ch.nokillswit.toadie.WaiverSource
import java.time.LocalDate

/**
 * The composition root's third file (beside `Database.kt` and [ToadieConformanceGateway]; neither side may name the other):
 * `toadie/`'s [RuleSource] over `adrs/`'s [AdrRuleReader], and its [WaiverSource] over `adrs/`'s [AdrWaiverReader]. They read the ADR as
 * it is NOW and rename its facts into `toadie/`'s types; they hold no state and make no decision (what is owed, what is buildable and
 * what a failure means are `toadie/`'s).
 */
class ToadieRuleSource(private val reader: AdrRuleReader) : RuleSource {
    override suspend fun load(adrId: Long): RuleInput? {
        val snapshot = reader.read(adrId.toUInt()) ?: return null
        val record = snapshot.record
        return RuleInput(
            adrId = record.id.toLong(),
            key = adrKey(record.number),
            revision = record.revision,
            name = record.name,
            status = record.status.name,
            deleted = snapshot.deleted,
            supersededByKey = snapshot.successor?.key,
            scopeQuery = record.scopeQuery,
            enforcement = record.enforcement?.toWire(),
            overrides = record.overrides.map { it.toWire() },
            activatedAt = record.ruleActivatedAt,
        )
    }

    override suspend fun markDelivered(adrId: Long, revision: Long) = reader.markDelivered(adrId.toUInt(), revision)
}

private fun AdrEnforcementMode.toWire() = EnforcementMode.valueOf(name)

private fun AdrAutomated.toWire() = AutomatedEnforcement(checkId, freshnessDays)

private fun AdrManual.toWire() = ManualEnforcement(cadenceDays, instructions)

private fun AdrEnforcement.toWire() = RuleEnforcement(mode.toWire(), automated?.toWire(), manual?.toWire(), complyBy)

private fun AdrOverride.toWire() =
    RuleOverride(EntityIdentity(entity.blueprint, entity.identifier), mode.toWire(), automated?.toWire(), manual?.toWire())

/** `toadie/`'s [WaiverSource] over `adrs/`'s [AdrWaiverReader]: one snapshot of the set, and the lift after a diverged answer. */
class ToadieWaiverSource(private val reader: AdrWaiverReader) : WaiverSource {
    override suspend fun load(adrId: Long, today: LocalDate): WaiverInput? {
        val set = reader.read(adrId.toUInt(), today) ?: return null
        return WaiverInput(
            adrId = adrId,
            key = set.key,
            revision = set.revision,
            ruleDelivered = set.ruleDelivered,
            active = set.active,
            waivers = set.waivers.map { WaiverRow(it.id, it.entityKey, it.blueprint, it.identifier, it.until, it.reason, it.approvedBy) },
        )
    }

    override suspend fun lift(adrId: Long, acknowledged: Long, now: Long) = reader.lift(adrId.toUInt(), acknowledged, now)
}
