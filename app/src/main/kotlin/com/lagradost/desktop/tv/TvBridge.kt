package com.lagradost.desktop.tv

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The message layout and limits of the phone typing bridge's local socket (gtv-remote-bridge, "Local app socket (cooperating apps)"):
 * one JSON object per line, UTF-8, at most 64 KiB per line, at most 4000 characters of text and 120 of label. Text and passwords are never
 * written to a log, an error message or a test name.
 */
object TvBridgeProtocol {
    const val SOCKET_NAME = "gtvbridge.sock"
    /** At most 64 KiB per line; a line over that closes the connection */
    const val MAX_LINE_BYTES = 64 * 1024
    /** At most 4000 characters each way */
    const val MAX_TEXT = 4000
    const val MAX_LABEL = 120
    private val ACTIONS = setOf("unspecified", "none", "go", "search", "send", "next", "done", "previous")

    /** The socket under the user's runtime directory ($XDG_RUNTIME_DIR); null when the variable is not set */
    fun socketPath(runtimeDir: String?): String? {
        val dir = runtimeDir?.trim().orEmpty()
        if (dir.isEmpty()) return null
        return dir.trimEnd('/', '\\') + "/" + SOCKET_NAME
    }

    private fun clip(value: String, max: Int): String {
        if (value.codePointCount(0, value.length) <= max) return value
        return value.substring(0, value.offsetByCodePoints(0, max))
    }

    private fun within(value: String, max: Int): Boolean = value.codePointCount(0, value.length) <= max

    /** Text as it goes to the bridge: the limit of 4000 characters, counted as characters (code points), never splitting a surrogate pair */
    fun clipText(value: String): String = clip(value, MAX_TEXT)

    /** The focus message: the field the TV keyboard shows; sent when the keyboard opens and again after every (re)connect */
    fun focusLine(label: String, value: String, password: Boolean, action: String): String = buildJsonObject {
        put("focus", true)
        put("label", clip(label, MAX_LABEL))
        put("value", if (password) "" else clipText(value))
        put("password", password)
        put("action", if (action in ACTIONS) action else "done")
    }.toString()

    /** The text of the field changed with the remote */
    fun valueLine(value: String): String = buildJsonObject { put("value", clipText(value)) }.toString()

    /** The keyboard closed: the bridge lets the phone's keyboard go */
    const val BLUR_LINE = "{\"focus\":false}"

    /** What the bridge can tell the app */
    sealed class Inbound {
        /** The whole new text, after the phone's keyboard changed it */
        data class Text(val text: String) : Inbound()
        /** The phone pressed Enter/Search/Done */
        object Action : Inbound()
    }

    /**
     * One line from the bridge: {"text":"..."} or {"action":true}. Invalid JSON, other JSON values, wrong types, unknown fields alone,
     * {"action":false}, an oversized text and lines without a known field give null: the line is ignored and the connection stays. No
     * part of the line is repeated in an error or thrown.
     */
    fun parse(line: String): Inbound? {
        val t = line.trim()
        if (t.length < 2 || t[0] != '{' || t[t.length - 1] != '}') return null
        val obj: JsonObject = try {
            Json.decodeFromString(JsonObject.serializer(), t)
        } catch (_: Throwable) {
            return null
        }
        val text = obj["text"]
        if (text != null) {
            val p = text as? JsonPrimitive ?: return null
            if (!p.isString) return null
            val s = p.content
            return if (within(s, MAX_TEXT)) Inbound.Text(s) else null
        }
        val action = obj["action"]
        if (action != null) {
            val p = action as? JsonPrimitive ?: return null
            if (p.isString) return null
            return if (p.booleanOrNull == true) Inbound.Action else null
        }
        return null
    }
}

/** One connection's byte stream as lines of UTF-8 text without the newline. The app uses [UnixTvBridgeTransport]; tests use a fake bridge */
internal interface TvBridgeTransport : Closeable {
    /** Blocks for one line; null when the other side closed the connection; throws when it broke or a line was over the limit */
    fun readLine(): String?

    /** Writes one line; throws when the connection is gone */
    fun writeLine(line: String)

    override fun close()
}

internal class TvBridgeLineTooLongException : IOException("The phone typing bridge sent a line over ${TvBridgeProtocol.MAX_LINE_BYTES} bytes")

/**
 * Splits the bytes of the bridge socket into lines: \n or \r\n terminated, UTF-8, at most [maxBytes] bytes per line without its newline. A
 * line that grows over the limit throws [TvBridgeLineTooLongException] at once, so a broken or hostile peer cannot make the app buffer
 * without bound; the transport closes the connection then.
 */
