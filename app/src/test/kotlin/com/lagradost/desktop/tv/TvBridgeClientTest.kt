package com.lagradost.desktop.tv

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The app's side of the phone typing bridge, against a fake bridge socket: opening a field sends its focus (label, text, password flag,
 * action), phone text replaces the field's text and is not echoed back, remote typing goes as a value line, the phone's action is
 * delivered, closing sends focus:false and closes, a stopped bridge is quiet, a restarted bridge is connected again with back-off and
 * gets the focus again with the latest text, and bad or oversized lines are ignored or drop only the connection.
 */
class TvBridgeClientTest {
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

    private fun client(
        bridge: TvFakeBridge,
        main: (() -> Unit) -> Unit = { it() },
        log: (String) -> Unit = {},
        transport: (String) -> TvBridgeTransport = { bridge.open() },
    ) = TvBridgeClient(
        socketPath = { "/fake/gtvbridge.sock" },
        transport = transport,
        exists = { bridge.exists },
        main = main,
        log = log,
        initialBackoffMs = 20,
        maxBackoffMs = 80,
    )

    @Test
    fun aKeyboardSendsItsFocusAndEveryRemoteChangeAndGetsThePhonesTextAndAction() {
        val bridge = TvFakeBridge()
        val logs = CopyOnWriteArrayList<String>()
        val texts = LinkedBlockingQueue<String>()
        val actions = AtomicInteger(0)
        val client = client(bridge, log = { logs += it })
        try {
            assertFalse(client.connected.value, "nothing is connected before a keyboard opens")
            assertEquals(0, bridge.opened.get(), "no socket is opened before a keyboard opens")
            val token = Any()
            client.focus(TvBridgeField(token, "Search", "abc", false, "search", onText = { texts.put(it) }, onAction = { actions.incrementAndGet() }))
            val c = bridge.awaitConnection()
            val focus = obj(c.next())
            assertEquals(true, focus.bool("focus"))
            assertEquals("Search", focus.str("label"))
            assertEquals("abc", focus.str("value"))
            assertEquals(false, focus.bool("password"))
            assertEquals("search", focus.str("action"))
            waitUntil { client.connected.value }

            // the remote types: the whole new text goes to the phone
            client.updateValue(token, "abcd")
            val value = obj(c.next())
            assertEquals("abcd", value.str("value"))
            // the same text again is not sent twice
            client.updateValue(token, "abcd")
            assertNull(c.poll(), "the same text is not sent again")

            // the phone typed the whole text: it reaches the field, and the keyboard applying it does not echo it back
            c.send("""{"text":"hello"}""")
            assertEquals("hello", texts.poll(3_000, TimeUnit.MILLISECONDS))
            client.updateValue(token, "hello")
            assertNull(c.poll(200), "the text the phone typed must not be sent back as a value (no echo loop)")

            // a remote change after the phone's text goes back with the new whole text
            client.updateValue(token, "hello!")
            assertEquals("hello!", obj(c.next()).str("value"))

            // the phone's Enter/Search/Done is delivered as the keyboard's Done
            c.send("""{"action":true}""")
            waitUntil { actions.get() == 1 }

            // the keyboard closes: focus:false, then the connection is closed
            client.blur(token)
            assertEquals(false, obj(c.next()).bool("focus"))
            waitUntil { c.closedByApp }
            waitUntil { !client.connected.value }
            assertNull(c.poll(100), "nothing is sent after the blur")
            assertTrue(logs.isNotEmpty() && logs.all { it == "phone typing bridge: connected" || it == "phone typing bridge: disconnected" }, "the log has the connection state only: $logs")
            assertTrue(logs.none { it.contains("hello") || it.contains("abc") || it.contains("abcd") }, "no typed text in the log: $logs")
        } finally {
            client.close()
        }
    }

    @Test
    fun aPasswordFieldIsMarkedAsSuchAndItsTextNeverReachesTheLog() {
        val bridge = TvFakeBridge()
        val logs = CopyOnWriteArrayList<String>()
        val texts = LinkedBlockingQueue<String>()
        val client = client(bridge, log = { logs += it })
        try {
            val token = Any()
            client.focus(TvBridgeField(token, "Password", "old secret", true, "done", onText = { texts.put(it) }))
            val c = bridge.awaitConnection()
            val focus = obj(c.next())
            assertEquals(true, focus.bool("password"), "the bridge is told this is a password field")
            assertEquals("", focus.str("value"))
            c.send("""{"text":"new secret"}""")
            assertEquals("new secret", texts.poll(3_000, TimeUnit.MILLISECONDS))
            client.updateValue(token, "new secret")
            assertNull(c.poll(150), "the phone's own text is not echoed back")
            client.updateValue(token, "new secret2")
            assertNull(c.poll(150), "local password edits are not sent to the bridge")
            client.blur(token)
            c.next()
            waitUntil { !client.connected.value }
            assertTrue(logs.none { it.contains("secret") }, "passwords and typed text never reach the log: $logs")
        } finally {
            client.close()
        }
    }

