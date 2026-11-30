package ch.nokillswit.infra.db

import ch.nokillswit.adrs.AdrDiscussionService
import ch.nokillswit.adrs.AdrDiscussionServiceKey
import ch.nokillswit.adrs.AdrEventService
import ch.nokillswit.adrs.AdrEventServiceKey
import ch.nokillswit.adrs.AdrExportService
import ch.nokillswit.adrs.AdrExportServiceKey
import ch.nokillswit.adrs.AdrListService
import ch.nokillswit.adrs.AdrListServiceKey
import ch.nokillswit.adrs.AdrMyWorkService
import ch.nokillswit.adrs.AdrMyWorkServiceKey
import ch.nokillswit.adrs.AdrOverviewService
import ch.nokillswit.adrs.AdrOverviewServiceKey
import ch.nokillswit.adrs.AdrConformanceService
import ch.nokillswit.adrs.AdrConformanceServiceKey
import ch.nokillswit.adrs.AdrRuleReader
import ch.nokillswit.adrs.AdrWaiverReader
import ch.nokillswit.adrs.AdrParticipantService
import ch.nokillswit.adrs.AdrService
import ch.nokillswit.adrs.AdrServiceKey
import ch.nokillswit.adrs.AdrSuccessorService
import ch.nokillswit.adrs.AdrTagService
import ch.nokillswit.adrs.AdrWaiverService
import ch.nokillswit.adrs.AdrWaiverServiceKey
import ch.nokillswit.adrs.DEFAULT_APP_URL_LENGTH
import ch.nokillswit.adrs.OVERVIEW_EXPIRING_DAYS_MAX
import ch.nokillswit.auth.PasswordResetService
import ch.nokillswit.auth.PasswordResetServiceKey
import ch.nokillswit.auth.TokenBlocklistService
import ch.nokillswit.auth.TokenBlocklistServiceKey
import ch.nokillswit.infra.config.requireConfigInt
import ch.nokillswit.infra.config.requireConfigLong
import ch.nokillswit.infra.mail.mailAppUrl
import ch.nokillswit.lenses.LensService
import ch.nokillswit.lenses.LensServiceKey
import ch.nokillswit.notifications.MAX_EMAIL_BUDGET_PER_ACTOR
import ch.nokillswit.notifications.MAX_REMINDER_DAYS
import ch.nokillswit.notifications.NotificationEmailBudget
import ch.nokillswit.notifications.NotificationService
import ch.nokillswit.notifications.NotificationServiceKey
import ch.nokillswit.tags.TagCategoryService
import ch.nokillswit.tags.TagCategoryServiceKey
import ch.nokillswit.teams.TeamService
import ch.nokillswit.teams.TeamServiceKey
import ch.nokillswit.toadie.RuleDeliveredKey
import ch.nokillswit.toadie.RuleSourceKey
import ch.nokillswit.toadie.WaiverSourceKey
import ch.nokillswit.toadie.ToadieClientKey
import ch.nokillswit.toadie.ToadieConfigKey
import ch.nokillswit.users.UserService
import ch.nokillswit.users.UserServiceKey
import io.ktor.server.application.*
import io.ktor.server.config.ApplicationConfig
import io.ktor.util.AttributeKey
import io.r2dbc.pool.ConnectionPool
import io.r2dbc.pool.ConnectionPoolConfiguration
import io.r2dbc.postgresql.PostgresqlConnectionFactoryProvider
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactoryOptions
import io.r2dbc.spi.Option
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig
import java.time.Duration

/** The connected database itself — read by the readiness probe (plugins/Health.kt); services get
 *  it injected, and `ConnectionPoolTest` opens transactions directly against the SAME pool the
 *  app's services use to observe `pg_stat_activity` bounded by `postgres.pool.maxSize`. */
val R2dbcDatabaseKey = AttributeKey<R2dbcDatabase>("R2dbcDatabase")

