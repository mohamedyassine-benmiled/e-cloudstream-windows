package com.lagradost.desktop.tv

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The message layout and limits of the phone typing bridge's local socket: the focus, value and blur lines the app writes, the text and
 * action lines it reads, and the limits (64 KiB a line, 4000 characters of text, 120 of label, known actions only). Nothing here ever puts
 * a text or a password into an error.
 */
class TvBridgeProtocolTest {
    private fun obj(line: String): JsonObject = Json.parseToJsonElement(line).jsonObject

    @Test
    fun theSocketLivesUnderTheRuntimeDirectory() {
        assertEquals("/run/user/1000/gtvbridge.sock", TvBridgeProtocol.socketPath("/run/user/1000"))
        assertEquals("/run/user/1000/gtvbridge.sock", TvBridgeProtocol.socketPath("/run/user/1000/"))
        assertNull(TvBridgeProtocol.socketPath(null), "no runtime directory, no socket")
        assertNull(TvBridgeProtocol.socketPath("   "))
    }

    @Test
    fun theFocusLineCarriesLabelTextPasswordFlagAndAction() {
        val line = TvBridgeProtocol.focusLine("Search", "abc", false, "search")
        val o = obj(line)
        assertEquals(true, o["focus"]!!.jsonPrimitive.boolean)
        assertEquals("Search", o["label"]!!.jsonPrimitive.content)
        assertEquals("abc", o["value"]!!.jsonPrimitive.content)
        assertEquals(false, o["password"]!!.jsonPrimitive.boolean)
        assertEquals("search", o["action"]!!.jsonPrimitive.content)

        // a password box: the flag is true, the value goes over the local socket as it is (the bridge keeps it away from the phone)
        val secret = TvBridgeProtocol.focusLine("Password", "s3cret", true, "done")
        val s = obj(secret)
        assertEquals(true, s["password"]!!.jsonPrimitive.boolean)
        assertEquals("s3cret", s["value"]!!.jsonPrimitive.content)
        assertEquals("done", s["action"]!!.jsonPrimitive.content)

        // quotes, newlines and backslashes stay inside the JSON string: one line, the same text back
        val nasty = "a\"b\\c\nd\te"
        val round = obj(TvBridgeProtocol.focusLine("T", nasty, false, "next"))
        assertEquals(nasty, round["value"]!!.jsonPrimitive.content)
        assertTrue(!TvBridgeProtocol.focusLine("T", nasty, false, "next").contains("\n"), "a message is one line")

        // an action that is not one of the bridge's is sent as done
        assertEquals("done", obj(TvBridgeProtocol.focusLine("T", "", false, "explode"))["action"]!!.jsonPrimitive.content)
        assertEquals("next", obj(TvBridgeProtocol.focusLine("T", "", false, "next"))["action"]!!.jsonPrimitive.content)
    }

    @Test
    fun longTextAndLabelsAreClippedToTheLimitsWithoutSplittingACharacter() {
        val long = "a".repeat(5_000)
        val o = obj(TvBridgeProtocol.focusLine("L".repeat(300), long, false, "done"))
        assertEquals(120, o["label"]!!.jsonPrimitive.content.length)
        assertEquals(4000, o["value"]!!.jsonPrimitive.content.length)
        // emoji are two UTF-16 units each: 4000 characters (code points) are kept whole, never half a surrogate pair
        val emoji = "😀".repeat(4_500)
        val clipped = TvBridgeProtocol.clipText(emoji)
        assertEquals(4000, clipped.codePointCount(0, clipped.length))
        assertEquals(8_000, clipped.length)
        val v = obj(TvBridgeProtocol.valueLine(emoji))
        assertEquals(4000, v["value"]!!.jsonPrimitive.content.codePointCount(0, 4000 * 2))
        // shorter text is untouched
        assertEquals("""{"value":"hello"}""", TvBridgeProtocol.valueLine("hello"))
        assertEquals("""{"focus":false}""", TvBridgeProtocol.BLUR_LINE)
    }

