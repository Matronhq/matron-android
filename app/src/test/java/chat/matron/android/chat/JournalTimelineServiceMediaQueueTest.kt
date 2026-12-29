package chat.matron.android.chat

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import chat.matron.android.journal.ConvoSummaryDTO
import chat.matron.android.journal.FakeConnector
import chat.matron.android.journal.FakeWebSocketConnection
import chat.matron.android.journal.JournalApi
import chat.matron.android.journal.JournalApiError
import chat.matron.android.journal.JournalEvent
import chat.matron.android.journal.JournalStore
import chat.matron.android.journal.JournalSyncEngine
import chat.matron.android.journal.MediaOutboxFiles
import chat.matron.android.journal.QueuedMediaAttachment
import chat.matron.android.journal.db.MatronDatabase
import chat.matron.android.journal.db.MediaOutboxEntity
import chat.matron.android.journal.db.OutboxEntity
import chat.matron.android.models.SyncConnectionState
import chat.matron.android.models.TimelineSendState
import chat.matron.android.models.UserSession
import java.io.File
import java.time.Instant
import java.util.Collections
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/// Queued photos, files and voice notes as the conversation shows them:
/// waiting while offline, never failed for it; failed only on a refusal.
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class JournalTimelineServiceMediaQueueTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val scratch = File(System.getProperty("java.io.tmpdir"), "timeline-media-queue-${System.nanoTime()}")
    private val files = MediaOutboxFiles(File(scratch, "queue"))

    @After
    fun tearDown() {
        scratch.deleteRecursively()
    }

    private suspend fun makeStore(): JournalStore {
        val store = JournalStore(MatronDatabase.inMemory(context), ownSender = "user:alice", mediaOutboxFiles = files)
        store.applyColdSnapshot(listOf(ConvoSummaryDTO("c1", "", "running", 0, "", 0)), headSeq = 0)
        return store
    }

    private fun source(name: String) = File(scratch, "src-${System.nanoTime()}-$name").apply {
        parentFile?.mkdirs()
        writeBytes(byteArrayOf(1, 2, 3, 4))
    }

    private suspend fun waitUntil(timeoutMs: Long = 10_000, predicate: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            delay(15)
        }
        fail("timed out waiting for condition")
    }

    private fun mediaRow(
        localID: String, blobRef: String? = null, state: String = OutboxEntity.STATE_QUEUED,
        attempts: Int = 0, lastError: String? = null, type: String = "file",
    ) = MediaOutboxEntity(
        localID = localID, convoID = "c1", createdAt = 1, position = 0, file = "$localID.m4a", type = type,
        name = "voice-note.m4a", contentType = "audio/mp4", size = 4, caption = null,
        batchID = null, batchIndex = null, batchTotal = null, blobRef = blobRef, state = state,
        attempts = attempts, lastError = lastError,
    )

    @Test
    fun aVoiceNoteAndPhotoQueuedOfflineShowAsWaitingInOrderWithText() = runBlocking {
        val store = makeStore()
        val api = JournalApi("https://x")
        val engine = JournalSyncEngine(api, store, FakeConnector(emptyList()), token = "t", ownSender = "user:alice", backoffBaseSeconds = 0.01)
        val service = JournalTimelineService("c1", store, engine, api, UserSession("alice", "d1", "https://x", "t"))
        assertTrue(service.queuesMedia)
        val snapshots = Collections.synchronizedList(mutableListOf<List<TimelineItem>>())
        val job = launch { runCatching { service.items().collect { snapshots.add(it) } } }
        waitUntil { snapshots.isNotEmpty() }
        engine.stop() // Offline, as a phone with no signal settles

        store.outboxInsert("T0", "c1", "typed before", now = System.currentTimeMillis() - 5_000)
        service.queueMedia(
            listOf(
                QueuedMediaAttachment(source("rec.m4a"), isImage = false, name = "voice-note.m4a", contentType = "audio/mp4"),
                QueuedMediaAttachment(source("p.jpg"), isImage = true, name = "p.jpg", contentType = "image/jpeg"),
            ),
            caption = "have a listen",
        )

        waitUntil { snapshots.last().size == 3 }
        val items = snapshots.last()
        assertEquals(listOf(TimelineSendState.Queued, TimelineSendState.Queued, TimelineSendState.Queued), items.map { it.sendState })
        assertEquals(TimelineItem.Kind.Text("typed before", null), items[0].kind)
        val note = items[1].kind as TimelineItem.Kind.File
        assertEquals("voice-note.m4a", note.filename)
        assertEquals("have a listen", note.caption)
        assertNull("nothing to download", note.url)
        assertEquals("drawn as a voice note", VoiceNoteTranscript.None, items[1].voiceNote)
        val image = items[2].kind as TimelineItem.Kind.Image
        assertTrue("drawn from the device's own copy", image.url!!.startsWith("file:"))
        assertTrue(File(java.net.URI(image.url!!)).exists())
        assertTrue(items.all { it.isOwn && it.id.startsWith("echo:") })

        // Discard takes the bubble, the row and the file.
        service.discardSend(items[2].id)
        waitUntil { snapshots.last().size == 2 }
        assertEquals(1, store.mediaOutboxPending().size)
        job.cancel()
    }

    @Test
    fun beingOfflineIsWaitingAndOnlyARefusalIsFailed() {
        val overlay = JournalTimelineService.OverlayState(staleness = 30.seconds)
        val waiting = mediaRow("a")
        val written = mediaRow("b", blobRef = "b1", attempts = 1)
        val refused = mediaRow("c", state = OutboxEntity.STATE_FAILED, lastError = "That file is too large.")

        overlay.setSyncState(SyncConnectionState.Offline(null))
        assertEquals(TimelineSendState.Queued, overlay.sendState(waiting))
        assertEquals(TimelineSendState.Queued, overlay.sendState(written))
        assertEquals(TimelineSendState.Failed("That file is too large."), overlay.sendState(refused))

        overlay.setSyncState(SyncConnectionState.Connecting)
        assertEquals("no socket yet", TimelineSendState.Queued, overlay.sendState(waiting))
        assertEquals(TimelineSendState.Sending, overlay.sendState(written))

        overlay.setSyncState(SyncConnectionState.Running)
        assertEquals("uploading", TimelineSendState.Sending, overlay.sendState(waiting))
        assertEquals(TimelineSendState.Sending, overlay.sendState(written))
        assertEquals(TimelineSendState.Failed("That file is too large."), overlay.sendState(refused))
    }

    /// The journal's row and the queued bubble never show together: the pass
    /// that sees the row carrying a queued upload hides that bubble.
    @Test
    fun theJournalRowHidesTheQueuedBubbleItConfirms() {
        val overlay = JournalTimelineService.OverlayState(staleness = 30.seconds)
        overlay.setMediaOutbox(listOf(mediaRow("sent", blobRef = "b1", attempts = 1), mediaRow("other", blobRef = "b2", attempts = 1)))
        val row = JournalEvent(
            5, "c1", Instant.ofEpochMilli(5000), "user:alice", "file",
            buildJsonObject { put("blob_ref", "b1"); put("name", "voice-note.m4a") },
        )

        overlay.reconcile(listOf(row), "user:alice")

        assertEquals(listOf("other"), overlay.visibleMediaSends().map { it.localID })
    }

    @Test
    fun aRefusedUploadShowsFailedAndRetrySendsItAgain() = runBlocking {
        val store = makeStore()
        val api = JournalApi("https://x")
        var refuse = true
        val socket = FakeWebSocketConnection().apply { serve("""{"kind":"control","op":"hello_ok","seq":0}""") }
        val engine = JournalSyncEngine(
            api, store, FakeConnector(listOf(socket)), token = "t", ownSender = "user:alice", backoffBaseSeconds = 0.01,
            mediaUploader = { _, _ -> if (refuse) throw JournalApiError.Http(413, "That file is too large.") else "b9" },
        )
        val service = JournalTimelineService("c1", store, engine, api, UserSession("alice", "d1", "https://x", "t"))
        val snapshots = Collections.synchronizedList(mutableListOf<List<TimelineItem>>())
        val job = launch { runCatching { service.items().collect { snapshots.add(it) } } }
        engine.beginSync()
        engine.waitUntilReady()

        service.queueMedia(listOf(QueuedMediaAttachment(source("big.bin"), isImage = false, name = "big.bin", contentType = "application/octet-stream")), null)
        waitUntil { snapshots.lastOrNull()?.singleOrNull()?.sendState is TimelineSendState.Failed }
        val failed = snapshots.last().single()
        assertEquals(TimelineSendState.Failed("That file is too large."), failed.sendState)

        refuse = false
        service.retrySend(failed.id)
        waitUntil { socket.sent.any { it.contains("\"blob_ref\":\"b9\"") } }
        // The timeline follows the store a moment behind the socket write.
        waitUntil { snapshots.last().single().sendState == TimelineSendState.Sending }
        assertEquals(TimelineSendState.Sending, snapshots.last().single().sendState)
        job.cancel()
        engine.endSync()
    }
}
