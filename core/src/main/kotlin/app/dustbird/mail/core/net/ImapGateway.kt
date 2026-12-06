package app.dustbird.mail.core.net

import app.dustbird.mail.core.folder.FolderInfo
import app.dustbird.mail.core.mime.ParsedContent
import app.dustbird.mail.core.mime.ParsedHeaders
import app.dustbird.mail.core.model.Credentials
import app.dustbird.mail.core.model.ServerEndpoint
import java.io.OutputStream
import java.time.Instant

data class FolderStatus(val uidValidity: Long, val uidNext: Long, val exists: Int)

data class MessageFlags(
    val seen: Boolean,
    val answered: Boolean,
    val flagged: Boolean,
    val draft: Boolean,
    val deleted: Boolean,
)

data class FetchedMessage(
    val uid: Long,
    val flags: MessageFlags,
    val internalDate: Instant?,
    val size: Int,
    val headers: ParsedHeaders,
    val preview: String,
    val hasAttachment: Boolean,
)

enum class MessageFlag { SEEN, FLAGGED, ANSWERED }

interface ImapSession : AutoCloseable {
    fun capabilities(): Set<String>
    fun listFolders(): List<FolderInfo>
    fun open(path: String, readOnly: Boolean = false): FolderStatus
    fun listUids(path: String, fromUid: Long, toUid: Long?): List<Long>
    fun fetchMessages(path: String, uids: List<Long>, deliveryHeaders: List<String>): List<FetchedMessage>
    fun fetchFlags(path: String, uids: List<Long>): Map<Long, MessageFlags>
    fun fetchContent(path: String, uid: Long): ParsedContent?
    fun setSeen(path: String, uid: Long, seen: Boolean)
    fun setFlag(path: String, uids: List<Long>, flag: MessageFlag, value: Boolean)
    fun move(path: String, uids: List<Long>, target: String)
    fun delete(path: String, uids: List<Long>)
    fun search(path: String, query: String): List<Long>
    fun fetchAttachment(path: String, uid: Long, index: Int, sink: OutputStream): Boolean
    fun append(path: String, raw: ByteArray, seen: Boolean, draft: Boolean = false): Long?
    fun findByMessageId(path: String, messageId: String): List<Long>
    fun removeByMessageId(path: String, messageId: String): Int
    fun noop(path: String) = Unit
    fun idle(path: String, onChange: () -> Unit) = idle(path, DEFAULT_IDLE_HEARTBEAT_MS, onChange)
    fun idle(path: String, heartbeatMillis: Long, onChange: () -> Unit) = Unit

    companion object {
        const val DEFAULT_IDLE_HEARTBEAT_MS = 600_000L
    }
}

fun interface ImapConnector {
    fun connect(endpoint: ServerEndpoint, credentials: Credentials): ImapSession
}
