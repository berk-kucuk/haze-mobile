package com.haze.mobile.net

import com.haze.mobile.crypto.PasswordHash
import com.haze.mobile.crypto.SessionAuth
import com.haze.mobile.crypto.SessionCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Host-mode TCP server — the Kotlin twin of `network/server.py`.
 *
 * Listens on a local port that the embedded Tor daemon publishes as a v3 onion
 * hidden service. Performs the X25519 handshake with each connecting client,
 * shares one group session key, and relays/broadcasts encrypted frames.
 *
 * Synthetic events emitted via [onEvent] mirror the client's:
 *   chat · join · leave · typing (plus the host's own echoed chat).
 */
class ChatServer(
    private val hostNick: String,
    private val localPort: Int,
    private val sessionPassword: String,
    /** Shared with [WebChatServer]: one brake for both join paths. */
    val passwordThrottle: PasswordThrottle = PasswordThrottle(),
    private val onEvent: (JsonObject) -> Unit,
) {
    // v2 key (crypto/SessionAuth.kt), bound to this host's onion address —
    // set by setOnionAddress() once Tor has published the service.
    @Volatile private var authKey: ByteArray? = null

    /** This host's "<56 chars>.onion", or "" until it is known. */
    @Volatile var onionId = ""
        private set

    /** The address clients reach this host at. Until it is set a v2 join
     *  cannot be verified and is refused, and so is every browser. */
    fun setOnionAddress(onion: String) {
        onionId = SessionAuth.onionId(onion)
        if (sessionPassword.isNotEmpty() && SessionAuth.onionId(onion).isNotEmpty()) {
            authKey = SessionAuth.authKey(sessionPassword, onion)
        }
    }

    private val passwordHash = PasswordHash.hash(sessionPassword)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(
        // Every native guest takes a thread to read from and, while its socket
        // is full, one to write to: more than Dispatchers.IO's 64 shared ones.
        SupervisorJob() + Dispatchers.IO.limitedParallelism(256))

    private val clients = ConcurrentHashMap<String, ClientConn>()
    @Volatile private var serverSocket: ServerSocket? = null

    /** Every open connection, joined or still in the handshake. */
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    /** The browser gateway ([WebChatServer] sets it): gets every broadcast. */
    @Volatile internal var web: WebChatServer? = null
    @Volatile private var stopped = false

    /**
     * Held while someone is added to or taken off the roster and the others
     * are told, so that no newcomer gets a list without them, or with someone
     * whose leave it will never hear of. Nothing done under it waits.
     */
    internal val membership = Any()

    /** Longest a file is held back for one slow recipient (see [pace]). */
    internal var fileStallMs = 20_000L

    // Every nick handed out in this session, native and web alike, kept after
    // its owner leaves (mirrors server.py's _used_nicks). A nick is the only
    // identity the protocol has — clients accept delete/edit/file chunks only
    // from the nick that wrote the message or started the transfer — so a
    // newcomer who could take a departed user's nick could edit and delete
    // everything they wrote.
    private val usedNicks = mutableSetOf(hostNick)

    /**
     * Reserve a nick nobody has had in this session, based on [wanted].
     * Check and reserve happen under one lock: two handshakes running at the
     * same time must never both get "bob" (the second would then replace the
     * first's connection in [clients]).
     */
    @Synchronized
    fun claimNick(wanted: String): String {
        var nick = wanted
        var i = 2
        while (nick in usedNicks || clients.containsKey(nick)) {
            nick = "${wanted}_$i"
            i++
        }
        usedNicks += nick
        return nick
    }

    /**
     * One native client. [crypto] is this connection's own key (audit H14):
     * with one group key for all, a user who left or was kicked kept a key
     * that decrypted everyone else's traffic. The host decrypts each frame and
     * re-encrypts it per recipient anyway, so clients notice nothing.
     */
    private inner class ClientConn(val nick: String, val socket: Socket, val crypto: SessionCrypto) {
        val outbox = newOutbox({ disconnect(nick) }) { payload ->
            val (nonce, ct) = crypto.encrypt(encode(payload))
            Framing.writeMessage(socket.getOutputStream(), encode(Protocol.encrypted(nonce, ct)))
        }

        fun close() {
            outbox.close()
            runCatching { socket.close() }       // before the key: nothing goes out under a wiped one
            crypto.wipe()
        }
    }

    internal fun newOutbox(onDead: suspend () -> Unit, send: suspend (JsonObject) -> Unit) =
        Outbox(scope, onDead = onDead, send = send)

    fun start() {
        scope.launch {
            try {
                val ss = ServerSocket()
                ss.bind(InetSocketAddress("127.0.0.1", localPort))
                serverSocket = ss
                while (true) {
                    val socket = ss.accept()
                    sockets += socket
                    if (stopped) socket.close()
                    scope.launch { handleClient(socket) }
                }
            } catch (_: Exception) {
                // server closed
            }
        }
    }

    // ── Host-originated sends ────────────────────────────────────────────

    fun sendChat(content: String, replyToNick: String? = null, replyToContent: String? = null,
                 disappearSecs: Int = 0): String {
        val msgId = UUID.randomUUID().toString()
        val payload = Protocol.chat(hostNick, content, msgId, replyToNick, replyToContent, disappearSecs)
        onEvent(payload)                 // local echo for the host UI
        broadcast(payload)
        return msgId
    }

    fun sendTyping(isTyping: Boolean) {
        broadcast(Protocol.typing(hostNick, isTyping))
    }

    fun sendDelete(msgId: String) {
        val payload = Protocol.delete(hostNick, msgId)
        onEvent(payload)
        broadcast(payload)
    }

    fun sendEdit(msgId: String, content: String) {
        val payload = Protocol.edit(hostNick, msgId, content)
        onEvent(payload)
        broadcast(payload)
    }

    fun sendPanic() {
        broadcast(Protocol.panic(hostNick))
    }

    /** Host kicks a participant: tell them they're removed, then drop the connection. */
    fun kickClient(nick: String) {
        scope.launch {
            val conn = clients[nick]
            if (conn == null) {
                web?.kick(nick)
                return@launch
            }
            conn.outbox.put(Protocol.kicked())
            conn.outbox.finish(KICK_TIMEOUT_MS)   // one that reads nothing goes all the same
            disconnect(nick)   // closes socket + broadcasts leave to everyone
        }
    }

    /** Stream a file to every client (and echo to the host UI via onEvent). */
    fun sendFile(fileId: String, filename: String, mime: String, data: ByteArray) {
        scope.launch {
            val totalChunks = (data.size + Protocol.CHUNK_SIZE - 1) / Protocol.CHUNK_SIZE
            val start = Protocol.fileStart(hostNick, fileId, filename, mime, data.size, totalChunks)
            onEvent(start); broadcast(start)
            var i = 0
            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + Protocol.CHUNK_SIZE, data.size)
                val b64 = java.util.Base64.getEncoder().encodeToString(data.copyOfRange(offset, end))
                val chunk = Protocol.fileChunk(hostNick, fileId, i, b64)
                onEvent(chunk); broadcast(chunk)
                pace(null)
                offset = end; i++
            }
            val fin = Protocol.fileEnd(hostNick, fileId)
            onEvent(fin); broadcast(fin)
        }
    }

    fun stop() {
        stopped = true
        runCatching { serverSocket?.close() }
        val conns = clients.values.toList()
        clients.clear()
        conns.forEach { it.close() }
        // Those still in the handshake, which are in no other list.
        sockets.forEach { runCatching { it.close() } }
        scope.cancel()
    }

    // ── Web (Tor Browser) bridge ─────────────────────────────────────────
    //
    // Browser clients don't run the X25519 handshake — WebChatServer terminates
    // their WebSocket locally and feeds checked events in through here, so to
    // native TCP clients and the host UI they look like any other peer.

    /** Everyone in the session. The host is first: clients rely on it. */
    fun roster(): List<String> = listOf(hostNick) + clients.keys + (web?.nicks() ?: emptyList())

    /** A fresh AES-GCM key for one browser connection (audit H14): no longer
     *  one key shared by every browser guest. Same as desktop. */
    fun webTrafficKey(): ByteArray = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }

    /**
     * A guest's event, already checked and stamped with that guest's nick:
     * show it to the host, pass it to everyone else. Its author already has it.
     */
    internal suspend fun relay(payload: JsonObject) {
        val author = payload.text("nick")
        onEvent(payload)
        broadcast(payload, exclude = author)
        if (payload.text("type") == "file_chunk") pace(author)
    }

    /**
     * Hold the next file chunk back until everyone has nearly caught up, but
     * not for longer than [fileStallMs]: whoever is still behind then is not
     * waited for again until it has caught up.
     */
    private suspend fun pace(exclude: String?) {
        val end = System.nanoTime() + fileStallMs * 1_000_000
        while (true) {
            var behind = false
            for ((nick, box) in outboxes()) {
                if (box.fileBacklog <= FILE_WINDOW) { box.stalled = false; continue }
                if (nick == exclude || box.stalled) continue
                if (System.nanoTime() > end) box.stalled = true else behind = true
            }
            if (!behind) return
            delay(50)
        }
    }

    private fun outboxes(): List<Pair<String, Outbox>> =
        clients.map { (nick, conn) -> nick to conn.outbox } + (web?.outboxes() ?: emptyList())

    // ── Client handling ──────────────────────────────────────────────────

    private suspend fun handleClient(socket: Socket) {
        var nick: String? = null
        val connCrypto = SessionCrypto()
        try {
            val inp = socket.getInputStream()
            val out = socket.getOutputStream()

            // Step 1: hello — bounded the same way desktop's server.py bounds
            // its initial recv_msg (asyncio.wait_for(..., timeout=30)): a
            // connecting peer that never sends hello would otherwise tie up
            // this accept loop's thread indefinitely. Only the handshake read
            // gets this timeout; the main read loop below reverts to blocking
            // (a live session has no such deadline).
            socket.soTimeout = HELLO_TIMEOUT_MS
            val hello = decode(Framing.readMessage(inp))
            socket.soTimeout = 0
            if (hello["type"]?.jsonPrimitive?.content != "hello") return
            val clientPub = hello.str("public_key")
            var n = sanitizeNick(hello["nick"]?.jsonPrimitive?.content ?: "anon")

            // Step 1b: password check — throttled and constant-time, like
            // desktop: it used to accept unlimited guesses, compared with !=.
            if (passwordHash.isNotEmpty()) {
                val ok = if (hello["auth"]?.jsonPrimitive?.content == SessionAuth.VERSION.toString()) {
                    // v2: a one-time challenge, answered with a proof bound to
                    // this onion and to the client's own key.
                    val challenge = SessionAuth.newChallenge()
                    Framing.writeMessage(out, encode(Protocol.challenge(challenge)))
                    socket.soTimeout = AUTH_TIMEOUT_MS
                    val answer = decode(Framing.readMessage(inp))
                    socket.soTimeout = 0
                    val given = if (answer["type"]?.jsonPrimitive?.content == "auth")
                        answer["proof"]?.jsonPrimitive?.content ?: "" else ""
                    val expected = authKey?.let { SessionAuth.proof(it, challenge, clientPub) }
                    passwordThrottle.check {
                        expected != null && MessageDigest.isEqual(
                            given.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
                    }
                } else {
                    // v1 digest: older clients (and the browser page, which
                    // comes from this host anyway). Accepted for compatibility.
                    val given = hello["password_hash"]?.jsonPrimitive?.content ?: ""
                    passwordThrottle.check {
                        MessageDigest.isEqual(given.toByteArray(Charsets.UTF_8),
                                              passwordHash.toByteArray(Charsets.UTF_8))
                    }
                }
                if (!ok) {
                    Framing.writeMessage(out, encode(Protocol.authFailed()))
                    return
                }
            }

            // A nick of its own for the whole session. The suffix used to be
            // clients.size+1, taken once and never re-checked: after someone
            // left it could name a user still present ("bob", "carol", "bob_3";
            // carol leaves; the next "bob" became "bob_3" too) and overwrite
            // that user's connection.
            if (stopped) return              // while the password check waited
            n = claimNick(n)

            // Step 2: this connection's own key, wrapped for it
            connCrypto.generateSessionKey()
            val (nonce, ct) = connCrypto.wrapSessionKey(clientPub)
            Framing.writeMessage(out, encode(Protocol.welcome(connCrypto.publicKeyB64, nonce, ct, n)))

            // Steps 3 and 4: register, with the current userlist as the first
            // frame, and tell everyone (including the new client). From here on
            // every send goes through the outbox, never straight to the socket.
            // The host hears of it first, so that no leave can overtake it.
            val joinP = Protocol.join(n)
            onEvent(joinP)
            val conn = ClientConn(n, socket, connCrypto)
            nick = n
            synchronized(membership) {
                conn.outbox.put(Protocol.userlist(roster()))
                clients[n] = conn
                broadcast(joinP)
            }

            // Step 5: read loop
            val uploads = UploadGate(n)
            while (true) {
                val frame = decode(Framing.readMessage(inp))
                if (frame["type"]?.jsonPrimitive?.content != "encrypted") continue
                val inner = decode(conn.crypto.decrypt(frame.str("nonce"), frame.str("ciphertext")))
                when (inner.text("type")) {
                    "chat", "typing", "delete", "edit" -> cleanGuestEvent(n, inner)?.let { relay(it) }
                    "file_start", "file_chunk", "file_end" -> uploads.accept(inner)?.let { relay(it) }
                    "ping" -> {
                        val ts = (inner["ts"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0
                        conn.outbox.put(Protocol.pong(ts))
                    }
                    "leave" -> return
                    "panic" -> {
                        // A guest's panic takes that guest out, not the room:
                        // only the host is told; the others see them leave.
                        // Relaying it made every other client wipe and leave.
                        onEvent(Protocol.panic(n))
                        return
                    }
                }
            }
        } catch (_: Exception) {
            // client dropped
        } finally {
            nick?.let { disconnect(it) }
            sockets -= socket
            runCatching { socket.close() }
            connCrypto.wipe()
        }
    }

    /** Queue [payload] for every participant, native and browser alike. */
    internal fun broadcast(payload: JsonObject, exclude: String? = null) {
        for ((nick, box) in outboxes()) if (nick != exclude) box.put(payload)
    }

    private fun disconnect(nick: String) {
        val leaveP = Protocol.leave(nick)
        synchronized(membership) {
            val conn = clients.remove(nick) ?: return
            conn.close()
            broadcast(leaveP)
        }
        onEvent(leaveP)
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private fun encode(obj: JsonObject): ByteArray =
        json.encodeToString(JsonObject.serializer(), obj).toByteArray(Charsets.UTF_8)

    private fun decode(bytes: ByteArray): JsonObject =
        json.parseToJsonElement(String(bytes, Charsets.UTF_8)) as JsonObject

    private fun JsonObject.str(key: String): String =
        this[key]?.jsonPrimitive?.content ?: throw IOException("missing field: $key")

    private fun sanitizeNick(nick: String): String {
        // ASCII only, the same set as desktop's _sanitize_nick. isLetterOrDigit()
        // let in every Unicode letter, so "alice" spelled with a Cyrillic "а"
        // passed for the real alice on every screen.
        val cleaned = nick.filter { it in NICK_CHARS }.take(20)
        return cleaned.ifEmpty { "anon" }
    }

    companion object {
        /** desktop server.py's _sanitize_nick `allowed` set. */
        const val NICK_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-"

        /** Matches desktop server.py's asyncio.wait_for(recv_msg(reader), timeout=30) on the initial hello. */
        private const val HELLO_TIMEOUT_MS = 30_000
        private const val AUTH_TIMEOUT_MS = 60_000
        internal const val KICK_TIMEOUT_MS = 2_000L
        /** While a file is relayed, it is read ahead of each recipient by about this much. */
        private const val FILE_WINDOW = 8 * 1024 * 1024
    }
}
