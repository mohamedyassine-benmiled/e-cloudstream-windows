package com.lagradost.desktop.tv

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * End to end over a real Unix domain socket (JDK 21 opens AF_UNIX sockets on Windows as well as on Linux): a fake bridge server accepts the
 * app's connection, sends phone text and the action, sends bad lines and a line over 64 KiB, and drops the connection as a restarting
 * bridge would; the app's own socket code ([UnixTvBridgeTransport], [TvBridgeLineReader]) connects, reconnects with back-off and sends its
 * focus again with the current text.
 */
class TvBridgeUnixSocketTest {
    private class ServerConnection(val ch: SocketChannel, val name: String) {
        private val reader = BufferedReader(Channels.newReader(ch, Charsets.UTF_8))
        val lines = LinkedBlockingQueue<String>()
        @Volatile
        var ended = false
        private val thread = Thread {
            try {
                while (true) {
                    val l = reader.readLine() ?: break
                    lines.put(l)
                }
            } catch (_: Throwable) {
            } finally {
                ended = true
            }
        }.apply { isDaemon = true; start() }

        /** Sends one line; a write that fails because the app closed the connection (an oversized line) is ignored here */
        fun send(line: String) {
            val b = ByteBuffer.wrap((line + "\n").toByteArray(Charsets.UTF_8))
            runCatching { while (b.hasRemaining()) ch.write(b) }
        }

        fun next(timeoutMs: Long = 3_000): String = lines.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: error("$name: the app sent nothing")
        fun poll(timeoutMs: Long = 150): String? = lines.poll(timeoutMs, TimeUnit.MILLISECONDS)
        fun close() {
            runCatching { ch.close() }
        }
    }

    private fun obj(line: String): JsonObject = Json.parseToJsonElement(line).jsonObject
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content
    private fun JsonObject.bool(k: String) = this[k]?.jsonPrimitive?.boolean