/** One reading of the pooled connections (r2dbc-pool's `PoolMetrics`); see [PoolStatsKey]. */
data class PoolSnapshot(val acquired: Int, val idle: Int, val pendingAcquire: Int, val allocated: Int, val maxAllocated: Int)

/**
 * The pool's live figures, for the telemetry sampler (`telemetry/`, which sits above `infra/` and so reads them through this
 * key): a function, because the numbers change per call. Null when the pool reports no metrics (pinned present for
 * r2dbc-pool 1.0.2 by `PoolStatsTest`) - the sampler then simply records none.
 */
val PoolStatsKey = AttributeKey<() -> PoolSnapshot?>("PoolStats")

/**
 * The bounded pool sizing read from `postgres.pool.*` (`.claude/docs/persistence.md`
 * "Connection pool") — boot-validated through the shared [requireConfigInt]/[requireConfigLong]
 * (`infra/config/`, ported from Lettuce), so a malformed or out-of-range bound refuses startup
 * with a config-error message naming the key, before any connection is attempted.
 */
private data class PoolBounds(
    val maxSize: Int,
    val initialSize: Int,
    val maxAcquireTimeSeconds: Long,
    val maxIdleTimeSeconds: Long,
    val idleInTransactionTimeoutSeconds: Long,
    val applicationName: String,
)

private fun readPoolBounds(config: ApplicationConfig): PoolBounds {
    val maxSize = requireConfigInt(config, "postgres.pool.maxSize", min = 1, max = 1000)
    val initialSize = requireConfigInt(config, "postgres.pool.initialSize", min = 0, max = maxSize)
    val maxAcquireTimeSeconds = requireConfigLong(config, "postgres.pool.maxAcquireTimeSeconds", min = 1, max = 600)
    val maxIdleTimeSeconds = requireConfigLong(config, "postgres.pool.maxIdleTimeSeconds", min = 1, max = 86400)
    // 0 = off (PostgreSQL's own meaning); see DEFAULT_IDLE_IN_TRANSACTION_TIMEOUT for the default and why.
    val idleInTransactionTimeoutSeconds = requireConfigLong(config, "postgres.pool.idleInTransactionTimeoutSeconds", min = 0, max = 86400)
    // application_name = hammurabi on every pooled connection by default (deliberate — ops can count
    // this instance's own connections in pg_stat_activity, and ConnectionPoolTest relies on it);
    // overridable per test application instance so overlapping test apps sharing the
    // Testcontainer never share one count.
    val applicationName = config.propertyOrNull("postgres.pool.applicationName")?.getString() ?: "hammurabi"
    return PoolBounds(maxSize, initialSize, maxAcquireTimeSeconds, maxIdleTimeSeconds, idleInTransactionTimeoutSeconds, applicationName)
}

/**
 * Connects Exposed to a bounded R2DBC [ConnectionPool] instead of a raw per-transaction
 * connection factory (`.claude/docs/persistence.md` "Connection pool"): a plain
 * `r2dbc:postgresql://` connect opens one PostgreSQL backend per `suspendTransaction` with
 * nothing capping how many run at once — measured in Lettuce, v3.16.1: a 120-parallel burst
 * against one endpoint took ALL 100 backends of PostgreSQL's default `max_connections` (6 × 500
 * "too many clients", 7 × 401 because the JWT validation's blocklist read failed too — fixed
 * there in v3.16.2 by the same 500-not-401 change ported into `plugins/Security.kt` alongside
 * this pool); pooled, the same burst peaks at `maxSize` = 20.
 *
 * [ConnectionFactoryOptions.parse] plus the user/password/application-name mutations produce
 * [options], from which [ConnectionFactories.get] resolves the PLAIN (unpooled) PostgreSQL
 * factory that [ConnectionPool] then wraps. Exposed's
 * `R2dbcDatabase.connect(connectionFactory, databaseConfig, ...)` overload derives its SQL
 * dialect and reported URL from `databaseConfig.connectionFactoryOptions` alone — it only calls
 * `ConnectionFactories.get(options)` itself when the `connectionFactory` argument is null, and
 * otherwise reads `getDialectName`/`getUrlString` straight off `options` — so [options] (still
 * carrying `driver=postgresql`) is threaded into `databaseConfig` unchanged even though actual
 * traffic goes through the pool. The pool is disposed on [ApplicationStopped] so the hundreds of
 * `testApplication`s the suite boots each release their connections.
 */
