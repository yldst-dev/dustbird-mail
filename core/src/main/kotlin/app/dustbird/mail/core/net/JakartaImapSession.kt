package app.dustbird.mail.core.net

import app.dustbird.mail.core.folder.FolderInfo
import app.dustbird.mail.core.mime.MessageParser
import app.dustbird.mail.core.mime.ParsedContent
import app.dustbird.mail.core.model.Credentials
import app.dustbird.mail.core.model.ServerEndpoint
import com.sun.mail.iap.Argument
import com.sun.mail.iap.Response
import com.sun.mail.imap.IMAPFolder
import com.sun.mail.imap.IMAPMessage
import com.sun.mail.imap.IMAPStore
import com.sun.mail.imap.protocol.BODY
import com.sun.mail.imap.protocol.FLAGS
import com.sun.mail.imap.protocol.FetchResponse
import com.sun.mail.imap.protocol.IMAPProtocol
import com.sun.mail.imap.protocol.IMAPResponse
import com.sun.mail.imap.protocol.INTERNALDATE
import com.sun.mail.imap.protocol.ListInfo
import com.sun.mail.imap.protocol.RFC822SIZE
import com.sun.mail.imap.protocol.UID
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.Message
import javax.mail.MessagingException
import javax.mail.Part
import javax.mail.Session
import javax.mail.internet.MimeMessage
import javax.mail.search.HeaderTerm

object JakartaImapConnector : ImapConnector {
    override fun connect(endpoint: ServerEndpoint, credentials: Credentials): ImapSession {
        val session = Session.getInstance(SessionConfig.imap(endpoint, credentials.bearer))
        val store = session.getStore("imap") as IMAPStore
        store.connect(endpoint.host, endpoint.port, credentials.username, credentials.password)
        return JakartaImapSession(store)
    }
}

class JakartaImapSession(private val store: IMAPStore) : ImapSession {
    private val folders = HashMap<String, IMAPFolder>()

    override fun capabilities(): Set<String> =
        listOf("IDLE", "UIDPLUS", "MOVE", "SPECIAL-USE", "LIST-EXTENDED", "CONDSTORE", "X-GM-EXT-1")
            .filter { store.hasCapability(it) }
            .toSet()

    override fun listFolders(): List<FolderInfo> {
        val root = store.defaultFolder as IMAPFolder
        val extended = store.hasCapability("SPECIAL-USE") && store.hasCapability("LIST-EXTENDED")
        val command = if (extended) "LIST \"\" \"*\" RETURN (SPECIAL-USE)" else "LIST \"\" \"*\""
        @Suppress("UNCHECKED_CAST")
        return root.doCommand { protocol ->
            val responses = protocol.command(command, null)
            val found = ArrayList<FolderInfo>()
            for (index in responses.indices) {
                val response = responses[index]
                if (response is IMAPResponse && response.keyEquals("LIST")) {
                    val info = ListInfo(response)
                    val delimiter = info.separator.takeIf { it != '\u0000' }
                    found += FolderInfo(info.name, delimiter, info.attrs.toSet())
                    responses[index] = null
                }
            }
            finish(protocol, responses)
            found
        } as List<FolderInfo>
    }

    override fun open(path: String, readOnly: Boolean): FolderStatus {
        val folder = folders.getOrPut(path) { store.getFolder(path) as IMAPFolder }
        if (folder.isOpen) folder.close(false)
        folder.open(if (readOnly) Folder.READ_ONLY else Folder.READ_WRITE)
        return FolderStatus(folder.uidValidity, folder.uidNext, folder.messageCount)
    }

    override fun listUids(path: String, fromUid: Long, toUid: Long?): List<Long> {
        val folder = ensureOpen(path)
        val range = "$fromUid:${toUid ?: "*"}"
        return uidSearch(folder, "UID SEARCH UID $range", null).filter { it >= fromUid && (toUid == null || it <= toUid) }
    }

    override fun fetchMessages(path: String, uids: List<Long>, deliveryHeaders: List<String>): List<app.dustbird.mail.core.net.FetchedMessage> {
        if (uids.isEmpty()) return emptyList()
        val folder = ensureOpen(path)
        val result = ArrayList<app.dustbird.mail.core.net.FetchedMessage>()
        uids.sorted().chunked(MAX_UIDS_PER_COMMAND).forEach { chunk ->
            val command = "UID FETCH ${uidSet(chunk)} (UID FLAGS INTERNALDATE RFC822.SIZE BODY.PEEK[]<0.$PREVIEW_BYTES>)"
            fetch(folder, command) { response ->
                val uid = (response.getItem(UID::class.java) as? UID)?.uid ?: return@fetch
                val body = (response.getItem(BODY::class.java) as? BODY)?.byteArray?.let { it.newBytes ?: ByteArray(0) } ?: ByteArray(0)
                val message = MessageParser.parseRaw(body)
                val content = MessageParser.content(message)
                val headers = MessageParser.headers(message, deliveryHeaders)
                result += FetchedMessage(
                    uid = uid,
                    flags = flagsOf(response.getItem(FLAGS::class.java) as? FLAGS),
                    internalDate = (response.getItem(INTERNALDATE::class.java) as? INTERNALDATE)?.date?.toInstant(),
                    size = (response.getItem(RFC822SIZE::class.java) as? RFC822SIZE)?.size?.toInt() ?: 0,
                    headers = headers,
                    preview = MessageParser.preview(content),
                    hasAttachment = content.attachments.isNotEmpty() || headers.contentType?.startsWith("multipart/mixed") == true,
                )
            }
        }
        return result.filter { it.uid in uids }.sortedBy { it.uid }
    }