    private fun waitUntil(timeoutMs: Long = 3_000, what: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (what()) return
            Thread.sleep(10)
        }
        assertTrue(what(), "timed out after ${timeoutMs}ms")
    }

    private fun accept(server: ServerSocketChannel, timeoutMs: Long = 3_000): SocketChannel? {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            val c = runCatching { server.accept() }.getOrNull()
            if (c != null) return c
            Thread.sleep(10)
        }
        return null
    }

    @Test
    fun theRealUnixSocketCarriesFocusTextActionAndSurvivesABridgeRestart() {
        val dir = Files.createTempDirectory("cs3d-tvbridge-sock").toFile()
        val path = File(dir, "gtvbridge.sock").toPath()
        var server: ServerSocketChannel? = null
        var client: TvBridgeClient? = null
        try {
            server = try {
                ServerSocketChannel.open(StandardProtocolFamily.UNIX).also { it.bind(UnixDomainSocketAddress.of(path)) }
            } catch (_: Throwable) {
                // no AF_UNIX on this JDK/OS: the injected-channel tests cover the same protocol; nothing to do here
                return
            }
            server.configureBlocking(false)
            val texts = LinkedBlockingQueue<String>()
            val actions = AtomicInteger(0)
            val logs = CopyOnWriteArrayList<String>()
            val c = TvBridgeClient(
                socketPath = { path.toString() },
                transport = { p -> UnixTvBridgeTransport.open(p) },
                exists = { File(it).isFile },
                main = { it() },
                log = { logs += it },
                initialBackoffMs = 20,
                maxBackoffMs = 80,
            )
            client = c
            val token = Any()
            c.focus(TvBridgeField(token, "Search", "abc", false, "search", onText = { texts.put(it) }, onAction = { actions.incrementAndGet() }))
            val ch1 = accept(server) ?: error("the app did not connect to the real socket")
            val conn1 = ServerConnection(ch1, "conn1")
            val focus1 = obj(conn1.next())
            assertEquals(true, focus1.bool("focus"))
            assertEquals("Search", focus1.str("label"))
            assertEquals("abc", focus1.str("value"))
            assertEquals(false, focus1.bool("password"))
            assertEquals("search", focus1.str("action"))
            waitUntil { c.connected.value }

            // the phone types: the whole new text reaches the field; the keyboard applying it is not sent back
            conn1.send("""{"text":"hello"}""")
            assertEquals("hello", texts.poll(3_000, TimeUnit.MILLISECONDS))
            c.updateValue(token, "hello")
            assertNull(conn1.poll(150), "the text the phone typed is not echoed back")
            // remote typing goes as a value line
            c.updateValue(token, "hello!")
            assertEquals("hello!", obj(conn1.next()).str("value"))

            // garbage, wrong types and an oversized value are ignored and the connection stays
            conn1.send("not json at all")
            conn1.send("""{"text":17}""")
            conn1.send("""{"text":"""" + "x".repeat(4001) + """"}""")
            conn1.send("""{"action":true}""")
            waitUntil { actions.get() == 1 }
            conn1.send("""{"text":"hello2"}""")
            assertEquals("hello2", texts.poll(3_000, TimeUnit.MILLISECONDS))

            // the bridge restarts: the connection drops; the app reconnects and sends its focus again with the latest text
            conn1.close()
            val ch2 = accept(server) ?: error("the app did not reconnect after the bridge restarted")
            val conn2 = ServerConnection(ch2, "conn2")
            val focus2 = obj(conn2.next())
            assertEquals(true, focus2.bool("focus"), "after a reconnect the focus is sent again")
            assertEquals("Search", focus2.str("label"))
            assertEquals("hello2", focus2.str("value"), "the new focus carries the field's current text")
            assertEquals("search", focus2.str("action"))
            waitUntil { c.connected.value }

            // a line over 64 KiB (without a newline for a long time) closes the connection; the app reconnects and sends its focus again
            conn2.send("""{"text":"""" + "y".repeat(TvBridgeProtocol.MAX_LINE_BYTES + 2_000) + """"}""")
            val ch3 = accept(server) ?: error("the app did not reconnect after an oversized line")
            val conn3 = ServerConnection(ch3, "conn3")
            val focus3 = obj(conn3.next())
            assertEquals(true, focus3.bool("focus"))
            assertEquals("hello2", focus3.str("value"), "the oversized text was dropped, the field kept its text")
            waitUntil { conn2.ended }
            assertNull(texts.poll(150, TimeUnit.MILLISECONDS), "the oversized text was never delivered")

            // the keyboard closes: the bridge is told and the socket closes
            c.blur(token)
            assertEquals(false, obj(conn3.next()).bool("focus"))
            waitUntil { conn3.ended }
            waitUntil { !c.connected.value }
            assertTrue(logs.isNotEmpty() && logs.none { it.contains("hello") || it.contains("abc") || it.contains("yyy") }, "text never in the logs: $logs")
            conn2.close()
            conn3.close()
        } finally {
            client?.close()
            runCatching { server?.close() }
            runCatching { Files.deleteIfExists(path) }
            dir.deleteRecursively()
        }
    }

    @Test
    fun aRealSocketWithAPasswordFieldKeepsThePasswordOutOfTheLogs() {
        val dir = Files.createTempDirectory("cs3d-tvbridge-sock-pw").toFile()
        val path = File(dir, "gtvbridge.sock").toPath()
        var server: ServerSocketChannel? = null
        var client: TvBridgeClient? = null
        try {
            server = try {
                ServerSocketChannel.open(StandardProtocolFamily.UNIX).also { it.bind(UnixDomainSocketAddress.of(path)) }
            } catch (_: Throwable) {
                return
            }
            server.configureBlocking(false)
            val texts = LinkedBlockingQueue<String>()
            val logs = CopyOnWriteArrayList<String>()
            val c = TvBridgeClient(
                socketPath = { path.toString() }, transport = { p -> UnixTvBridgeTransport.open(p) }, exists = { File(it).isFile },
                main = { it() }, log = { logs += it }, initialBackoffMs = 20, maxBackoffMs = 80,
            )
            client = c
            val token = Any()
            c.focus(TvBridgeField(token, "Password", "hunter2", true, "done", onText = { texts.put(it) }))
            val conn = ServerConnection(accept(server) ?: error("no connection"), "conn")
            val focus = obj(conn.next())
            assertEquals(true, focus.bool("password"))
            assertEquals("hunter2", focus.str("value"))
            conn.send("""{"text":"correct horse"}""")
            assertEquals("correct horse", texts.poll(3_000, TimeUnit.MILLISECONDS))
            c.updateValue(token, "correct horse battery")
            assertEquals("correct horse battery", obj(conn.next()).str("value"))
            c.blur(token)
            assertEquals(false, obj(conn.next()).bool("focus"))
            waitUntil { conn.ended }
            assertTrue(logs.none { it.contains("hunter2") || it.contains("correct") || it.contains("battery") }, "passwords and text never in the logs: $logs")
            conn.close()
        } finally {
            client?.close()
            runCatching { server?.close() }
            runCatching { Files.deleteIfExists(path) }
            dir.deleteRecursively()
        }
    }
}