private fun Application.connectPooled(): R2dbcDatabase {
    val config = environment.config
    val bounds = readPoolBounds(config)
    val options = ConnectionFactoryOptions.parse(config.property("postgres.r2dbcUrl").getString())
        .mutate()
        .option(ConnectionFactoryOptions.USER, config.property("postgres.user").getString())
        .option(ConnectionFactoryOptions.PASSWORD, config.property("postgres.password").getString())
        .option(PostgresqlConnectionFactoryProvider.APPLICATION_NAME, bounds.applicationName)
        .build()
    val (database, pool) = connectPooledDatabase(options, bounds)
    monitor.subscribe(ApplicationStopped) { pool.dispose() }
    attributes.put(PoolStatsKey) { pool.snapshot() }
    return database
}

internal fun ConnectionPool.snapshot(): PoolSnapshot? =
    metrics.orElse(null)?.let {
        PoolSnapshot(it.acquiredSize(), it.idleSize(), it.pendingAcquireSize(), it.allocatedSize(), it.maxAllocatedSize)
    }

/**
 * Distinct SQL texts each pooled connection keeps as a cached, named server-side prepared statement
 * (r2dbc-postgresql's `preparedStatementCacheQueries`; the driver's default, -1, is unbounded and never
 * closes one). Hammurabi's statements are a few hundred fixed texts (Exposed's own plus the quantized multi-row
 * inserts of `MultiRowInsert.kt`); 256 keeps the hot ones and lets an LRU eviction close the rest, so a
 * long-lived connection's backend memory stays bounded.
 */
internal const val PREPARED_STATEMENT_CACHE_QUERIES = 256

/**
 * PostgreSQL's `idle_in_transaction_session_timeout` for every pooled connection (`postgres.pool.idleInTransactionTimeoutSeconds`,
 * sent as a startup parameter, so it is the session default — it also overrides an `ALTER ROLE/DATABASE … SET` of the same
 * setting — and no `SET` ever touches it): the server ends a session that sits idle INSIDE a transaction for longer, rolling the
 * transaction back and releasing its locks. It is the backstop for a session whose client stopped talking to it with a
 * transaction open — the r2dbc-postgresql socket leak `LeakedSocketGuard.kt` closes is the one seen, a
 * frozen request thread or a coroutine stuck mid-transaction are the others. An idle gap inside a transaction can never be longer than
 * the transaction, and no transaction spans an outbound call or a mail send, and every one is a few statements, so 5 minutes is
 * far beyond any legitimate gap. It ends only an IDLE session — one stuck `active` (in `ClientWrite`) is the guard's job.
 */
internal val DEFAULT_IDLE_IN_TRANSACTION_TIMEOUT: Duration = Duration.ofMinutes(5)

private const val IDLE_IN_TRANSACTION_TIMEOUT = "idle_in_transaction_session_timeout"

/**
 * [options] plus the `idle_in_transaction_session_timeout` startup parameter, unless the URL already set one (an operator's
 * `options=` wins). The driver takes `options` as a map or as its `key=value;key=value` string form.
 */
