package ch.nokillswit

import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import java.sql.ResultSet
import java.sql.SQLException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.postgresql.util.PSQLException

/**
 * A database of its OWN on the fork's Testcontainers server, created empty (no migration applied) and dropped on [close]: the
 * shared suite database is never touched, so a test that migrates it step by step is order-independent and safe in parallel forks
 * (each fork has its own container anyway). Raw JDBC goes through [PostgresTestSupport.connect], the bounded connection.
 * `PopulatedUpgradeTest` is the user: `ScratchDatabase.create("upgrade").use { db -> ... }`.
 */
class ScratchDatabase private constructor(val name: String) : AutoCloseable {
    /** Flyway over this database's own migrations, stopping at [target] (a version such as `"13"`; null = the latest). */
    fun flyway(target: String? = null): Flyway = Flyway.configure()
        .dataSource(PostgresTestSupport.jdbcUrlFor(name), PostgresTestSupport.user, PostgresTestSupport.password)
        .locations("classpath:db/migration")
        .apply { if (target != null) target(MigrationVersion.fromVersion(target)) }
        .load()

    fun execute(sql: String) {
        PostgresTestSupport.connect(name).use { c -> c.createStatement().use { it.execute(sql) } }
    }

    /** Runs the classpath SQL script `upgrade/<name>.sql` (plain statements, no placeholders). */
    fun script(scriptName: String) {
        val sql = checkNotNull(javaClass.getResourceAsStream("/upgrade/$scriptName.sql")) { "no script upgrade/$scriptName.sql" }
            .use { it.readBytes().decodeToString() }
        execute(sql)
    }

    fun <T> query(sql: String, row: (ResultSet) -> T): List<T> =
        PostgresTestSupport.connect(name).use { c ->
            c.createStatement().use { st -> st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(row(rs)) } } }
        }

    /** The one number [sql] selects (a count, mostly). */
    fun count(sql: String): Long = query(sql) { it.getLong(1) }.single()

    /**
     * Asserts the database refuses [sql] with an integrity violation (SQLSTATE class 23) naming [constraint] (a CHECK, or the unique
     * index), so a probe cannot pass on some other failure. The statement leaves no trace.
     */
    fun refuses(sql: String, constraint: String, why: String) {
        PostgresTestSupport.connect(name).use { c ->
            c.createStatement().use { st ->
                val failure = assertFailsWith<SQLException>(why) { st.executeUpdate(sql) }
                assertTrue(failure.sqlState?.startsWith("23") == true, "$why: SQLSTATE ${failure.sqlState}, not an integrity violation")
                assertEquals(constraint, (failure as? PSQLException)?.serverErrorMessage?.constraint, why)
            }
        }
    }

    override fun close() {
        // A failing drop must not mask the assertion error that is already propagating.
        try {
            PostgresTestSupport.connect().use { c -> c.createStatement().use { it.execute("DROP DATABASE IF EXISTS $name WITH (FORCE)") } }
        } catch (e: Exception) {
            System.err.println("could not drop the scratch database $name: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    companion object {
        fun create(prefix: String): ScratchDatabase {
            val name = prefix + "_" + UUID.randomUUID().toString().replace("-", "").take(12)
            PostgresTestSupport.connect().use { c -> c.createStatement().use { it.execute("CREATE DATABASE $name") } }
            return ScratchDatabase(name)
        }
    }
}