    @Test
    fun whatTheBridgeSendsIsReadAndEverythingElseIgnored() {
        assertEquals(TvBridgeProtocol.Inbound.Text("hello"), TvBridgeProtocol.parse("""{"text":"hello"}"""))
        assertEquals(TvBridgeProtocol.Inbound.Text(""), TvBridgeProtocol.parse("""{"text":""}"""))
        assertIs<TvBridgeProtocol.Inbound.Text>(TvBridgeProtocol.parse("""{"text":"a\nb","unknown":123}"""), "unknown fields are ignored")
        assertEquals("a\nb", (TvBridgeProtocol.parse("""{"text":"a\nb","unknown":123}""") as TvBridgeProtocol.Inbound.Text).text)
        assertEquals(TvBridgeProtocol.Inbound.Action, TvBridgeProtocol.parse("""{"action":true}"""))
        assertIs<TvBridgeProtocol.Inbound.Action>(TvBridgeProtocol.parse("""{"action":true,"from":"phone"}"""))

        // invalid JSON, other JSON values, wrong types, unknown fields alone, action false and lines without a field are ignored
        for (bad in listOf(
            "", "   ", "not json at all", "{oops", "[1,2]", "\"hello\"", "42", "null", "{}", """{"unknown":true}""",
            """{"text":5}""", """{"text":null}""", """{"text":["a"]}""", """{"text":{"a":1}}""", """{"action":"true"}""",
            """{"action":false}""", """{"action":0}""", """{"action":null}""", """{"text":"a"} trailing""", "{\"text\":\"a\"",
        )) {
            assertNull(TvBridgeProtocol.parse(bad), "ignored: $bad")
        }
        // an oversized text value (over 4000 characters) is ignored; 4000 characters are fine (counted as characters, not UTF-16 units)
        assertNull(TvBridgeProtocol.parse("""{"text":"""" + "a".repeat(4001) + """"}"""))
        assertEquals(4000, (TvBridgeProtocol.parse("""{"text":"""" + "a".repeat(4000) + """"}""") as TvBridgeProtocol.Inbound.Text).text.length)
        val emoji = "😀".repeat(4000)
        assertEquals(emoji, (TvBridgeProtocol.parse("""{"text":"$emoji"}""") as TvBridgeProtocol.Inbound.Text).text)
        assertNull(TvBridgeProtocol.parse("""{"text":"""" + "😀".repeat(4001) + """"}"""))
    }

    @Test
    fun theLineReaderSplitsLinesAndStopsAnOversizedLineBeforeBufferingIt() {
        val reader = TvBridgeLineReader(maxBytes = 10)
        val lines = ArrayList<String>()
        val two = "ab\r\ncd\n".toByteArray()
        reader.feed(two, 0, two.size) { lines += it }
        assertEquals(listOf("ab", "cd"), lines, "CRLF and LF end a line, the newline is not part of it")
        // a UTF-8 character split over two reads is put back together
        val e = "é\n".toByteArray(Charsets.UTF_8)
        reader.feed(e, 0, 1) { lines += it }
        reader.feed(e, 1, 2) { lines += it }
        assertEquals(listOf("ab", "cd", "é"), lines)
        // an empty line is a line (the parser ignores it)
        reader.feed("\n".toByteArray(), 0, 1) { lines += it }
        assertEquals("", lines.last())
        // a line of exactly the limit is fine
        reader.feed("0123456789\n".toByteArray(), 0, 11) { lines += it }
        assertEquals("0123456789", lines.last())
        // one byte more is refused at once, before the line is kept in memory
        var thrown: Throwable? = null
        try {
            for (b in "0123456789X".toByteArray()) reader.feed(byteArrayOf(b), 0, 1) { lines += it }
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue(thrown is TvBridgeLineTooLongException, "a line over the limit throws: $thrown")
        assertTrue(!thrown!!.message.orEmpty().contains("0123456789"), "the message repeats no text")
    }
}