    override fun fetchFlags(path: String, uids: List<Long>): Map<Long, MessageFlags> {
        if (uids.isEmpty()) return emptyMap()
        val folder = ensureOpen(path)
        val result = HashMap<Long, MessageFlags>()
        uids.sorted().chunked(MAX_UIDS_PER_COMMAND).forEach { chunk ->
            fetch(folder, "UID FETCH ${uidSet(chunk)} (UID FLAGS)") { response ->
                val uid = (response.getItem(UID::class.java) as? UID)?.uid ?: return@fetch
                result[uid] = flagsOf(response.getItem(FLAGS::class.java) as? FLAGS)
            }
        }
        return result.filterKeys { it in uids }
    }

    override fun fetchContent(path: String, uid: Long): ParsedContent? {
        val folder = ensureOpen(path)
        val message = folder.getMessageByUID(uid) as? IMAPMessage ?: return null
        return try {
            MessageParser.contentStrict(message)
        } catch (_: MessagingException) {
            fetchWhole(message)
        } catch (_: IOException) {
            fetchWhole(message)
        }
    }

    private fun fetchWhole(message: IMAPMessage): ParsedContent = MessageParser.contentStrict(wholeMessage(message))

    override fun setSeen(path: String, uid: Long, seen: Boolean) {
        val folder = ensureOpen(path)
        folder.getMessageByUID(uid)?.setFlag(Flags.Flag.SEEN, seen)
    }

    override fun setFlag(path: String, uids: List<Long>, flag: MessageFlag, value: Boolean) {
        val folder = ensureOpen(path)
        val messages = messagesOf(folder, uids)
        if (messages.isEmpty()) return
        val jakartaFlag = when (flag) {
            MessageFlag.SEEN -> Flags.Flag.SEEN
            MessageFlag.FLAGGED -> Flags.Flag.FLAGGED
            MessageFlag.ANSWERED -> Flags.Flag.ANSWERED
        }
        folder.setFlags(messages, Flags(jakartaFlag), value)
    }

    override fun move(path: String, uids: List<Long>, target: String) {
        val folder = ensureOpen(path)
        val messages = messagesOf(folder, uids)
        if (messages.isEmpty()) return
        val destination = store.getFolder(target)
        if (store.hasCapability("MOVE")) {
            folder.moveMessages(messages, destination)
        } else {
            folder.copyMessages(messages, destination)
            remove(folder, messages)
        }
    }

    override fun delete(path: String, uids: List<Long>) {
        val folder = ensureOpen(path)
        val messages = messagesOf(folder, uids)
        if (messages.isNotEmpty()) remove(folder, messages)
    }

    override fun search(path: String, query: String): List<Long> {
        val folder = ensureOpen(path)
        val arguments = Argument()
        if (query.any { it.code > 127 }) {
            arguments.writeAtom("CHARSET")
            arguments.writeAtom("UTF-8")
        }
        arguments.writeAtom("TEXT")
        arguments.writeString(query, "UTF-8")
        return uidSearch(folder, "UID SEARCH", arguments)
    }

    override fun fetchAttachment(path: String, uid: Long, index: Int, sink: OutputStream): Boolean {
        val folder = ensureOpen(path)
        val message = folder.getMessageByUID(uid) as? IMAPMessage ?: return false
        val source: Part = try {
            message.contentType
            message
        } catch (_: MessagingException) {
            wholeMessage(message)
        }
        val part = MessageParser.attachmentPart(source, index) ?: return false
        part.inputStream.use { it.copyTo(sink) }
        return true
    }

    private fun uidSearch(folder: IMAPFolder, command: String, arguments: Argument?): List<Long> {
        @Suppress("UNCHECKED_CAST")
        return folder.doCommand { protocol ->
            val responses = protocol.command(command, arguments)
            val found = ArrayList<Long>()
            for (index in responses.indices) {
                val response = responses[index]
                if (response is IMAPResponse && response.keyEquals("SEARCH")) {
                    while (true) {
                        val number = response.readLong()
                        if (number < 0) break
                        found += number
                    }
                    responses[index] = null
                }
            }
            finish(protocol, responses)
            found.sorted()
        } as List<Long>
    }

    private fun messagesOf(folder: IMAPFolder, uids: List<Long>): Array<Message> =
        if (uids.isEmpty()) emptyArray() else folder.getMessagesByUID(uids.toLongArray()).filterNotNull().toTypedArray()

