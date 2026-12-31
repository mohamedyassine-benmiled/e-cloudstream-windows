package com.lagradost.desktop.tv

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The bridge side of a fake phone typing socket for tests: [open] is handed to [TvBridgeClient] as its transport factory and gives one
 * [TvFakeConnection] per connection (the first is the open, the next ones are reconnects after a restart). [exists] is the socket file: false
 * makes the client see no bridge at all.
 */
internal class TvFakeBridge(initialExists: Boolean = true) {
    @Volatile
    var exists: Boolean = initialExists
    val opened = AtomicInteger(0)
    val attempts = AtomicInteger(0)
    private val connections = LinkedBlockingQueue<TvFakeConnection>()

    fun open(): TvBridgeTransport {
        opened.incrementAndGet()
        val c = TvFakeConnection()
        connections.put(c)
        return c.transport
    }

    fun awaitConnection(timeoutMs: Long = 3_000): TvFakeConnection =
        connections.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: error("the app did not connect to the fake bridge")

    fun connectionOrNull(timeoutMs: Long = 120): TvFakeConnection? = connections.poll(timeoutMs, TimeUnit.MILLISECONDS)
}

/** One connection of the fake bridge: the lines the app sent (read from here) and the lines the bridge sends (written here) */
internal class TvFakeConnection {
    private val fromApp = LinkedBlockingQueue<String>()
    private val toApp = LinkedBlockingQueue<Any>()
    private val end = Any()

    @Volatile
    var closedByApp: Boolean = false
        private set

    val transport = object : TvBridgeTransport {
        override fun readLine(): String? {
            val v = toApp.take()
            return if (v === end) null else v as String
        }

        override fun writeLine(line: String) {
            if (closedByApp) throw java.io.IOException("closed")
            fromApp.put(line)
        }

        override fun close() {
            closedByApp = true
            toApp.offer(end)
        }
    }

    /** The bridge sends one line to the app */
    fun send(line: String) {
        toApp.put(line)
    }

    /** The bridge's side closes the connection (the bridge stopped or restarted) */
    fun endFromBridge() {
        toApp.put(end)
    }

    /** The next line the app sent, waiting up to [timeoutMs] */
    fun next(timeoutMs: Long = 3_000): String = fromApp.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: error("the app sent nothing")

    fun poll(timeoutMs: Long = 150): String? = fromApp.poll(timeoutMs, TimeUnit.MILLISECONDS)

    /** Everything the app sent that has not been read yet */
    val pending: List<String> get() = fromApp.toList()
}
