package com.haze.mobile.net

import com.haze.mobile.crypto.PasswordHash
import com.haze.mobile.crypto.SessionCrypto
import com.haze.mobile.crypto.WebE2E
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A real host (both doors, on loopback) and the guests that knock on it. */
internal class Room(password: String = "", throttle: PasswordThrottle? = null) : Closeable {
    val events = CopyOnWriteArrayList<JsonObject>()
    val port = freePort()
    val webPort = freePort()
    val chat = if (throttle == null) ChatServer("host", port, password) { events += it }
               else ChatServer("host", port, password, throttle) { events += it }
    val web = WebChatServer({ File("src/main/assets/$it").readBytes() }, "host", webPort, chat,
                            { events += it }, password)
    private val guests = CopyOnWriteArrayList<Closeable>()

    init {
        chat.setOnionAddress(ONION)
        chat.start()
        web.start()
        for (p in listOf(port, webPort)) until("port $p") { runCatching { Socket("127.0.0.1", p).close() }.isSuccess }
    }

    fun native(nick: String, password: String = "") = Native(port, nick, password).also {
        guests += it
        it.welcome()
        until("$nick joined") { it.got.any { e -> e.type == "join" && e.str("nick") == it.nick } }
    }

    fun browser(nick: String, password: String = "") = Browser(webPort).also {
        guests += it
        it.join(nick, password)
        until("$nick joined") { it.got.any { e -> e.type == "userlist" } }
    }

    override fun close() {
        guests.forEach { runCatching { it.close() } }
        web.stop()
        chat.stop()
    }

    companion object {
        val ONION = "a".repeat(56) + ".onion"
        fun freePort(): Int = ServerSocket(0).use { it.localPort }
    }
}

internal val JsonObject.type: String get() = str("type")
internal fun JsonObject.str(key: String): String = this[key]?.jsonPrimitive?.content ?: ""
internal fun JsonObject.users(): List<String> = this["users"]!!.jsonArray.map { it.jsonPrimitive.content }
internal fun parse(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject

internal fun until(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!cond()) {
        if (System.nanoTime() > end) throw AssertionError("timed out waiting: $what")
        Thread.sleep(5)
    }
}

/** A native guest (v1 password digest, which hosts still accept). */
internal class Native(port: Int, wanted: String, password: String = "") : Closeable {
    private val socket = Socket("127.0.0.1", port)
    private val crypto = SessionCrypto()
    val got = CopyOnWriteArrayList<JsonObject>()
    val closed = CountDownLatch(1)
    var nick = ""

    init {
        write(buildJsonObject {
            put("type", "hello")
            put("public_key", crypto.publicKeyB64)
            put("nick", wanted)
            put("password_hash", PasswordHash.hash(password))
        }.toString())
    }

    /** The host's answer to the hello. */
    fun answer(): JsonObject = parse(String(Framing.readMessage(socket.getInputStream())))

    /** Finish the handshake and, unless told not to, keep reading. */
    fun welcome(read: Boolean = true) {
        val w = answer()
        check(w.type == "welcome") { "not welcome: $w" }
        crypto.unwrapSessionKey(w.str("public_key"), w.str("nonce"), w.str("ciphertext"))
        nick = w.str("nick")
        if (read) Thread {
            try {
                while (true) {
                    val f = answer()
                    got += parse(String(crypto.decrypt(f.str("nonce"), f.str("ciphertext"))))
                }
            } catch (_: Exception) {
                closed.countDown()
            }
        }.apply { isDaemon = true }.start()
    }

    fun send(payload: JsonObject) = sendRaw(payload.toString())

    fun sendRaw(json: String) {
        val (n, ct) = crypto.encrypt(json.toByteArray())
        write(Protocol.encrypted(n, ct).toString())
    }

    private fun write(s: String) = Framing.writeMessage(socket.getOutputStream(), s.toByteArray())
    fun isGone() = closed.await(5, TimeUnit.SECONDS)
    override fun close() = socket.close()
}