internal fun withIdleInTransactionTimeout(options: ConnectionFactoryOptions, timeout: Duration): ConnectionFactoryOptions {
    val millis = timeout.toMillis().toString()
    val existing = if (options.hasOption(STARTUP_OPTIONS)) options.getValue(STARTUP_OPTIONS) else null
    val alreadySet = when (existing) {
        null -> false
        is Map<*, *> -> existing.containsKey(IDLE_IN_TRANSACTION_TIMEOUT)
        else -> IDLE_IN_TRANSACTION_TIMEOUT in existing.toString()
    }
    if (alreadySet) return options
    val merged: Any = when (existing) {
        null -> mapOf(IDLE_IN_TRANSACTION_TIMEOUT to millis)
        is Map<*, *> -> existing + (IDLE_IN_TRANSACTION_TIMEOUT to millis)
        else -> "$existing;$IDLE_IN_TRANSACTION_TIMEOUT=$millis"
    }
    return options.mutate().option(STARTUP_OPTIONS, merged).build()
}

// The driver's `options` option is typed Map<String, String>, but a URL's `?options=` arrives as its string form.
@Suppress("UNCHECKED_CAST") // reading and writing the one option whose declared type the URL form does not honour
private val STARTUP_OPTIONS = PostgresqlConnectionFactoryProvider.OPTIONS as Option<Any>

/**
 * The pool construction itself, shared by [connectPooled] (production and every `testApplication`)
 * and the test harness's own direct-access database (`sharedDatabaseForTests()`, which had been an
 * UNPOOLED connect paying a fresh PostgreSQL backend, ~4 ms, per transaction). The caller owns
 * disposing the returned [ConnectionPool].
 */
internal fun connectPooledDatabase(
    options: ConnectionFactoryOptions,
    maxSize: Int,
    initialSize: Int,
    maxAcquireTime: Duration,
    maxIdleTime: Duration,
    idleInTransactionTimeout: Duration = DEFAULT_IDLE_IN_TRANSACTION_TIMEOUT,
): Pair<R2dbcDatabase, ConnectionPool> {
    // Bound the driver's prepared-statement cache (its default is unbounded, and every cached text stays a
    // named server-side statement for the connection's life): see PREPARED_STATEMENT_CACHE_QUERIES.
    val cached = if (options.hasOption(PostgresqlConnectionFactoryProvider.PREPARED_STATEMENT_CACHE_QUERIES)) {
        options
    } else {
        options.mutate()
            .option(PostgresqlConnectionFactoryProvider.PREPARED_STATEMENT_CACHE_QUERIES, PREPARED_STATEMENT_CACHE_QUERIES)
            .build()
    }
    LeakedSockets.checkSupported()
    // The decorators sit below the pool: the remembered statement timeout belongs to one physical connection
    // (StatementTimeoutCache.kt), and the pool's destroy of a broken connection must reach the socket guard (LeakedSocketGuard.kt).
    // The detaching one ends the subscriber chain reactor-netty keeps on each channel at its bridge, so it never reaches the pool's
    // borrower and the creating caller's frame (DetachingConnectionFactory.kt); it is OUTERMOST so an
    // orphan it closes is the decorated connection, whose close reaches the socket guard.
    val rawFactory = DetachingConnectionFactory(
        StatementTimeoutCachingConnectionFactory(
            LeakedSocketClosingConnectionFactory(ConnectionFactories.get(withIdleInTransactionTimeout(cached, idleInTransactionTimeout))),
        ),
    )
    val pool = ConnectionPool(
        ConnectionPoolConfiguration.builder(rawFactory)
            .maxSize(maxSize)
            .initialSize(initialSize)
            // r2dbc-pool 1.0.2 builds create() as `Mono.defer { acquire.timeout(maxAcquireTime) }.retry(acquireRetry)`
            // with acquireRetry defaulting to 1, so the effective acquire deadline is ~2x maxAcquireTime (the
            // retried waiter re-queues). Kept deliberately: the same retry transparently replaces a connection that
            // fails LOCAL validation (closed by a Postgres/pod restart). `.claude/docs/persistence.md`.
            .maxAcquireTime(maxAcquireTime)
            .maxIdleTime(maxIdleTime)
            .build(),
    )
    val databaseConfig = R2dbcDatabaseConfig.Builder().apply {
        connectionFactoryOptions = options
        // ONE attempt per suspendTransaction: Exposed's default of three retries any
        // R2dbcException, and the pool's acquire timeout is one — retrying a saturated pool
        // three times would turn the acquire budget into 3x the queueing per request exactly
        // when the pool is already full. Hammurabi has no path relying on Exposed's retry.
        defaultMaxAttempts = 1
    }
    return R2dbcDatabase.connect(connectionFactory = pool, databaseConfig = databaseConfig) to pool
}