    private fun remove(folder: IMAPFolder, messages: Array<Message>) {
        folder.setFlags(messages, Flags(Flags.Flag.DELETED), true)
        if (store.hasCapability("UIDPLUS")) folder.expunge(messages) else folder.expunge()
    }

    private fun wholeMessage(message: IMAPMessage): MimeMessage =
        MessageParser.parseRaw(ByteArrayOutputStream().also { message.writeTo(it) }.toByteArray())

    override fun append(path: String, raw: ByteArray, seen: Boolean, draft: Boolean): Long? {
        val folder = folders.getOrPut(path) { store.getFolder(path) as IMAPFolder }
        val message: MimeMessage = MessageParser.parseRaw(raw)
        if (seen) message.setFlag(Flags.Flag.SEEN, true)
        if (draft) message.setFlag(Flags.Flag.DRAFT, true)
        val appended = folder.appendUIDMessages(arrayOf(message))
        return appended.firstOrNull()?.uid
    }

    override fun findByMessageId(path: String, messageId: String): List<Long> {
        val folder = ensureOpen(path)
        return folder.search(HeaderTerm("Message-ID", messageId)).map { folder.getUID(it) }
    }

    override fun removeByMessageId(path: String, messageId: String): Int {
        val folder = ensureOpen(path)
        val matches = folder.search(HeaderTerm("Message-ID", messageId))
        if (matches.isEmpty()) return 0
        folder.setFlags(matches, Flags(Flags.Flag.DELETED), true)
        if (store.hasCapability("UIDPLUS")) folder.expunge(matches)
        return matches.size
    }

    override fun noop(path: String) {
        val folder = ensureOpen(path)
        folder.doCommand { protocol ->
            protocol.noop()
            null
        }
    }

    override fun idle(path: String, heartbeatMillis: Long, onChange: () -> Unit) {
        val folder = ensureOpen(path)
        val listener = object : javax.mail.event.MessageCountAdapter() {
            override fun messagesAdded(event: javax.mail.event.MessageCountEvent) = onChange()
            override fun messagesRemoved(event: javax.mail.event.MessageCountEvent) = onChange()
        }
        folder.addMessageCountListener(listener)
        val watchdog = if (heartbeatMillis > 0L) {
            Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "imap-idle-refresh").apply { isDaemon = true } }.also { executor ->
                executor.scheduleWithFixedDelay(
                    {
                        try {
                            noop(path)
                        } catch (_: Exception) {
                            close()
                        }
                    },
                    heartbeatMillis,
                    heartbeatMillis,
                    TimeUnit.MILLISECONDS,
                )
            }
        } else {
            null
        }
        try {
            while (store.isConnected && folder.isOpen) folder.idle(true)
        } finally {
            watchdog?.shutdownNow()
            runCatching { folder.removeMessageCountListener(listener) }
        }
    }

    override fun close() {
        folders.values.forEach { runCatching { if (it.isOpen) it.close(false) } }
        runCatching { store.close() }
    }

    private fun ensureOpen(path: String): IMAPFolder {
        val folder = folders[path]
        if (folder == null || !folder.isOpen) open(path)
        return folders.getValue(path)
    }

    private fun fetch(folder: IMAPFolder, command: String, handle: (FetchResponse) -> Unit) {
        folder.doCommand { protocol ->
            val responses = protocol.command(command, null)
            for (index in responses.indices) {
                val response = responses[index]
                if (response is FetchResponse) {
                    handle(response)
                    responses[index] = null
                }
            }
            finish(protocol, responses)
            null
        }
    }

    private fun finish(protocol: IMAPProtocol, responses: Array<Response?>) {
        val last = responses.last { it != null }!!
        protocol.notifyResponseHandlers(responses)
        protocol.handleResult(last)
    }

    private fun flagsOf(flags: FLAGS?): MessageFlags = MessageFlags(
        seen = flags?.contains(Flags.Flag.SEEN) == true,
        answered = flags?.contains(Flags.Flag.ANSWERED) == true,
        flagged = flags?.contains(Flags.Flag.FLAGGED) == true,
        draft = flags?.contains(Flags.Flag.DRAFT) == true,
        deleted = flags?.contains(Flags.Flag.DELETED) == true,
    )

    companion object {
        private const val PREVIEW_BYTES = 16384
        private const val MAX_UIDS_PER_COMMAND = 100

        fun uidSet(uids: List<Long>): String {
            val sorted = uids.sorted()
            val parts = ArrayList<String>()
            var start = sorted.first()
            var previous = start
            for (uid in sorted.drop(1)) {
                if (uid == previous + 1) {
                    previous = uid
                } else {
                    parts += if (start == previous) "$start" else "$start:$previous"
                    start = uid
                    previous = uid
                }
            }
            parts += if (start == previous) "$start" else "$start:$previous"
            return parts.joinToString(",")
        }
    }
}
