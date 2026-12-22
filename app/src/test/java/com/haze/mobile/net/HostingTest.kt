package com.haze.mobile.net

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket

/**
 * The host's two servers under guests who do not play along — the Kotlin side
 * of desktop's tests/test_session_network.py. Real sockets, no Tor, no device.
 */
class HostingTest {

    private fun chat(content: String, id: String) = buildJsonObject {
        put("type", "chat"); put("content", content); put("msg_id", id)
    }

    // ── kicking ──────────────────────────────────────────────────────────────

    @Test
    fun aNativeGuestCanBeKicked() = Room().use { room ->
        val a = room.native("alice")
        room.chat.kickClient("alice")
        assertTrue("still connected", a.isGone())
        assertTrue(a.got.any { it.type == "kicked" })
        until("leave") { room.events.any { it.type == "leave" && it.str("nick") == "alice" } }
    }

    @Test
    fun aBrowserGuestCanBeKicked() = Room().use { room ->
        val a = room.native("alice")
        val w = room.browser("wendy")
        room.chat.kickClient("[web]wendy")
        assertTrue("still connected", w.isGone())
        assertTrue("was not told why", w.got.any { it.type == "kicked" })
        until("the others see it leave") { a.got.any { it.type == "leave" && it.str("nick") == "[web]wendy" } }
        assertEquals(1, room.events.count { it.type == "leave" })
    }

    // ── who may use the browser door ─────────────────────────────────────────

    @Test
    fun onlyTheOnionPageMayUseTheBrowserDoor() = Room().use { room ->
        val onion = Room.ONION
        val local = "localhost:${room.webPort}"
        for ((host, origin) in listOf(
            "127.0.0.1:${room.webPort}" to "http://evil.example",
            local to "http://$local",
            onion to "http://evil.example",
            onion to "null",
            "evil$onion" to "http://evil$onion",
        )) {
            Browser(room.webPort, host, origin).use { assertEquals("Host $host, Origin $origin", 403, it.status) }
        }
        Browser(room.webPort, local, null, "/").use { assertEquals(403, it.status) }
        Browser(room.webPort, onion, null, "/").use { assertEquals(200, it.status) }
        for (host in listOf(onion, "$onion:80", "www.$onion", onion.uppercase())) {
            Browser(room.webPort, host, "http://$host").use { assertEquals(host, 101, it.status) }
        }
    }

    // ── who is here ──────────────────────────────────────────────────────────

    @Test
    fun rostersNameEveryoneWhicheverWayTheyJoined() = Room().use { room ->
        val a = room.native("alice")
        val w = room.browser("wendy")
        val b = room.native("bob")
        val lists = listOf(a.got, w.got, b.got).map { g -> g.first { it.type == "userlist" }.users() }
        assertEquals(listOf("host"), lists[0])
        assertEquals(listOf("host", "alice", "[web]wendy"), lists[1])
        assertEquals(listOf("host", "alice", "[web]wendy"), lists[2])
    }

    // ── what a native guest may send ─────────────────────────────────────────

    @Test
    fun anOverlongMessageIsCutAndUnknownFieldsDropped() = Room().use { room ->
        val a = room.native("alice")
        val b = room.native("bob")
        a.send(JsonObject(chat("x".repeat(200_000), "m") + mapOf(
            "reply_to_nick" to JsonPrimitive("n".repeat(500)),
            "reply_to_content" to JsonPrimitive("r".repeat(5_000)),
            "junk" to JsonPrimitive("y"))))
        until("the message") { b.got.any { it.type == "chat" } }
        val m = b.got.first { it.type == "chat" }
        assertEquals(32_767, m.str("content").length)
        assertEquals(40, m.str("reply_to_nick").length)
        assertEquals(500, m.str("reply_to_content").length)
        assertFalse("junk" in m)
        assertEquals("alice", m.str("nick"))
    }

    @Test
    fun anExplodingMessageCostsNobodyTheirConnection() = Room().use { room ->
        val a = room.native("alice")
        val b = room.native("bob")
        // Raw control characters: one byte here, six ("\u0001") once re-encoded.
        a.sendRaw("""{"type":"chat","msg_id":"m","content":"${"\u0001".repeat(400_000)}"}""")
        a.send(chat("still here", "m2"))
        until("bob is still connected") { b.got.any { it.str("msg_id") == "m2" } }
        assertEquals(1L, b.closed.count)
    }

    @Test
    fun nativeFileFramesAreChecked() = Room().use { room ->
        val a = room.native("alice")
        val b = room.native("bob")
        fun start(id: String, size: Int = 5, chunks: Int = 1) =
            a.send(Protocol.fileStart("", id, "../../x", "a/b", size, chunks))
        fun chunk(id: String, i: Int, data: String) = a.send(Protocol.fileChunk("", id, i, data))
        chunk("none", 0, "AA==")
        start("huge", chunks = 1_000_000_000)
        start("big", size = Protocol.MAX_FILE_BYTES + 1)
        repeat(13) { start("f$it") }
        chunk("f0", 7, "AA==")
        chunk("f0", 0, "AA==")
        chunk("f0", 0, "BB==")
        chunk("f1", 0, "A".repeat(400_000))
        a.send(Protocol.fileEnd("", "f0"))
        until("the end") { b.got.any { it.type == "file_end" } }
        val starts = b.got.filter { it.type == "file_start" }
        assertEquals((0..7).map { "f$it" }, starts.map { it.str("file_id") })
        assertEquals("x", starts[0].str("filename"))
        assertEquals("alice", starts[0].str("nick"))
        assertEquals(listOf("AA=="), b.got.filter { it.type == "file_chunk" }.map { it.str("data") })
    }

