package ch.nokillswit.infra.db

import ch.nokillswit.adrs.AdrAutomated
import ch.nokillswit.adrs.AdrEnforcement
import ch.nokillswit.adrs.AdrEnforcementMode
import ch.nokillswit.adrs.AdrManual
import ch.nokillswit.adrs.AdrOverride
import ch.nokillswit.adrs.AdrRuleReader
import ch.nokillswit.adrs.adrKey
import ch.nokillswit.toadie.AutomatedEnforcement
import ch.nokillswit.toadie.EnforcementMode
import ch.nokillswit.toadie.EntityIdentity
import ch.nokillswit.toadie.ManualEnforcement
import ch.nokillswit.toadie.RuleEnforcement
import ch.nokillswit.toadie.RuleInput
import ch.nokillswit.toadie.RuleOverride
import ch.nokillswit.toadie.RuleSource

/**
 * The composition root's third file (beside `Database.kt` and [ToadieConformanceGateway]; neither side may name the other):
 * `toadie/`'s [RuleSource] over `adrs/`'s [AdrRuleReader]. It reads the ADR as it is NOW and renames its enforcement into the wire's
 * types; it holds no state and makes no decision (what is owed, what is buildable and what a failure means are `toadie/`'s).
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
