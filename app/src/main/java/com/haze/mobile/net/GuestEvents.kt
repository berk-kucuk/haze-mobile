package com.haze.mobile.net

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.util.UUID

/*
 * What the host accepts from a guest, native and browser alike — the Kotlin
 * twin of clean_guest_event and UploadGate in desktop's network/protocol.py.
 */

/** A string field cut to [limit]; "" if it is missing or something else. */
internal fun JsonObject.text(key: String, limit: Int = Int.MAX_VALUE): String =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.take(limit) ?: ""

private fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }

/**
 * Rebuild a chat/typing/delete/edit event from the fields it may have.
 *
 * Only known fields survive, each bounded, stamped with the sender's own nick.
 * Null if there is nothing valid to relay.
 */
internal fun cleanGuestEvent(
    nick: String, data: JsonObject, maxChars: Int = Protocol.MAX_CHAT_CHARS,
): JsonObject? {
    val kind = data.text("type")
    val msgId = data.text("msg_id", Protocol.MAX_ID_CHARS)
    if (kind == "typing") {
        return Protocol.typing(nick, (data["state"] as? JsonPrimitive)?.booleanOrNull == true)
    }
    if (kind == "delete") return if (msgId.isEmpty()) null else Protocol.delete(nick, msgId)
    val content = data.text("content", maxChars)
    if (content.isEmpty()) return null
    return when (kind) {
        "edit" -> if (msgId.isEmpty()) null else Protocol.edit(nick, msgId, content)
        "chat" -> {
            val replyTo = data.text("reply_to_nick", Protocol.MAX_NICK_CHARS).ifEmpty { null }
            Protocol.chat(
                nick, content, msgId.ifEmpty { UUID.randomUUID().toString() },
                replyToNick = replyTo,
                replyToContent = data.text("reply_to_content", Protocol.MAX_REPLY_CHARS),
                disappearSecs = (data.int("disappear_secs") ?: 0).coerceIn(0, Protocol.MAX_DISAPPEAR_SECS),
            )
        }
        else -> null
    }
}

/**
 * Checks one sender's file frames before the host relays them.
 *
 * Every limit counts what actually arrives rather than trusting the sender's
 * header: a declared one-chunk file must not be followed by unlimited chunks.
 * Used by one connection's read loop only, so it needs no lock.
 */
internal class UploadGate(private val nick: String) {
    private class Upload(val chunks: Int) {
        var bytes = 0L
        val seen = HashSet<Int>()
    }

    private val open = HashMap<String, Upload>()

    /** The frame to relay, or null to drop it. */
    fun accept(data: JsonObject): JsonObject? {
        val fileId = data.text("file_id", Protocol.MAX_ID_CHARS).ifEmpty { return null }
        val kind = data.text("type")

        if (kind == "file_start") {
            if (fileId in open || open.size >= Protocol.MAX_UPLOADS_PER_SENDER) return null
            val totalSize = data.int("total_size") ?: return null
            val totalChunks = data.int("total_chunks") ?: return null
            if (totalSize !in 1..Protocol.MAX_FILE_BYTES) return null
            if (totalChunks !in 1..Protocol.MAX_FILE_CHUNKS) return null
            // Shown, and offered as a download name, by every client: strip
            // anything that could escape a directory when saved.
            val name = data.text("filename", 1024).replace('\\', '/').substringAfterLast('/')
                .trim().takeLast(120).ifEmpty { "file" }
            val mime = data.text("mime", 100).ifEmpty { "application/octet-stream" }
            open[fileId] = Upload(totalChunks)
            return Protocol.fileStart(nick, fileId, name, mime, totalSize, totalChunks)
        }

        val upload = open[fileId] ?: return null
        if (kind == "file_end") {
            open.remove(fileId)
            return Protocol.fileEnd(nick, fileId)
        }
        if (kind != "file_chunk") return null
        val index = data.int("chunk_index") ?: return null
        if (index !in 0 until upload.chunks || index in upload.seen) return null
        val chunk = data.text("data", Protocol.MAX_CHUNK_B64 + 1)
        if (chunk.isEmpty() || chunk.length > Protocol.MAX_CHUNK_B64) return null
        upload.bytes += chunk.length * 3L / 4L
        if (upload.bytes > Protocol.MAX_FILE_BYTES + 1024) {
            open.remove(fileId)
            // Tell the receivers it is over, so they drop their buffers.
            return Protocol.fileEnd(nick, fileId)
        }
        upload.seen += index
        return Protocol.fileChunk(nick, fileId, index, chunk)
    }
}