    @Test
    fun aMissingBridgeIsQuietAndTheKeyboardConnectsWhenTheBridgeStartsLater() {
        val bridge = TvFakeBridge(initialExists = false)
        val logs = CopyOnWriteArrayList<String>()
        val client = client(bridge, log = { logs += it })
        try {
            val token = Any()
            client.focus(TvBridgeField(token, "Search", "abc", false, "search"))
            Thread.sleep(150)
            assertEquals(0, bridge.opened.get(), "no connection is attempted while there is no socket file")
            assertFalse(client.connected.value)
            assertTrue(logs.isEmpty(), "a missing bridge logs nothing: $logs")
            // the remote keeps typing: nothing is sent, nothing breaks
            client.updateValue(token, "abcd")
            assertTrue(logs.isEmpty())
            // the bridge starts: the socket appears, the app connects with back-off and its focus carries the latest text
            bridge.exists = true
            val c = bridge.awaitConnection(3_000)
            val focus = obj(c.next())
            assertEquals(true, focus.bool("focus"))
            assertEquals("abcd", focus.str("value"))
            waitUntil { client.connected.value }
            client.blur(token)
            assertEquals(false, obj(c.next()).bool("focus"))
            waitUntil { c.closedByApp }
            assertTrue(logs.none { it.contains("abcd") })
        } finally {
            client.close()
        }
    }

    @Test
    fun aBridgeThatRefusesTheConnectionIsRetriedAndThenConnected() {
        val bridge = TvFakeBridge()
        val logs = CopyOnWriteArrayList<String>()
        val attempts = AtomicInteger(0)
        val client = client(bridge, log = { logs += it }, transport = {
            if (attempts.incrementAndGet() <= 2) throw java.io.IOException("connection refused")
            bridge.open()
        })
        try {
            val token = Any()
            client.focus(TvBridgeField(token, "Search", "", false, "search"))
            val c = bridge.awaitConnection(3_000)
            assertEquals(3, attempts.get(), "two refused attempts, then the open one (each after a growing pause)")
            assertEquals(true, obj(c.next()).bool("focus"))
            waitUntil { client.connected.value }
            client.blur(token)
            c.next()
            waitUntil { c.closedByApp }
            assertTrue(logs.none { it.contains("refused", ignoreCase = true) })
        } finally {
            client.close()
        }
    }

    @Test
    fun aRestartedBridgeIsConnectedAgainWithBackOffAndTheFocusIsResentWithTheLatestText() {
        val bridge = TvFakeBridge()
        val client = client(bridge)
        try {
            val token = Any()
            client.focus(TvBridgeField(token, "Search", "start", false, "search"))
            val c1 = bridge.awaitConnection()
            assertEquals("start", obj(c1.next()).str("value"))
            waitUntil { client.connected.value }
            client.updateValue(token, "started")
            assertEquals("started", obj(c1.next()).str("value"))

            // the bridge restarts: the old connection ends
            c1.endFromBridge()
            waitUntil { !client.connected.value }
            // the remote keeps typing while the bridge is away: nothing can be sent, but the text is kept for the next focus
            client.updateValue(token, "typed while away")

            val c2 = bridge.awaitConnection(3_000)
            assertEquals(2, bridge.opened.get(), "a second connection was opened (the bridge restarted)")
            val focus = obj(c2.next())
            assertEquals(true, focus.bool("focus"), "after a reconnect the app sends its focus again")
            assertEquals("Search", focus.str("label"))
            assertEquals("typed while away", focus.str("value"), "the new focus carries the text the field holds now")
            assertEquals("search", focus.str("action"))
            waitUntil { client.connected.value }
            assertTrue(c1.closedByApp || c1.poll(50) == null)

            client.blur(token)
            assertEquals(false, obj(c2.next()).bool("focus"))
            waitUntil { c2.closedByApp }
        } finally {
            client.close()
        }
    }

