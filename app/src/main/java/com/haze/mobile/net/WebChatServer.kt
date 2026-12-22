package com.haze.mobile.net

import android.content.Context
import com.haze.mobile.crypto.PasswordHash
import com.haze.mobile.crypto.WebE2E
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional HTTP + WebSocket bridge that lets Tor Browser users join a
 * mobile-hosted Haze session — the Kotlin twin of `network/web_server.py`.
 *
 * Onion virtual port mapping (see [TorManager.startHiddenService]):
 *   .onion:80   → this server        (web browsers)
 *   .onion:5222 → [ChatServer] TCP   (native Haze clients)
 *
 * SECURITY: browser clients now run their own key exchange — X25519 (or ECDH
 * P-256 on browsers without it), HKDF-SHA256, AES-256-GCM — see [WebE2E]. They
 * cannot join the native ChaCha20-Poly1305 stream because WebCrypto has no such
 * cipher, so this host converts between the two. Only the browser's public key
 * crosses the socket in the clear; the nickname and session password travel
 * inside the encrypted channel.
 *
 * That keeps browser plaintext out of this server's HTTP layer, but it does NOT
 * make a browser guest as safe as the app: the page performing the encryption is
 * served by this host, so a compromised host could serve one that leaks the key.
 * An installed client runs code the host cannot change. Hence the feature stays
 * opt-in per `SettingsStore.allowWebAccess`.
 *
 * @param readAsset reads a file of the app's assets/ directory.
 * @param onRenewCircuit rotate Tor circuits (NEWNYM) for a joined guest who
 *   asks over the socket; null disables it.
 */
