package app.dustbird.mail.sync

import app.dustbird.mail.core.mime.ParsedHeaders
import app.dustbird.mail.core.model.FolderRole
import app.dustbird.mail.core.net.FetchedMessage
import app.dustbird.mail.core.net.MessageFlags
import app.dustbird.mail.data.db.FolderEntity
import app.dustbird.mail.idle.IdlePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RealTimePolicyTest {
    private fun folder(id: Long, path: String, role: FolderRole? = null, notify: Boolean = false) = FolderEntity(
        id = id,
        accountId = 1L,
        path = path,
        delimiter = "/",
        attributes = "",
        role = role,
        roleConfirmed = role != null,
        uidValidity = 1L,
        highestUid = 10L,
        baselineComplete = true,
        syncedAt = 0L,
        notifyEnabled = notify,
    )

    private fun message(seen: Boolean, draft: Boolean) = FetchedMessage(
        uid = 1L,
        flags = MessageFlags(seen = seen, answered = false, flagged = false, draft = draft, deleted = false),
        internalDate = null,
        size = 100,
        headers = ParsedHeaders(
            messageId = "<m@example.test>",
            inReplyTo = null,
            references = emptyList(),
            from = emptyList(),
            replyTo = emptyList(),
            to = emptyList(),
            cc = emptyList(),
            subject = "subject",
            sentAt = null,
            contentType = "text/plain",
            deliveryHeaderValues = emptyList(),
        ),
        preview = "",
        hasAttachment = false,
    )

    @Test
    fun customIncomingFoldersDefaultToNotifyOnNonGmailAccountsOnly() {
        assertTrue(SyncPolicy.defaultNotifyEnabled(role = null, isSilentCandidate = false, multiFolderVisibility = false))
        assertFalse(SyncPolicy.defaultNotifyEnabled(role = null, isSilentCandidate = true, multiFolderVisibility = false))
        assertFalse(SyncPolicy.defaultNotifyEnabled(role = FolderRole.SPAM, isSilentCandidate = false, multiFolderVisibility = false))
        assertFalse(SyncPolicy.defaultNotifyEnabled(role = null, isSilentCandidate = false, multiFolderVisibility = true))
    }

    @Test
    fun notifiableFoldersOrderInboxFirstAndIncludeGmailAllOrOptedInFolders() {
        val inbox = folder(1, "INBOX", FolderRole.INBOX)
        val all = folder(2, "[Gmail]/All Mail", FolderRole.ALL)
        val spam = folder(3, "Spam", FolderRole.SPAM, notify = false)
        val optedSpam = folder(4, "Spam", FolderRole.SPAM, notify = true)
        val custom = folder(5, "Work", role = null, notify = true)

        assertEquals(listOf(1L, 2L, 5L, 4L), SyncPolicy.notifiableFolders(listOf(custom, spam, all, optedSpam, inbox), multiFolderVisibility = true).map { it.id })
        assertEquals(listOf(1L, 5L, 4L), SyncPolicy.notifiableFolders(listOf(custom, spam, all, optedSpam, inbox), multiFolderVisibility = false).map { it.id })
    }

    @Test
    fun dedupKeyDeduplicatesAcrossFoldersByMessageIdAndFallsBackToFolderUid() {
        assertEquals("mid|<abc@example.test>", SyncPolicy.dedupKey(1L, 10L, " <abc@example.test> "))
        assertEquals(SyncPolicy.dedupKey(1L, 10L, "<abc@example.test>"), SyncPolicy.dedupKey(2L, 99L, "<abc@example.test>"))
        assertEquals("2|99", SyncPolicy.dedupKey(2L, 99L, null))
        assertEquals("2|99", SyncPolicy.dedupKey(2L, 99L, "   "))
    }

    @Test
    fun onlyUnreadNonDraftMessagesTriggerNotifications() {
        assertTrue(SyncPolicy.isNotifiableMessage(message(seen = false, draft = false)))
        assertFalse(SyncPolicy.isNotifiableMessage(message(seen = true, draft = false)))
        assertFalse(SyncPolicy.isNotifiableMessage(message(seen = false, draft = true)))
    }

    @Test
    fun idlePolicyHandlesMissingUidNextBackoffCapsAndAlarmCadence() {
        assertTrue(IdlePolicy.shouldSyncAfterOpen(uidNext = -1L, highestKnownUid = 10L))
        assertFalse(IdlePolicy.shouldSyncAfterOpen(uidNext = 11L, highestKnownUid = 10L))
        assertTrue(IdlePolicy.shouldSyncAfterOpen(uidNext = 12L, highestKnownUid = 10L))
        assertEquals(30_000L, IdlePolicy.nextBackoff(15_000L))
        assertEquals(IdlePolicy.MAX_BACKOFF_MS, IdlePolicy.nextBackoff(IdlePolicy.MAX_BACKOFF_MS))
        assertEquals(IdlePolicy.HEARTBEAT_INTERVAL_MS, IdlePolicy.nextAlarmDelay(hasFallbackOrExtraFolders = false))
        assertEquals(IdlePolicy.FALLBACK_POLL_MS, IdlePolicy.nextAlarmDelay(hasFallbackOrExtraFolders = true))
        assertEquals(45_000L, IdlePolicy.nextAlarmDelay(hasFallbackOrExtraFolders = false, soonestWakeDelayMs = 45_000L))
        assertEquals(IdlePolicy.INITIAL_BACKOFF_MS, IdlePolicy.nextAlarmDelay(hasFallbackOrExtraFolders = false, soonestWakeDelayMs = 1_000L))
    }
}
