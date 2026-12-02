package ch.nokillswit

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins the Flyway checksum of every migration file. An APPLIED migration's bytes may never
 * change — comments included: Flyway validates stored checksums against the files at startup
 * (`validateOnMigrate`, the default), so any edit to an already-applied migration makes every
 * existing database refuse to boot with a checksum mismatch. This gate turns that silent
 * production-only failure into a red test: editing a listed file fails here, and the fix is
 * to revert the edit (a comment clarification belongs in `.claude/docs/persistence.md`), never
 * to update the pinned value. Adding a NEW migration adds one line — compute it with the same
 * algorithm below, or read it from `flyway_schema_history` after the first local run.
 */
class MigrationChecksumTest {
    private val pinned = mapOf(
        "V1__init.sql" to -1123925117,
        "V2__create_revoked_tokens.sql" to 794001362,
        "V3__seed_admin.sql" to -1857872334,
        "V4__enable_unaccent_extension.sql" to 242547752,
        "V5__user_disabled_features.sql" to -466290471,
        "V6__create_teams.sql" to -1482326238,
        "V7__user_credential_revision.sql" to 289120118,
        "V8__password_reset_tokens.sql" to 1662294880,
        "V9__create_ops_telemetry.sql" to -732619381,
        "V10__create_adrs.sql" to 391789646,
        "V11__create_adr_events.sql" to -263560368,
        "V12__create_adr_discussion.sql" to 1682926896,
        "V13__create_tags.sql" to 1011239595,
        "V14__adr_successor_link.sql" to -2003639275,
        "V15__adr_search.sql" to 949532765,
        "V16__create_lenses.sql" to 1934820111,
        "V17__create_notifications.sql" to 1594305134,
        "V18__create_adr_expiry_reminders.sql" to -2001171098,
        "V19__adr_successor_acceptance.sql" to 1611554628,
        "V20__lens_filter_names.sql" to -51571595,
        "V21__create_notification_email_budget.sql" to -121870227,
        "V22__add_discussion_revision.sql" to -2131683620,
        "V23__add_adr_applies_to.sql" to -403578724,
        "V24__create_toadie_outbox.sql" to -1530526154,
        "V25__create_adr_conformance_reports.sql" to 52267973,
        "V26__create_adr_waivers.sql" to 865522331,
        "V27__waiver_extension.sql" to 1046691488,
        "V28__create_adr_waiver_reminders.sql" to -2067679789,
        "V29__user_sso_identity.sql" to -1102784253,
    )

    @Test
    fun `every migration file matches its applied Flyway checksum`() {
        val dir = Path.of("src/main/resources/db/migration")
        val files = dir.listDirectoryEntries("*.sql").associate { it.name to flywayChecksum(it) }
        assertEquals(
            pinned.keys.sorted(),
            files.keys.sorted(),
            "Migration files and the pinned manifest must list the same set — add the new file's checksum here",
        )
        for ((name, expected) in pinned) {
            assertEquals(
                expected,
                files.getValue(name),
                "$name changed after being applied — revert the edit; existing databases would fail Flyway validation",
            )
        }
    }

    // Flyway's algorithm: CRC32 over each line's UTF-8 bytes (terminators excluded), BOM stripped.
    private fun flywayChecksum(file: Path): Int {
        val crc = CRC32()
        Files.readString(file).removePrefix("﻿").lineSequence().forEach { crc.update(it.toByteArray()) }
        return crc.value.toInt()
    }
}