class WebChatServer(
    private val readAsset: (String) -> ByteArray,
    private val hostNick: String,
    private val httpPort: Int,
    private val chatServer: ChatServer,
    private val onEvent: (JsonObject) -> Unit,
    sessionPassword: String = "",
    private val onRenewCircuit: (suspend () -> Unit)? = null,
) {
    constructor(
        context: Context,
        hostNick: String,
        httpPort: Int,
        chatServer: ChatServer,
        onEvent: (JsonObject) -> Unit,
        sessionPassword: String = "",
        onRenewCircuit: (suspend () -> Unit)? = null,
    ) : this(
        { name -> context.assets.open(name).use { it.readBytes() } },
        hostNick, httpPort, chatServer, onEvent, sessionPassword, onRenewCircuit,
    )

    private val passwordHash = PasswordHash.hash(sessionPassword)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private class Guest(val session: WebSocketSession, val outbox: Outbox)

    /** Joined browser clients, keyed by their assigned "[web]…" nick. */
    private val wsClients = ConcurrentHashMap<String, Guest>()

    init {
        chatServer.web = this
    }

    @Volatile private var engine: io.ktor.server.engine.EmbeddedServer<*, *>? = null

    /**
     * The chat UI page, read once from assets/web/index.html.
     *
     * Byte-identical to the desktop client's src/haze/assets/web/index.html —
     * one canonical page, so a guest gets the same product whichever platform
     * happens to be hosting.
     */
    private val indexHtml: String by lazy {
        readAsset("web/index.html").toString(Charsets.UTF_8)
    }

    /**
     * Sent with the page (audit H10). The page's own <meta> policy has to allow
     * 'unsafe-inline' and cannot forbid framing; this names the exact inline
     * script and style by hash and adds what a meta tag cannot. The browser
     * applies both policies, so the stricter one wins. Same as desktop.
     */
    private val pageHeaders: Map<String, String> by lazy {
        fun hashes(tag: String): String =
            Regex("<$tag>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL).findAll(indexHtml)
                .joinToString(" ") { m ->
                    val d = MessageDigest.getInstance("SHA-256")
                        .digest(m.groupValues[1].toByteArray(Charsets.UTF_8))
                    "'sha256-" + java.util.Base64.getEncoder().encodeToString(d) + "'"
                }
        mapOf(
            "Content-Security-Policy" to
                "default-src 'none'; img-src 'self' blob:; media-src blob:; " +
                "script-src ${hashes("script")}; style-src ${hashes("style")}; " +
                "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
            "X-Frame-Options" to "DENY",
            "X-Content-Type-Options" to "nosniff",
            "Referrer-Policy" to "no-referrer",
            "Cache-Control" to "no-store",
        )
    }

    @Volatile private var lastRenew = 0L

    /**
     * Rotate the host's circuits for a joined guest (audit H9). This used to be
     * POST /api/renew, open to anyone with the onion address and answering with
     * the exception text; now it is a message on a guest's encrypted socket,
     * rate-limited for everyone together, and a failure is only "no".
     */
    private suspend fun renew(): Boolean {
        val cb = onRenewCircuit ?: return false
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(this) {
            if (lastRenew != 0L && now - lastRenew < RENEW_INTERVAL_MS) return false
            lastRenew = now
        }
        return runCatching { cb() }.isSuccess
    }

    /** Wordmark the page shows on the join card and in the top bar. */
    private val logoBytes: ByteArray by lazy {
        readAsset("web/logo.png")
    }

    // ── Lifecycle ────────────────────────────────────────────────────────

    fun start() {
        // Bind to loopback only — Tor is the sole path in, so the server must
        // never be reachable over the phone's Wi-Fi/mobile interfaces.
        val server = embeddedServer(CIO, port = httpPort, host = "127.0.0.1") {
            install(WebSockets) {
                // Keeps idle browser sockets (and their Tor circuit) alive.
                pingPeriodMillis = 30_000
                timeoutMillis = 60_000
                // As for a native frame; the page's largest is a file chunk.
                maxFrameSize = Framing.MAX_SIZE.toLong()
            }
            // Refuse requests that were not made for this onion address. The
            // server also listens on localhost, where any page open on the same
            // phone can reach it: without this check such a page could join.
            intercept(ApplicationCallPipeline.Plugins) {
                val headers = call.request.headers
                if (!isOurs(headers["Host"], headers["Origin"])) {
                    call.respond(HttpStatusCode.Forbidden)
                    finish()
                }
            }
            routing {
                get("/") {
                    // See pageHeaders (audit H10).
                    pageHeaders.forEach { (k, v) -> call.response.headers.append(k, v) }
                    call.respondText(indexHtml, ContentType.Text.Html)
                }
                get("/logo.png") {
                    // Its own route rather than a data: URI, so it is fetched
                    // once and cached instead of inflating every page load over
                    // a Tor circuit.
                    call.response.headers.append("Cache-Control", "public, max-age=86400")
                    call.respondBytes(logoBytes, ContentType.Image.PNG)
                }
                webSocket("/ws") { handleWs() }
            }
        }
        engine = server
        server.start(wait = false)
    }

    fun stop() {
        val guests = wsClients.values.toList()
        wsClients.clear()
        guests.forEach { it.outbox.close(); runCatching { it.session.cancel() } }
        runCatching { engine?.stop(0, 0) }
        engine = null
    }

    // ── WebSocket session ────────────────────────────────────────────────

    private suspend fun io.ktor.server.websocket.DefaultWebSocketServerSession.handleWs() {
        var nick: String? = null
        // Set once the browser has completed the key exchange. Until then the
        // only frame accepted is "hello"; afterwards every frame in both
        // directions is an "encrypted" envelope.
        var trafficKey: ByteArray? = null
        var uploads: UploadGate? = null
        var outbox: Outbox? = null

        suspend fun sendSecure(payload: JsonObject) {
            val key = trafficKey ?: return
            sendJson(WebE2E.encrypt(key, payload))
        }

        try {
            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                var data = runCatching { json.parseToJsonElement(frame.readText()) as JsonObject }
                    .getOrNull() ?: continue

                if (data["type"]?.jsonPrimitive?.content == "hello" && trafficKey == null) {
                    // Key exchange first, so the nickname and session password
                    // below never cross the socket in the clear.
                    val welcome = try {
                        val key = chatServer.webTrafficKey()
                        val w = WebE2E.wrapTrafficKey(
                            data["pubkey"]?.jsonPrimitive?.content ?: "",
                            data["alg"]?.jsonPrimitive?.content ?: "",
                            key,
                        )
                        trafficKey = key
                        w
                    } catch (e: Exception) {
                        close(CloseReason(CloseReason.Codes.NORMAL, "handshake_failed"))
                        return
                    }
                    sendJson(buildJsonObject {
                        put("type", "welcome")
                        welcome.forEach { (k, v) -> put(k, v) }
                    })
                    continue
                }

                val key = trafficKey ?: run {
                    // Anything before the handshake is not part of the protocol.
                    close(CloseReason(CloseReason.Codes.NORMAL, "handshake_required"))
                    return
                }
                if (data["type"]?.jsonPrimitive?.content != "encrypted") continue
                data = try {
                    json.parseToJsonElement(WebE2E.decrypt(key, data)) as JsonObject
                } catch (e: Exception) {
                    close(CloseReason(CloseReason.Codes.NORMAL, "bad_frame"))
                    return
                }

                when (data["type"]?.jsonPrimitive?.content) {
                    "join" -> {
                        if (nick != null) continue
                        // Session-password gate before admitting the client,
                        // through the brake the native path uses too.
                        val given = data["password_hash"]?.jsonPrimitive?.content ?: ""
                        val ok = try {
                            passwordHash.isEmpty() ||
                                chatServer.passwordThrottle.check { constantTimeEquals(given, passwordHash) }
                        } catch (_: ThrottleBusy) {
                            close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "busy"))
                            return
                        }
                        if (!ok) {
                            sendSecure(Protocol.authFailed())
                            close(CloseReason(CloseReason.Codes.NORMAL, "auth_failed"))
                            return
                        }
                        val assigned = makeNick(data["nick"]?.jsonPrimitive?.content ?: "")
                        val box = chatServer.newOutbox({ hangUp() }) { sendSecure(it) }
                        // The host hears of it first, so that no leave can overtake it.
                        val joinEv = Protocol.join(assigned)
                        onEvent(joinEv)
                        nick = assigned
                        outbox = box
                        uploads = UploadGate(assigned)
                        synchronized(chatServer.membership) {
                            // Tell the page which nick it actually got ("[web]…",
                            // with a suffix if taken), so it can tell itself apart
                            // from a native user of the same name.
                            box.put(Protocol.joined(assigned))
                            // Current participants, for the newcomer's user list.
                            box.put(Protocol.userlist(chatServer.roster() + assigned))
                            wsClients[assigned] = Guest(this, box)
                            chatServer.broadcast(joinEv, exclude = assigned)
                        }
                    }
                    // The nick is stamped by these two, so a browser can speak
                    // for nobody else — exactly as for a native client.
                    "chat", "typing", "edit", "delete" -> {
                        val who = nick ?: continue
                        cleanGuestEvent(who, data, MAX_WEB_CHAT_CHARS)?.let { chatServer.relay(it) }
                    }
                    "file_start", "file_chunk", "file_end" ->
                        uploads?.accept(data)?.let { chatServer.relay(it) }
                    "renew" -> {
                        outbox?.put(buildJsonObject {
                            put("type", "renewed")
                            put("ok", renew())
                        })
                    }
                }
            }
        } catch (_: Exception) {
            // browser closed / transport error
        } finally {
            val who = nick
            if (who != null) {
                val leaveEv = Protocol.leave(who)
                val left = synchronized(chatServer.membership) {
                    wsClients.remove(who)?.also {
                        it.outbox.close()
                        chatServer.broadcast(leaveEv)
                    }
                }
                if (left != null) onEvent(leaveEv)
            }
        }
    }

    /** End a guest's connection; its read loop then announces the leave. */
    private suspend fun WebSocketSession.hangUp() {
        withTimeoutOrNull(ChatServer.KICK_TIMEOUT_MS) {
            close(CloseReason(CloseReason.Codes.NORMAL, ""))
            // Let the browser's side of the goodbye arrive.
            (this@hangUp as? DefaultWebSocketSession)?.closeReason?.await()
        }
        cancel()                                  // a peer that ignores goodbyes
    }

    /**
     * Host names the address the browser dialled, and Origin the page that
     * opened the WebSocket; a script can forge neither. Subdomains count as
     * ours, Tor routes them here as well. Before the onion address is known
     * nobody can have come through it, so everything is refused.
     */
    private fun isOurs(hostHeader: String?, origin: String?): Boolean {
        val onion = chatServer.onionId
        val host = hostname("http://" + (hostHeader ?: ""))
        if (onion.isEmpty() || (host != onion && !host.endsWith(".$onion"))) return false
        return origin == null || hostname(origin) == host
    }

    private fun hostname(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull()?.lowercase() ?: ""

    companion object {
        private const val MAX_WEB_CHAT_CHARS = 4000
        /** Between two renewals asked from the page (Tor refuses NEWNYM more
         *  often than every 10 s). Same as desktop's RENEW_INTERVAL. */
        private const val RENEW_INTERVAL_MS = 30_000L
    }

    // ── Called by ChatServer ─────────────────────────────────────────────

    internal fun outboxes(): List<Pair<String, Outbox>> = wsClients.map { (nick, g) -> nick to g.outbox }

    internal fun nicks(): List<String> = wsClients.keys.toList()

    internal suspend fun kick(nick: String) {
        val guest = wsClients[nick] ?: return
        guest.outbox.put(Protocol.kicked())
        guest.outbox.finish(ChatServer.KICK_TIMEOUT_MS)
        guest.session.hangUp()
    }

    private suspend fun WebSocketSession.sendJson(payload: JsonObject) {
        send(Frame.Text(json.encodeToString(JsonObject.serializer(), payload)))
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    /**
     * Sanitize a requested nick and make it unique, tagging it "[web]" so a
     * browser participant is always distinguishable from a native one (the
     * bracket characters are outside the native clients' allowed nick set, so
     * a TCP peer cannot impersonate a web user or vice versa).
     */
    private fun makeNick(raw: String): String {
        val sanitized = raw.filter { it in ChatServer.NICK_CHARS }.take(20)
        // One pool with the native clients, including nicks of users who have
        // left: see ChatServer.claimNick.
        return chatServer.claimNick("[web]" + sanitized.ifEmpty { "user" })
    }

    /** Length-independent comparison so the password check can't be timed. */
    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
