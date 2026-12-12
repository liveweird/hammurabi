package ch.nokillswit

import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * V24 on a populated database (`persistence.md` "The Toadie outbox (V24)"): a scratch database is built at V23 with raw ADR rows, then
 * migrated on. An ADR that is (or went on to be) `ACTIVE` with a scope is marked with the instant of its last status change; a
 * `WITHDRAWN` one is NOT (it is reachable from `IN_REVIEW`, so it may never have been ACTIVE), nor is one without a scope or one still
 * on its way. The scratch database is the fork's own and is dropped after.
 */
class ToadieOutboxMigrationTest {
    private fun flywayFor(database: String, target: String): Flyway = Flyway.configure()
        .dataSource(PostgresTestSupport.jdbcUrlFor(database), PostgresTestSupport.user, PostgresTestSupport.password)
        .locations("classpath:db/migration")
        .target(MigrationVersion.fromVersion(target))
        .load()

    private fun execute(sql: String, database: String? = null) {
        val connection = if (database == null) PostgresTestSupport.connect() else PostgresTestSupport.connect(database)
        connection.use { c -> c.createStatement().use { it.execute(sql) } }
    }

    /** One ADR row of the V23 schema; its status changed at `1000 + number`. */
    private fun adr(number: Int, status: String, scope: String? = "MATCH (s) RETURN s", deleted: Boolean = false) =
        "INSERT INTO adrs (\"number\", \"name\", problem, status, created_by, created_at, updated_at, status_changed_at, " +
            "marked_as_deleted, scope_query) VALUES ($number, 'Outbox migration $number', 'p', '$status', " +
            "(SELECT min(id) FROM users), 1, 1, ${1000 + number}, " +
            "$deleted, " + (scope?.let { "'$it'" } ?: "NULL") + ");"

    @Test
    fun `an ADR that is or was ACTIVE with a scope is marked at V24 - a withdrawn, scope-less or unfinished one is not`() {
        val database = "outbox_" + UUID.randomUUID().toString().replace("-", "").take(12)
        execute("CREATE DATABASE $database")
        try {
            assertEquals(23, flywayFor(database, "23").migrate().migrationsExecuted, "a fresh database to the V23 schema")
            execute(
                listOf(
                    adr(1, "ACTIVE"), adr(2, "EXPIRED"), adr(3, "SUPERSEDED"), adr(4, "ACTIVE", deleted = true),
                    adr(5, "WITHDRAWN"), adr(6, "ACTIVE", scope = null), adr(7, "IN_REVIEW"), adr(8, "SOLUTION_DRAFT"), adr(9, "CANCELLED"),
                ).joinToString("\n"),
                database,
            )
            val migrated = flywayFor(database, "24").migrate()
            assertTrue(migrated.success)
            assertEquals(1, migrated.migrationsExecuted, "exactly V24 ran on the populated database")
            val marks = PostgresTestSupport.connect(database).use { c ->
                c.createStatement().use { st ->
                    val sql = "SELECT \"number\", rule_activated_at, rule_delivered_revision FROM adrs ORDER BY \"number\""
                    st.executeQuery(sql).use { rs ->
                        buildMap {
                            while (rs.next()) {
                                put(rs.getInt(1), rs.getLong(2).takeUnless { rs.wasNull() })
                                assertTrue(rs.getObject(3) == null, "nothing was delivered")
                            }
                        }
                    }
                }
            }
            assertEquals(mapOf(1 to 1001L, 2 to 1002L, 3 to 1003L, 4 to 1004L), marks.filterValues { it != null })
            assertEquals(setOf(5, 6, 7, 8, 9), marks.filterValues { it == null }.keys)
            val outbox = PostgresTestSupport.connect(database).use { c ->
                c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM toadie_outbox").use { it.next(); it.getInt(1) } }
            }
            assertEquals(0, outbox, "the resync, not the migration, owes the rules")
        } finally {
            val _ = runCatching { execute("DROP DATABASE IF EXISTS $database WITH (FORCE)") }
        }
    }
}
