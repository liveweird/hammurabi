package ch.nokillswit

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import java.net.ServerSocket
import java.util.concurrent.Executors

/** An SMTP server that refuses every recipient and, like real servers, echoes the address in the refusal. */
internal class RefusingSmtp(port: Int) : AutoCloseable {
    private val server = ServerSocket(port)
    private val executor = Executors.newSingleThreadExecutor()

    /** Set once the server has refused a RCPT, so the test proves the failure it scans for really happened. */
    @Volatile var refusedRecipient = false

    init {
        executor.submit {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: java.io.IOException) {
                    break
                }
                socket.use { serve(it) }
            }
        }
    }

    private fun serve(socket: java.net.Socket) {
        val reader = socket.getInputStream().bufferedReader()
        val writer = socket.getOutputStream().bufferedWriter()
        fun reply(line: String) {
            writer.write("$line\r\n")
            writer.flush()
        }
        reply("220 localhost")
        while (true) {
            val line = reader.readLine() ?: break
            when {
                line.startsWith("RCPT TO:") -> {
                    refusedRecipient = true
                    reply("550 5.1.1 ${line.removePrefix("RCPT TO:")} recipient refused")
                }
                line.startsWith("QUIT") -> {
                    reply("221 bye")
                    break
                }
                else -> reply("250 ok")
            }
        }
    }

    override fun close() {
        server.close()
        executor.shutdownNow()
    }
}

/** Everything a log event can carry, as one string (what a leak check scans). */
internal fun ILoggingEvent.renderedForLeakCheck(): String = buildString {
    append(formattedMessage).append(' ').append(message)
    argumentArray?.forEach { append(' ').append(it) }
    keyValuePairs?.forEach { append(' ').append(it.key).append('=').append(it.value) }
    throwableProxy?.let { append(' ').append(ThrowableProxyUtil.asString(it)) }
}