internal class TvBridgeLineReader(private val maxBytes: Int = TvBridgeProtocol.MAX_LINE_BYTES) {
    private val line = ByteArrayOutputStream()

    fun feed(bytes: ByteArray, offset: Int, length: Int, onLine: (String) -> Unit) {
        val end = offset + length
        for (i in offset until end) {
            val b = bytes[i]
            if (b == '\n'.code.toByte()) {
                var out = line.toByteArray()
                if (out.isNotEmpty() && out[out.size - 1] == '\r'.code.toByte()) out = out.copyOf(out.size - 1)
                line.reset()
                onLine(String(out, Charsets.UTF_8))
            } else {
                if (line.size() >= maxBytes) throw TvBridgeLineTooLongException()
                line.write(b.toInt())
            }
        }
    }
}

/**
 * The real socket: a Java 16+ Unix domain socket ($XDG_RUNTIME_DIR/gtvbridge.sock). Reads block on the calling (background) thread; writes
 * are serialized so two lines can never mix.
 */
internal class UnixTvBridgeTransport private constructor(private val channel: SocketChannel) : TvBridgeTransport {
    private val buffer = ByteBuffer.allocate(16 * 1024)
    private val reader = TvBridgeLineReader()
    private val pending = ArrayDeque<String>()
    private val readLock = Any()
    private val writeLock = Any()

