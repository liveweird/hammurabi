package ch.nokillswit

import org.flywaydb.core.api.MigrationState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The populated-upgrade test (checkup C-TEST-2, Adder's `PopulatedUpgradeTest` shape): every other test applies the migrations to an
 * EMPTY database (a few pin one migration on a handful of rows), which cannot see a migration that mishandles rows already there. This
 * one walks the WHOLE chain on a database of its own (`ScratchDatabase`, dropped after, the shared suite schema never touched): it
 * migrates to an early version, fills every table that exists by then from `upgrade/after-vNN.sql` (Unicode, values at their limits,
 * soft-deleted and retired rows, tombstones, a system event), migrates to the next stop, and at each stop checks that
 *
 *  - every table keeps its rows and every column it had, digested row by row over the columns of the version before (so an additive
 *    migration passes, a dropped, renamed or rewritten column fails, naming the table);
 *  - what the migration adds is right for the old rows: the V5 MFA backfill, the V7 and V12-V29 column defaults, the generated search
 *    vector of V15, the V19 acceptance backfill, the V20 lens rewrite, the V24 rule backfill;
 *  - the constraints added later accept the earlier data (the migration succeeding is the proof) and still refuse bad rows.
 *
 * The scripts describe schemas that no longer change, so they are never edited; a NEW migration needs no edit here unless it breaks
 * the upgrade (the point), and its tables are covered by adding a script for the stop before it. The final stop migrates to the latest.
 */
class PopulatedUpgradeTest {
    /** The ADRs `after-v13.sql` inserts (ids 100-108). */
    private companion object {
        const val ADR_COUNT = 9L
    }

    @Test
    fun `a populated database upgrades through every migration with its rows, backfills and constraints intact`() {
        ScratchDatabase.create("upgrade").use { db ->
            assertEquals(4, db.flyway(target = "4").migrate().migrationsExecuted, "a fresh database to V4")
            db.script("after-v04")
            assertEquals(5, db.count("SELECT count(*) FROM users"), "the seed admin and four rows")

            db.upgradeTo("9")
            assertEveryUserStartsWithMfaOff(db)
            db.script("after-v09")

            db.upgradeTo("13")
            assertEquals(8, db.count("SELECT count(*) FROM tags"), "V13's starter registry")
            db.script("after-v13")

            db.upgradeTo("18")
            assertSupersedesAndSearch(db)
            db.script("after-v18")

            db.upgradeTo("22", rewritten = setOf("public.lenses.filters"))
            assertAcceptanceLensesAndRevision(db)
            db.script("after-v22")

            db.upgradeTo("23")
            assertEquals(
                ADR_COUNT,
                db.count("SELECT count(*) FROM adrs WHERE scope_query IS NULL AND enforcement IS NULL AND overrides = '[]'"),
                "V23's columns start empty, the overrides at '[]'",
            )
            db.script("after-v23")

            db.upgradeTo("24")
            assertRuleBackfill(db)
            db.script("after-v24")

            db.upgradeTo("26")
            assertEquals(0, db.count("SELECT count(*) FROM adr_conformance_reports"), "V25's table starts empty")
            assertEquals(0, db.count("SELECT count(*) FROM adr_waivers"), "V26's table starts empty")
            assertEquals(
                ADR_COUNT,
                db.count("SELECT count(*) FROM adrs WHERE waiver_revision = 0"),
                "every old ADR starts at waiver revision 0",
            )
            db.script("after-v26")
            assertEquals(emptyList(), db.emptyTables(), "every table of V26 holds rows before the last step")

            db.upgradeTo("29")
            assertV27ToV29AcceptTheOldRows(db)

            // The pure stop: whatever comes after V29 must still migrate, keep every digest and leave Flyway content.
            db.upgradeTo(null)
            assertFlywayAgrees(db)
        }
    }

    private fun assertEveryUserStartsWithMfaOff(db: ScratchDatabase) {
        assertEquals(
            0,
            db.count(
                "SELECT count(*) FROM users u WHERE NOT EXISTS " +
                    "(SELECT 1 FROM user_disabled_features f WHERE f.user_id = u.id AND f.feature = 'MFA')",
            ),
            "V5 backfilled MFA-off for every user, the soft-deleted one included",
        )
        assertEquals(5, db.count("SELECT count(*) FROM user_disabled_features"))
        assertEquals(5, db.count("SELECT count(*) FROM users WHERE credential_revision = 0"), "V7's default for the old accounts")
        assertEquals(
            listOf("ops.telemetry_processes", "ops.telemetry_samples"),
            db.query("SELECT table_schema || '.' || table_name FROM information_schema.tables WHERE table_schema = 'ops' ORDER BY 1") {
                it.getString(1)
            },
        )
    }

    private fun assertSupersedesAndSearch(db: ScratchDatabase) {
        assertEquals(ADR_COUNT, db.count("SELECT count(*) FROM adrs WHERE supersedes_id IS NULL"), "V14's column starts empty")
        assertEquals(
            ADR_COUNT,
            db.count("SELECT count(*) FROM adrs WHERE search <> ''::tsvector"),
            "V15 generated the vector of every old row",
        )

        fun matching(term: String) = db.query(
            "SELECT \"number\" FROM adrs WHERE search @@ plainto_tsquery('public.hammurabi_search', '$term') ORDER BY 1",
        ) { it.getInt(1) }
        assertEquals(listOf(1), matching("zolw"), "the accent-folded name of the 'Żółw' ADR")
        assertEquals(listOf(1, 2), matching("postgresql"), "a name hit and a decision hit")
    }

    private fun assertAcceptanceLensesAndRevision(db: ScratchDatabase) {
        assertEquals(
            listOf(105L to 102L),
            db.query("SELECT id, supersedes_accepted_id FROM adrs WHERE supersedes_accepted_id IS NOT NULL") {
                it.getLong(1) to it.getLong(2)
            },
            "V19 accepts the link in effect (its SUCCESSOR_ACTIVATED event) and only that one; the draft successor stays unaccepted",
        )

        fun lens(id: Int, filters: String) = db.count("SELECT count(*) FROM lenses WHERE id = $id AND filters::jsonb = '$filters'::jsonb")
        assertEquals(
            1,
            lens(
                1,
                """{"participantId":"10","participantRole":"DRIVER","status":["ACTIVE"],"hasPredecessor":"true","hasSuccessor":"false"}""",
            ),
            "V20 renames the four old keys and keeps the others",
        )
        assertEquals(1, lens(3, """{"participantId":"1","participantRole":"APPROVER"}"""), "a soft-deleted lens is rewritten too")
        val untouched = """{"tag":["data"],"status":["ACTIVE","IN_REVIEW"],"hasOpenIssues":"true"}"""
        assertEquals(1, lens(2, untouched))
        assertEquals(
            untouched,
            db.query("SELECT filters FROM lenses WHERE id = 2") { it.getString(1) }.single(),
            "a lens with no old key is not rewritten at all",
        )
        assertEquals(0, db.count("SELECT count(*) FROM notification_email_budget"), "V21's table starts empty")
        assertEquals(6, db.count("SELECT count(*) FROM adr_discussion WHERE revision = 1"), "V22's default, tombstone included")
    }

    private fun assertRuleBackfill(db: ScratchDatabase) {
        // The ADRs with a scope: 100 ACTIVE, 102 SUPERSEDED, 106 EXPIRED, 103 a draft, 107 WITHDRAWN, 108 ACTIVE but soft-deleted.
        assertEquals(
            listOf(100L to 1780000300000L, 102L to 1780000400000L, 106L to 1780000600000L, 108L to 1780000800000L),
            db.query("SELECT id, rule_activated_at FROM adrs WHERE rule_activated_at IS NOT NULL ORDER BY id") {
                it.getLong(1) to it.getLong(2)
            },
            "V24 stamps the ADRs with a scope that were in force (ACTIVE, EXPIRED, SUPERSEDED) with their status change; " +
                "the draft and the WITHDRAWN one are not stamped (WITHDRAWN deliberately), " +
                "and the soft-deleted ACTIVE one IS (the backfill does not read the flag)",
        )
        assertEquals(0, db.count("SELECT count(*) FROM adrs WHERE rule_delivered_revision IS NOT NULL"))
        assertEquals(0, db.count("SELECT count(*) FROM toadie_outbox"), "V24 queues nothing itself")
    }

    /** V27-V29 on the old rows, and the constraints they (and V14, V19, V26) added: accept the data that was there, refuse the bad. */
    private fun assertV27ToV29AcceptTheOldRows(db: ScratchDatabase) {
        val noExtension = "extended_by IS NULL AND extended_at IS NULL AND extension_note IS NULL"
        assertEquals(3, db.count("SELECT count(*) FROM adr_waivers WHERE $noExtension"), "V27's columns start empty")
        assertEquals(0, db.count("SELECT count(*) FROM adr_waiver_reminders"), "V28's table starts empty")
        assertEquals(5, db.count("SELECT count(*) FROM users WHERE sso_issuer IS NULL AND sso_subject IS NULL"), "V29: no identity yet")

        val identity = "sso_issuer = 'https://upgrade.okta.test', sso_subject = '00u1'"
        db.execute(
            "UPDATE adr_waivers SET extended_by = 12, extended_at = 1780000900000, extension_note = 'Extended', " +
                "until = '2027-04-30' WHERE id = 2",
        )
        db.execute("INSERT INTO adr_waiver_reminders (waiver_id, until, sent_at) VALUES (2, '2027-04-30', 1780000950000)")
        db.execute("UPDATE users SET $identity WHERE id = 10")

        db.refuses(
            "UPDATE adr_waivers SET extended_by = 12 WHERE id = 1",
            "ck_adr_waivers_extension",
            "an extension needs both its actor and its instant",
        )
        db.refuses(
            "UPDATE users SET sso_issuer = 'https://upgrade.okta.test' WHERE id = 12",
            "ck_users_sso_identity_pair",
            "an SSO identity is both parts or none",
        )
        db.refuses("UPDATE users SET $identity WHERE id = 12", "uq_users_sso_identity", "one identity, one active account")
        db.execute("UPDATE users SET $identity WHERE id = 11") // the soft-deleted account is outside the unique index
        db.refuses("UPDATE adr_waivers SET reason = '' WHERE id = 1", "ck_adr_waivers_reason", "a live waiver keeps a reason")
        db.refuses(
            "UPDATE adrs SET supersedes_accepted_id = 101 WHERE id = 105",
            "ck_adrs_supersedes_accepted",
            "an acceptance names the predecessor of the link",
        )
        db.refuses("UPDATE adrs SET supersedes_id = id WHERE id = 100", "ck_adrs_supersedes_self", "an ADR cannot supersede itself")
        db.refuses("UPDATE adrs SET supersedes_id = 101 WHERE id = 100", "uq_adrs_supersedes_open", "one open successor per predecessor")
    }

    private fun assertFlywayAgrees(db: ScratchDatabase) {
        val flyway = db.flyway()
        flyway.validate()
        val info = flyway.info()
        assertTrue(info.pending().isEmpty(), "nothing pending")
        assertTrue(info.all().all { it.state == MigrationState.SUCCESS }, info.all().map { it.version to it.state }.toString())
        // Compared as versions, not as 1..N integers: a gap, a dotted or a repeatable version later needs no edit here.
        assertEquals(info.all().map { it.version }, info.applied().map { it.version }, "every version applied")
        assertTrue(info.applied().map { it.version }.zipWithNext().all { (earlier, later) -> earlier < later }, "applied in version order")
        assertEquals(info.all().last().version, info.current().version)
    }

    // ---- the stops ----------------------------------------------------------------------------------------------------------------

    /**
     * Migrates [db] to [target] (null = the latest) and checks that no table lost a row or a column of the version before: the
     * digest of every row over the columns the tables HAD, taken before and after. [rewritten] (`schema.table.column`) names the columns a
     * migration of this stop rewrites on purpose; the stop's own assertions check those.
     */
    private fun ScratchDatabase.upgradeTo(target: String?, rewritten: Set<String> = emptySet()) {
        val plan = columns().mapValues { (table, columns) -> columns.filter { "$table.$it" !in rewritten } }
        val before = digests(plan)
        assertTrue(before.isNotEmpty())
        assertTrue(flyway(target).migrate().success, "migrate to ${target ?: "the latest"}")
        val after = digests(plan)
        for ((table, was) in before) {
            assertEquals(was, after[table], "$table: the upgrade to ${target ?: "the latest"} keeps every row and column")
        }
    }

    /** The tables of `public` and `ops` and their stored columns in order (a generated column, the search vector, is left out). */
    private fun ScratchDatabase.columns(): Map<String, List<String>> =
        query(
            "SELECT table_schema || '.' || table_name, column_name FROM information_schema.columns " +
                "WHERE table_schema IN ('public', 'ops') AND table_name <> 'flyway_schema_history' AND is_generated = 'NEVER' " +
                "ORDER BY 1, ordinal_position",
        ) { it.getString(1) to it.getString(2) }.groupBy({ it.first }, { it.second })

    /** Per table: the row count and an md5 over the rows' text (sorted), restricted to the columns in [plan]. */
    private fun ScratchDatabase.digests(plan: Map<String, List<String>>): Map<String, Pair<Long, String>> =
        plan.mapValues { (table, columns) ->
            val select = columns.joinToString { "\"$it\"" }
            query(
                "SELECT count(*), coalesce(md5(string_agg(t::text, E'\\n' ORDER BY t::text)), '') FROM (SELECT $select FROM $table) t",
            ) { it.getLong(1) to it.getString(2) }.single()
        }

    private fun ScratchDatabase.emptyTables(): List<String> = digests(columns()).filterValues { it.first == 0L }.keys.sorted()
}
