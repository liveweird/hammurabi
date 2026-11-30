package ch.nokillswit

import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryOptions
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig
import org.reactivestreams.Publisher
import reactor.core.publisher.Mono
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * A test seam for "this ONE statement of the code under test fails": an unpooled connection to the shared test container whose
 * `createStatement(sql)` throws [message] (an `IllegalStateException`) for every statement [failOn] picks and delegates every other one.
 * Hand [database] to a service built by hand (the outbox of a `SweepRig`) to make its settle, its reschedule or its lift fail on purpose,
 * with a message a log line must never repeat.
 */
class FailingStatements(private val message: String, private val failOn: (String) -> Boolean) {
    val database: R2dbcDatabase by lazy {
        val options = ConnectionFactoryOptions.parse(PostgresTestSupport.r2dbcUrl)
            .mutate()
            .option(ConnectionFactoryOptions.USER, PostgresTestSupport.user)
            .option(ConnectionFactoryOptions.PASSWORD, PostgresTestSupport.password)
            .build()
        val config = R2dbcDatabaseConfig.Builder().apply {
            connectionFactoryOptions = options
            defaultMaxAttempts = 1
        }
        R2dbcDatabase.connect(connectionFactory = Failing(ConnectionFactories.get(options)), databaseConfig = config)
    }

    private inner class Failing(private val delegate: ConnectionFactory) : ConnectionFactory by delegate {
        override fun create(): Publisher<out Connection> = Mono.from(delegate.create()).map { connection -> failing(connection) }
    }

    private fun failing(connection: Connection): Connection =
        Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            if (method.name == "createStatement" && args?.size == 1 && failOn(args[0] as String)) throw IllegalStateException(message)
            try {
                if (args == null) method.invoke(connection) else method.invoke(connection, *args)
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }
        } as Connection
}