private fun connectPooledDatabase(options: ConnectionFactoryOptions, bounds: PoolBounds) = connectPooledDatabase(
    options,
    maxSize = bounds.maxSize,
    initialSize = bounds.initialSize,
    maxAcquireTime = Duration.ofSeconds(bounds.maxAcquireTimeSeconds),
    maxIdleTime = Duration.ofSeconds(bounds.maxIdleTimeSeconds),
    idleInTransactionTimeout = Duration.ofSeconds(bounds.idleInTransactionTimeoutSeconds),
)

/**
 * The fail-closed pool check of production mode: a search holds ONE pooled connection while it runs, so the process cap must stay below
 * the pool, or a flood of searches could take every connection. Development mode skips it: tests run tiny pools on purpose.
 */
internal fun requireSearchersUnderPool(searchMaxConcurrent: Int, poolMaxSize: Int) {
    check(searchMaxConcurrent < poolMaxSize) {
        "Config \"search.maxConcurrent\" ($searchMaxConcurrent) must stay below \"postgres.pool.maxSize\" ($poolMaxSize), " +
            "so searches can never take the whole pool"
    }
}

/**
 * The DI composition root: connects the one R2DBC database (through the bounded pool above) and
 * publishes every service into [Application.attributes]. Feature modules read their services back
 * via the AttributeKey — application.yaml runs this module before any route module, so the keys
 * are always present.
 */