    @Test
    fun badLinesAndOversizedValuesAreIgnoredAndAnOversizedLineDropsTheConnectionWhichReconnects() {
        val bridge = TvFakeBridge()
        val texts = LinkedBlockingQueue<String>()
        val actions = AtomicInteger(0)
        val client = client(bridge)
        try {
            val token = Any()
            client.focus(TvBridgeField(token, "Search", "", false, "search", onText = { texts.put(it) }, onAction = { actions.incrementAndGet() }))
            val c1 = bridge.awaitConnection()
            c1.next()
            waitUntil { client.connected.value }

            // malformed JSON, wrong types, action false, unknown fields alone and an oversized text value: ignored, the connection stays
            for (bad in listOf(
                "not json", "[]", "{oops", """{"text":42}""", """{"text":null}""", """{"action":"yes"}""", """{"action":false}""",
                """{"unknown":1}""", "{}", """{"text":"""" + "a".repeat(4001) + """"}""",
            )) c1.send(bad)
            c1.send("""{"text":"ok","future":true}""")
            assertEquals("ok", texts.poll(3_000, TimeUnit.MILLISECONDS), "the good line after the bad ones still arrives")
            Thread.sleep(100)
            assertTrue(client.connected.value, "the connection stays after ignored lines")
            assertNull(c1.poll(80), "ignored lines cause no reply")
            assertEquals(0, actions.get(), "action:false is not a press")

            // a line over 64 KiB is not read into memory: the connection is closed and the app connects again, focus first
            c1.send("""{"text":"""" + "b".repeat(TvBridgeProtocol.MAX_LINE_BYTES + 500) + """"}""")
            val c2 = bridge.awaitConnection(3_000)
            val focus = obj(c2.next())
            assertEquals(true, focus.bool("focus"))
            assertEquals("ok", focus.str("value"), "the oversized text was not taken: the field still holds the text from before (ok)")
            waitUntil { c1.closedByApp }
            waitUntil { client.connected.value }
            assertNull(texts.poll(150, TimeUnit.MILLISECONDS), "the oversized text was never delivered")
            // the new connection works
            c2.send("""{"text":"after"}""")
            assertEquals("after", texts.poll(3_000, TimeUnit.MILLISECONDS))
            client.blur(token)
            assertEquals(false, obj(c2.next()).bool("focus"))
            waitUntil { c2.closedByApp }
        } finally {
            client.close()
        }
    }

    @Test
    fun thePhoneGetsTheActionOnlyWhileTheFieldIsTheOneItBelongsTo() {
        val bridge = TvFakeBridge()
        val texts = LinkedBlockingQueue<String>()
        val actions = AtomicInteger(0)
        val client = client(bridge)
        try {
            val first = Any()
            client.focus(TvBridgeField(first, "First", "", false, "done", onText = { texts.put("first:$it") }, onAction = { actions.incrementAndGet() }))
            val c = bridge.awaitConnection()
            c.next()
            waitUntil { client.connected.value }
            // a second keyboard opens (the first was not blurred, as when Done opens the next one): the old field is left (focus:false,
            // connection closed) and the new one is registered on a fresh connection
            val second = Any()
            client.focus(TvBridgeField(second, "Second", "xy", false, "next", onText = { texts.put("second:$it") }, onAction = { actions.incrementAndGet() }))
            assertEquals(false, obj(c.next()).bool("focus"), "the old field's focus is left first")
            waitUntil { c.closedByApp }
            val c2 = bridge.awaitConnection(3_000)
            val focus = obj(c2.next())
            assertEquals("Second", focus.str("label"))
            assertEquals(true, focus.bool("focus"))
            assertEquals("xy", focus.str("value"))
            assertEquals("next", focus.str("action"))
            // a late message for the old field's token (lost on the wire before the switch) is ignored
            client.updateValue(first, "stale")
            assertNull(c2.poll(100), "a value for a field that is no longer focused is not sent")
            c2.send("""{"text":"xyz"}""")
            assertEquals("second:xyz", texts.poll(3_000, TimeUnit.MILLISECONDS))
            client.blur(first)
            assertTrue(client.connected.value, "blurring a field that is not the focused one changes nothing")
            client.blur(second)
            assertEquals(false, obj(c2.next()).bool("focus"))
            waitUntil { !client.connected.value }
        } finally {
            client.close()
        }
    }

    @Test
    fun closingTheAppSaysTheFocusLeftAndClosesTheSocket() {
        val bridge = TvFakeBridge()
        val client = client(bridge)
        try {
            val token = Any()
            client.focus(TvBridgeField(token, "Search", "abc", false, "search"))
            val c = bridge.awaitConnection()
            c.next()
            waitUntil { client.connected.value }
            client.close()
            assertEquals(false, obj(c.next(500)).bool("focus"), "closing the app tells the bridge the focus left")
            waitUntil { c.closedByApp }
            assertFalse(client.connected.value)
            // closing again is harmless
            client.close()
        } finally {
            client.close()
        }
    }

    @Test
    fun withoutASocketForThisFieldNothingIsTriedAtAll() {
        val bridge = TvFakeBridge()
        val client = TvBridgeClient(
            socketPath = { null }, transport = { bridge.open() }, exists = { bridge.exists }, main = { it() },
            initialBackoffMs = 20, maxBackoffMs = 80,
        )
        try {
            val token = Any()
            client.focus(TvBridgeField(token, "Search", "abc", false, "search"))
            Thread.sleep(100)
            assertEquals(0, bridge.opened.get(), "not TV mode on Linux (or no runtime directory): no socket is opened, no retry is made")
            assertFalse(client.connected.value)
            client.updateValue(token, "abcd")
            client.blur(token)
            assertNull(bridge.connectionOrNull(50))
        } finally {
            client.close()
        }
    }
}