/** A browser guest: a bare WebSocket client, so a test can forge any header. */
internal class Browser(
    port: Int,
    host: String = Room.ONION,
    origin: String? = "http://${Room.ONION}",
    path: String = "/ws",
) : Closeable {
    private val socket = Socket("127.0.0.1", port).apply { soTimeout = 20_000 }
    private val inp = DataInputStream(socket.getInputStream().buffered())
    private val random = SecureRandom()
    private lateinit var key: ByteArray
    val status: Int
    val got = CopyOnWriteArrayList<JsonObject>()
    val closed = CountDownLatch(1)

    init {
        val wsKey = Base64.getEncoder().encodeToString(ByteArray(16).also { random.nextBytes(it) })
        val head = buildString {
            append("GET $path HTTP/1.1\r\nHost: $host\r\n")
            if (origin != null) append("Origin: $origin\r\n")
            if (path == "/ws") append("Upgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $wsKey\r\nSec-WebSocket-Version: 13\r\n")
            append("\r\n")
        }
        socket.getOutputStream().apply { write(head.toByteArray()); flush() }
        status = line().split(" ")[1].toInt()
        while (line().isNotEmpty()) Unit
    }

    private fun line(): String {
        val sb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c < 0) throw IOException("closed")
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    /** Key exchange, then ask to join; frames from the host go to [got]. */
    fun join(nick: String, password: String = "") {
        check(status == 101) { "no WebSocket: HTTP $status" }
        val priv = X25519PrivateKeyParameters(random)
        frame(1, buildJsonObject {
            put("type", "hello"); put("alg", "X25519")
            put("pubkey", Base64.getEncoder().encodeToString(priv.generatePublicKey().encoded))
        }.toString().toByteArray())
        val w = parse(text() ?: throw IOException("closed"))
        val d = Base64.getDecoder()
        val shared = ByteArray(32)
        X25519Agreement().apply { init(priv) }
            .calculateAgreement(X25519PublicKeyParameters(d.decode(w.str("pubkey")), 0), shared, 0)
        val wrap = ByteArray(32)
        HKDFBytesGenerator(SHA256Digest()).apply {
            init(HKDFParameters(shared, null, "haze-web-handshake-v1".toByteArray()))
        }.generateBytes(wrap, 0, 32)
        key = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(wrap, "AES"), GCMParameterSpec(128, d.decode(w.str("nonce"))))
            doFinal(d.decode(w.str("ciphertext")))
        }
        Thread {
            try {
                while (true) got += parse(WebE2E.decrypt(key, parse(text() ?: break)))
            } catch (_: Exception) {
            }
            closed.countDown()
        }.apply { isDaemon = true }.start()
        send(buildJsonObject {
            put("type", "join"); put("nick", nick); put("password_hash", PasswordHash.hash(password))
        })
    }

    fun send(payload: JsonObject) = frame(1, WebE2E.encrypt(key, payload).toString().toByteArray())

    /** The next text message, or null once the host has closed. */
    private fun text(): String? {
        while (true) {
            val op = inp.read()
            if (op < 0) return null
            var len = (inp.readUnsignedByte() and 0x7f).toLong()
            if (len == 126L) len = inp.readUnsignedShort().toLong()
            else if (len == 127L) len = inp.readLong()
            val body = ByteArray(len.toInt()).also { inp.readFully(it) }
            when (op and 0x0f) {
                1 -> return String(body)
                8 -> { runCatching { frame(8, body) }; return null }
                9 -> frame(10, body)
            }
        }
    }

    @Synchronized
    private fun frame(op: Int, body: ByteArray) {
        val mask = ByteArray(4).also { random.nextBytes(it) }
        val out = java.io.ByteArrayOutputStream()
        out.write(0x80 or op)
        when {
            body.size < 126 -> out.write(0x80 or body.size)
            body.size < 65536 -> { out.write(0x80 or 126); out.write(body.size shr 8); out.write(body.size) }
            else -> { out.write(0x80 or 127); out.write(java.nio.ByteBuffer.allocate(8).putLong(body.size.toLong()).array()) }
        }
        out.write(mask)
        out.write(ByteArray(body.size) { (body[it].toInt() xor mask[it % 4].toInt()).toByte() })
        socket.getOutputStream().apply { write(out.toByteArray()); flush() }
    }

    fun isGone() = closed.await(8, TimeUnit.SECONDS)
    override fun close() = socket.close()
}