suspend fun Application.configureDatabase() {
    // The full-text search's process cap (`AdrListService`), boot-validated here, once; in production it must stay below the pool.
    val searchMaxConcurrent = requireConfigInt(environment.config, "search.maxConcurrent", min = 1, max = 16)
    if (!developmentMode) requireSearchersUnderPool(searchMaxConcurrent, readPoolBounds(environment.config).maxSize)
    val database = connectPooled()
    val userService = UserService(database)
    attributes.put(R2dbcDatabaseKey, database)
    attributes.put(UserServiceKey, userService)
    val teamService = TeamService(database)
    attributes.put(TeamServiceKey, teamService)
    // The ADR aggregate (V10-V14): the history service is shared by the writes and the expiry sweep (`adrs/AdrExpirySweep.kt`); the
    // discussion service (V12) writes its entries and serves the counts the ADR rows carry.
    // The notices (V17, `notifications/`) are offered every event the history records, in the write's own transaction (`AdrNotices`).
    // Its per-actor mail budget (V21, boot-validated): the most email-eligible notices one actor's writes make in a UTC day; the bell
    // is untouched.
    val emailBudget = NotificationEmailBudget(
        perDay = requireConfigInt(
            environment.config, "notifications.email.maxNoticesPerActorPerDay", min = 1, max = MAX_EMAIL_BUDGET_PER_ACTOR,
        ),
        clock = ::nowMillis,
    )
    val notifications = NotificationService(database, emailBudget)
    attributes.put(NotificationServiceKey, notifications)
    val adrEvents = AdrEventService(database, notifications)
    attributes.put(AdrEventServiceKey, adrEvents)
    val adrParticipants = AdrParticipantService(adrEvents)
    val adrDiscussion = AdrDiscussionService(database, adrParticipants, adrEvents)
    attributes.put(AdrDiscussionServiceKey, adrDiscussion)
    // The tag registry (V13, `tags/`) and the ADR's two organising links (V13 `adr_tags`, V14 `supersedes_id`).
    attributes.put(TagCategoryServiceKey, TagCategoryService(database))
    val adrTags = AdrTagService(adrEvents)
    val adrSuccessors = AdrSuccessorService(adrEvents)
    // The conformance service as `adrs/` sees it (the client `configureToadie` published: DISABLED answers when the integration is off).
    val toadieConfig = attributes[ToadieConfigKey]
    val conformance = ToadieConformanceGateway(
        attributes[ToadieClientKey], toadieConfig.enabled, toadieConfig.browserUrl, toadieConfig.evidenceHosts, developmentMode,
    )
    val adrService = AdrService(database, adrParticipants, adrEvents, adrDiscussion, adrTags, adrSuccessors, conformance)
    attributes.put(AdrServiceKey, adrService)
    // The waivers (V26, 1.7.0): a deployment without the integration takes none.
    attributes.put(
        AdrWaiverServiceKey,
        AdrWaiverService(
            database, adrParticipants, adrEvents, toadieConfig.enabled, appUrlLength = mailAppUrl()?.length ?: DEFAULT_APP_URL_LENGTH,
        ),
    )
    // The proxies of Toadie's summary, records and preview (1.4.0): they hold the 60 s summary cache the push's delivery invalidates.
    val conformanceService = AdrConformanceService(adrService)
    attributes.put(AdrConformanceServiceKey, conformanceService)
    // What the Toadie outbox sweep reads of an ADR (`toadie/`'s view over `adrs/`'s reader), and the cache drop a delivered push owes.
    attributes.put(RuleSourceKey, ToadieRuleSource(AdrRuleReader(adrService)))
    attributes.put(WaiverSourceKey, ToadieWaiverSource(AdrWaiverReader(database)))
    val onRuleDelivered: (Long) -> Unit = { adrId -> conformanceService.invalidate(adrId.toUInt()) }
    attributes.put(RuleDeliveredKey, onRuleDelivered)
    // The list and the full-text search (V15) under their own deadline and concurrency cap; the saved filters (V16, `lenses/`).
    val searchTimeoutSeconds = requireConfigInt(environment.config, "search.timeoutSeconds", min = 1, max = 30)
    attributes.put(
        AdrListServiceKey,
        AdrListService(database, adrParticipants, adrDiscussion, adrTags, searchTimeoutSeconds, searchMaxConcurrent),
    )
    // The Markdown export (0.8.0): reads the ADR, its people, tags, links and first activation.
    attributes.put(AdrExportServiceKey, AdrExportService(database, adrParticipants, adrTags, adrSuccessors, adrEvents))
    // The decision log (0.9.0): counts, the in-force groups and three short lists in one read transaction.
    val expiringSoonDays = requireConfigInt(environment.config, "adrs.overview.expiringSoonDays", min = 1, max = OVERVIEW_EXPIRING_DAYS_MAX)
    attributes.put(AdrOverviewServiceKey, AdrOverviewService(database, adrParticipants, expiringSoonDays))
    val expiryReminderDays = requireConfigInt(environment.config, "adrs.expiry.reminderDays", min = 0, max = MAX_REMINDER_DAYS)
    attributes.put(AdrMyWorkServiceKey, AdrMyWorkService(database, expiryReminderDays))
    attributes.put(LensServiceKey, LensService(database))
    attributes.put(
        TokenBlocklistServiceKey,
        TokenBlocklistService(
            database,
            replayGraceMillis = requireConfigLong(
                environment.config, "security.refresh.replayGraceSeconds", min = 0, max = 600,
            ) * 1000,
        ),
    )
    // Persisted single-use reset links (V8): the lifetime is boot-validated, 1 second .. 1 hour.
    attributes.put(
        PasswordResetServiceKey,
        PasswordResetService(
            database,
            ttlMillis = requireConfigLong(environment.config, "security.passwordReset.tokenTtlSeconds", min = 1, max = 3600) * 1000,
        ),
    )
}