    override fun readLine(): String? = synchronized(readLock) {
        while (true) {
            pending.removeFirstOrNull()?.let { return it }
            buffer.clear()
            val n = try {
                channel.read(buffer)
            } catch (_: java.nio.channels.AsynchronousCloseException) {
                return null
            } catch (_: java.nio.channels.ClosedChannelException) {
                return null
            }
            if (n < 0) return null
            if (n == 0) continue
            reader.feed(buffer.array(), buffer.arrayOffset(), n) { pending.addLast(it) }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    override fun writeLine(line: String) {
        val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
        val b = ByteBuffer.wrap(bytes)
        synchronized(writeLock) {
            while (b.hasRemaining()) channel.write(b)
        }
    }

    override fun close() {
        runCatching { channel.close() }
    }

    companion object {
        /** Connects to the bridge at [path]; throws when no bridge listens there */
        fun open(path: String): UnixTvBridgeTransport {
            val ch = SocketChannel.open(StandardProtocolFamily.UNIX)
            try {
                ch.connect(UnixDomainSocketAddress.of(path))
            } catch (t: Throwable) {
                runCatching { ch.close() }
                throw t
            }
            return UnixTvBridgeTransport(ch)
        }
    }
}

/** The TV keyboard that is open now, as the bridge sees it: its title, the text it holds, whether it is a password box and its action */
internal data class TvBridgeField(
    val token: Any,
    val label: String,
    val value: String,
    val password: Boolean,
    val action: String,
    /** The phone typed this whole text: put it into the keyboard */
    val onText: (String) -> Unit = {},
    /** The phone pressed Enter/Search/Done: do what the keyboard's Done key does */
    val onAction: () -> Unit = {},
)

/**
 * The app's side of the phone typing bridge's local socket. While a TV keyboard is open the client connects to the socket, sends
 * {"focus":true,...} (again after every reconnect), hands the phone's {"text":"..."} to the field and {"action":true} to it as Done/Search,
 * sends each remote change as {"value":"..."} (not the text the phone just sent: no echo loop) and {"focus":false} when it closes. A missing
 * socket or a stopped bridge is quiet. All socket work runs on background threads. Text and passwords are never logged.
 */
internal class TvBridgeClient(
    /** The socket for this field, or null when the bridge cannot be used (not TV mode on Linux, no XDG_RUNTIME_DIR) */
    private val socketPath: (TvBridgeField) -> String?,
    private val transport: (String) -> TvBridgeTransport,
    private val exists: (String) -> Boolean = { java.io.File(it).exists() },
    /** Where the phone's text and action are delivered: the UI thread */
    private val main: (() -> Unit) -> Unit = { r -> java.awt.EventQueue.invokeLater(r) },
    private val log: (String) -> Unit = {},
    private val initialBackoffMs: Long = 250L,
    private val maxBackoffMs: Long = 2_000L,
) : Closeable {
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(daemonFactory("tv-bridge"))
    private val writer: ExecutorService = Executors.newSingleThreadExecutor(daemonFactory("tv-bridge-write"))
    private val readers: ExecutorService = Executors.newCachedThreadPool(daemonFactory("tv-bridge-read"))

    private val _connected = MutableStateFlow(false)

    /** True while the socket to the bridge is open and the field is registered on it (the keyboard can offer the phone hint) */
    val connected: StateFlow<Boolean> = _connected

    // Everything below is touched only on the scheduler thread, except [currentToken] (read on the UI thread to drop stale deliveries)
    private var field: TvBridgeField? = null
    private var channel: TvBridgeTransport? = null
    private var gen = 0
    private var retry: ScheduledFuture<*>? = null
    private var backoff = initialBackoffMs
    private var connectedAt = 0L
    private var closed = false

    @Volatile
    private var currentToken: Any? = null

    private fun post(block: () -> Unit) {
        try {
            scheduler.execute(Runnable { if (!closed) block() })
        } catch (_: RejectedExecutionException) {
        }
    }

    /** A TV keyboard opened (or its field registered): the bridge shows this field's focus to the phone */
    fun focus(field: TvBridgeField) = post {
        if (this.field != null && this.field?.token !== field.token) leave()
        this.field = field
        currentToken = field.token
        retry?.cancel(false)
        retry = null
        val t = channel
        if (t != null) write(t, TvBridgeProtocol.focusLine(field.label, field.value, field.password, field.action))
        else connect()
    }

    /**
     * The text changed with the remote. The same text the bridge last delivered (the phone typed it) is not sent back, so the phone and
     * the app cannot bounce one text between them; anything else goes as {"value":"..."} (or is kept for the focus line of a reconnect).
     */
    fun updateValue(token: Any, value: String) = post {
        val f = field ?: return@post
        if (f.token !== token) return@post
        val text = TvBridgeProtocol.clipText(value)
        if (text == f.value) return@post
        field = f.copy(value = text)
        if (f.password) return@post
        val t = channel ?: return@post
        write(t, TvBridgeProtocol.valueLine(text))
    }

    /** The keyboard closed: {"focus":false}, then the connection is closed. Quiet when nothing was connected */
    fun blur(token: Any) = post {
        val f = field ?: return@post
        if (f.token !== token) return@post
        field = null
        currentToken = null
        leave()
    }

    private fun leave() {
        retry?.cancel(false)
        retry = null
        backoff = initialBackoffMs
        val t = channel
        channel = null
        gen++
        if (t != null) {
            setConnected(false)
            writeAndClose(t, TvBridgeProtocol.BLUR_LINE)
        }
    }

    private fun write(t: TvBridgeTransport, line: String) {
        try {
            writer.execute(Runnable {
                runCatching { t.writeLine(line) }.onFailure { runCatching { t.close() } }
            })
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun writeAndClose(t: TvBridgeTransport, line: String) {
        try {
            writer.execute(Runnable {
                runCatching { t.writeLine(line) }
                runCatching { t.close() }
            })
        } catch (_: RejectedExecutionException) {
            runCatching { t.close() }
        }
    }

    private fun connect() {
        if (closed || field == null || channel != null || retry != null) return
        val f = field ?: return
        val path = socketPath(f)
        // not TV mode on Linux, or no runtime directory: the bridge cannot be there, nothing is attempted at all
        if (path == null) return
        // the bridge is not running (yet): quiet, no log; try again with a growing pause while the keyboard stays open
        if (!exists(path)) {
            scheduleRetry()
            return
        }
        val t = try {
            transport(path)
        } catch (_: Throwable) {
            scheduleRetry()
            return
        }
        gen++
        val g = gen
        channel = t
        connectedAt = System.nanoTime()
        setConnected(true)
        write(t, TvBridgeProtocol.focusLine(f.label, f.value, f.password, f.action))
        try {
            readers.execute(Runnable { readLoop(t, g) })
        } catch (_: RejectedExecutionException) {
            runCatching { t.close() }
        }
    }

    private fun scheduleRetry() {
        if (closed || field == null || channel != null || retry != null) return
        val delay = backoff
        backoff = (backoff * 2).coerceAtMost(maxBackoffMs)
        try {
            retry = scheduler.schedule(Runnable {
                retry = null
                connect()
            }, delay, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun readLoop(t: TvBridgeTransport, g: Int) {
        try {
            while (true) {
                val line = t.readLine() ?: break
                post { onLine(g, line) }
            }
        } catch (_: Throwable) {
            // a broken connection, or a line over the limit: dropped below (reconnecting with back-off while the keyboard is open)
        } finally {
            post { onClosed(g) }
        }
    }

    private fun onLine(g: Int, line: String) {
        if (g != gen) return
        val t = channel ?: return
        // a whole line over 64 KiB is a broken or hostile connection: close it (the reconnect brings the field back)
        if (line.toByteArray(Charsets.UTF_8).size > TvBridgeProtocol.MAX_LINE_BYTES) {
            drop(t)
            return
        }
        val f = field ?: return
        when (val msg = TvBridgeProtocol.parse(line)) {
            is TvBridgeProtocol.Inbound.Text -> {
                // the field's text is now this: a value message with the same text (the keyboard applying it) is not sent back
                field = f.copy(value = msg.text)
                val token = f.token
                val handler = f.onText
                val text = msg.text
                main {
                    if (currentToken === token) handler(text)
                }
            }
            TvBridgeProtocol.Inbound.Action -> {
                val token = f.token
                val handler = f.onAction
                main {
                    if (currentToken === token) handler()
                }
            }
            null -> {
                // invalid JSON, wrong types, unknown fields or an oversized value: ignored, the connection stays
            }
        }
    }

    private fun onClosed(g: Int) {
        if (g != gen) return
        channel?.let(::drop)
    }

    private fun drop(t: TvBridgeTransport) {
        if (channel !== t) return
        channel = null
        gen++
        runCatching { t.close() }
        setConnected(false)
        if (System.nanoTime() - connectedAt >= TimeUnit.SECONDS.toNanos(5)) backoff = initialBackoffMs
        if (field != null) scheduleRetry()
    }

    private fun setConnected(v: Boolean) {
        if (_connected.value == v) return
        _connected.value = v
        log(if (v) "phone typing bridge: connected" else "phone typing bridge: disconnected")
    }

    /** Closes the socket (saying {"focus":false} if a field was open) and stops the background threads; safe to call twice */
    override fun close() {
        val done = CountDownLatch(1)
        val task = Runnable {
            try {
                shutdown()
            } finally {
                done.countDown()
            }
        }
        try {
            scheduler.execute(task)
        } catch (_: RejectedExecutionException) {
            return
        }
        try {
            done.await(500, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun shutdown() {
        if (closed) return
        closed = true
        field = null
        currentToken = null
        retry?.cancel(false)
        retry = null
        val t = channel
        channel = null
        gen++
        setConnected(false)
        if (t != null) {
            runCatching { t.writeLine(TvBridgeProtocol.BLUR_LINE) }
            runCatching { t.close() }
        }
        writer.shutdown()
        readers.shutdownNow()
        scheduler.shutdown()
    }

    companion object {
        private fun daemonFactory(name: String): ThreadFactory {
            val n = AtomicInteger()
            return ThreadFactory { r ->
                Thread(r, if (n.incrementAndGet() == 1) name else "$name-${n.get()}").apply { isDaemon = true }
            }
        }
    }
}

/**
 * The TV keyboard's link to the phone typing bridge. Nothing at all runs unless TV mode is on and the system is Linux, and nothing runs
 * before a keyboard opens: a Windows run, a desktop run and a TV without the bridge pay nothing. Tests install their own [TvBridgeClient]
 * with [installForTest].
 */
object TvPhoneBridge {
    @Volatile
    private var testClient: TvBridgeClient? = null

    @Volatile
    private var production: TvBridgeClient? = null

    private val notConnected = MutableStateFlow(false)

    internal fun installForTest(client: TvBridgeClient?) {
        testClient = client
    }

    private fun active(): TvBridgeClient? {
        testClient?.let { return it }
        if (!TvMode.active || !com.lagradost.desktop.DesktopPlatform.isLinux) return null
        production?.let { return it }
        synchronized(this) {
            production?.let { return it }
            val c = TvBridgeClient(
                socketPath = { TvBridgeProtocol.socketPath(System.getenv("XDG_RUNTIME_DIR")) },
                transport = { path -> UnixTvBridgeTransport.open(path) },
                main = { r -> java.awt.EventQueue.invokeLater(r) },
                log = { message -> android.util.Log.i("TvBridge", message) },
            )
            production = c
            runCatching {
                Runtime.getRuntime().addShutdownHook(Thread({ c.close() }, "tv-bridge-close"))
            }
            return c
        }
    }

    /** True while the bridge is connected with the open keyboard: the keyboard then offers "You can type on your phone" */
    val connected: StateFlow<Boolean> get() = active()?.connected ?: notConnected

    fun focus(token: Any, label: String, value: String, password: Boolean, action: String, onText: (String) -> Unit, onAction: () -> Unit) {
        active()?.focus(TvBridgeField(token, label, value, password, action, onText, onAction))
    }

    fun updateValue(token: Any, value: String) {
        (testClient ?: production)?.updateValue(token, value)
    }

    fun blur(token: Any) {
        (testClient ?: production)?.blur(token)
    }
}