    @Test
    fun aGuestWhoStopsReadingHoldsNobodyUpAndCanBeKicked() = Room().use { room ->
        room.chat.fileStallMs = 300
        val a = room.native("alice")
        val b = room.native("bob")
        Native(room.port, "stuck").use { stuck ->
            stuck.welcome(read = false)
            until("stuck joined") { "stuck" in room.chat.roster() }
            val chunks = 100                     // 34 MB as base64: past every buffer
            a.send(Protocol.fileStart("", "f", "x", "a/b", chunks * Protocol.CHUNK_SIZE, chunks))
            val data = "A".repeat(Protocol.CHUNK_SIZE * 4 / 3)
            repeat(chunks) { a.send(Protocol.fileChunk("", "f", it, data)) }
            a.send(Protocol.fileEnd("", "f"))
            until("bob has the whole file", 30_000) { b.got.any { it.type == "file_end" } }
            assertEquals(chunks, b.got.count { it.type == "file_chunk" })
            room.chat.kickClient("stuck")
            until("stuck is out", 10_000) { room.chat.roster().toSet() == setOf("host", "alice", "bob") }
        }
    }

    // ── one stream for everybody ─────────────────────────────────────────────

    @Test
    fun aMessageReachesAllButItsAuthorOnce() = Room().use { room ->
        val a = room.native("alice")
        val w = room.browser("wendy")
        val v = room.browser("vic")
        w.send(chat("hi", "m1"))
        a.send(chat("yo", "m2"))
        room.chat.sendTyping(true)
        for (g in listOf(a.got, w.got, v.got)) until("typing") { g.any { it.type == "typing" } }
        until("vic has both") { v.got.count { it.type == "chat" } == 2 }
        Thread.sleep(100)
        fun ids(g: List<JsonObject>) = g.filter { it.type == "chat" }.map { it.str("msg_id") }.sorted()
        assertEquals(listOf("m1"), ids(a.got))
        assertEquals(listOf("m2"), ids(w.got))
        assertEquals(listOf("m1", "m2"), ids(v.got))
        assertEquals(listOf("m1", "m2"), ids(room.events))
    }

    @Test
    fun hostFilesArriveInOrderEverywhere() = Room().use { room ->
        val guests = listOf(room.native("alice").got, room.browser("wendy").got)
        val data = ByteArray(Protocol.CHUNK_SIZE * 3 + 5) { it.toByte() }
        room.chat.sendFile("f", "x.bin", "a/b", data)
        for (g in guests) {
            until("the file") { g.any { it.type == "file_end" } }
            val got = g.filter { it.type == "file_chunk" }
                .fold(ByteArray(0)) { acc, e -> acc + java.util.Base64.getDecoder().decode(e.str("data")) }
            assertTrue(data.contentEquals(got))
        }
    }

    @Test
    fun onlyTheHostsPanicReachesTheOthers() = Room().use { room ->
        val a = room.native("alice")
        val b = room.native("bob")
        val w = room.browser("wendy")
        a.send(Protocol.panic("alice"))
        for (g in listOf(b.got, w.got)) {
            until("alice left") { g.any { it.type == "leave" } }
            assertFalse("a guest's panic wiped the others", g.any { it.type == "panic" })
        }
        assertTrue(room.events.any { it.type == "panic" && it.str("nick") == "alice" })
        room.chat.sendPanic()
        for (g in listOf(b.got, w.got)) until("the host's panic") { g.any { it.type == "panic" } }
    }

    // ── passwords ────────────────────────────────────────────────────────────

    @Test
    fun wrongPasswordsAreRefusedAndTheRightOneStillGetsIn() =
        Room("s3cret", PasswordThrottle(sleep = {})).use { room ->
            val a = room.native("alice", "s3cret")
            repeat(3) { Native(room.port, "alice", "wrong").use { assertEquals("auth_failed", it.answer().type) } }
            Browser(room.webPort).use { w ->
                w.join("eve", "wrong")
                assertTrue(w.isGone())
                assertEquals(listOf("auth_failed"), w.got.map { it.type })
            }
            room.browser("wendy", "s3cret")
            assertEquals("a stranger threw alice out", 1L, a.closed.count)
            assertEquals(listOf("host", "alice", "[web]wendy"), room.chat.roster())
        }

    @Test
    fun stoppingClosesEveryConnection() {
        val room = Room()
        val a = room.native("alice")
        val w = room.browser("wendy")
        Socket("127.0.0.1", room.port).use { silent ->       // never says hello
            silent.soTimeout = 5_000
            Thread.sleep(100)
            room.close()
            assertTrue(a.isGone())
            assertTrue(w.isGone())
            assertEquals(-1, silent.getInputStream().read())
        }
    }
}
