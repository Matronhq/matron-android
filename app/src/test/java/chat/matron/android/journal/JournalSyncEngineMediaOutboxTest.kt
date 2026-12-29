package chat.matron.android.journal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import chat.matron.android.journal.db.MatronDatabase
import chat.matron.android.journal.db.OutboxEntity
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/// The offline queue for photos, files and voice notes: a send is stored
/// before anything touches the network, uploads when there is a connection
/// (retrying while there isn't a working one), goes out once under one id in
/// the order it was made, and is confirmed by the journal's own row.
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class JournalSyncEngineMediaOutboxTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val scratch = File(System.getProperty("java.io.tmpdir"), "media-outbox-test-${System.nanoTime()}")
    private val queueDir = File(scratch, "queue")
    private val sourceDir = File(scratch, "source").apply { mkdirs() }

    @After
    fun tearDown() {
        scratch.deleteRecursively()
    }

    private fun helloOK(head: Long) = """{"kind":"control","op":"hello_ok","seq":$head}"""

    private fun ownMediaLine(seq: Long, blobRef: String, type: String = "file", convo: String = "c1") =
        """{"kind":"journal","seq":$seq,"convo_id":"$convo","ts":${System.currentTimeMillis() + 60_000},"sender":"user:alice","type":"$type","payload":{"blob_ref":"$blobRef","name":"n","content_type":"audio/mp4","size":3}}"""

    /// The database under the store [seededStore] made, for a test that breaks it.
    private lateinit var db: MatronDatabase

    private suspend fun seededStore(): JournalStore {
        db = MatronDatabase.inMemory(context)
        val store = JournalStore(
            db, ownSender = "user:alice",
            mediaOutboxFiles = MediaOutboxFiles(queueDir),
        )
        store.applyColdSnapshot(
            listOf(ConvoSummaryDTO("c1", "", "running", 0, "", 0), ConvoSummaryDTO("c2", "", "running", 0, "", 0)),
            headSeq = 0,
        )
        return store
    }

    /// Records every upload and answers with [answer] (default: a blob id
    /// made from the file's name).
    private class Uploader(var answer: suspend (File) -> String = { "blob-${it.name}" }) {
        val uploaded = CopyOnWriteArrayList<String>()
        suspend fun upload(file: File, contentType: String): String {
            uploaded += file.name
            return answer(file)
        }
    }

    private fun makeEngine(store: JournalStore, connector: WebSocketConnecting, uploader: Uploader) =
        JournalSyncEngine(
            api = FakeSnapshotSource(), store = store, connector = connector, token = "t",
            ownSender = "user:alice", search = null, backoffBaseSeconds = 0.01,
            mediaUploader = uploader::upload, mediaUploadRetryBase = 20.milliseconds,
        )

    private fun sentSendOps(socket: FakeWebSocketConnection) =
        socket.sent.mapNotNull { parseJsonObjectOrNull(it) }.filter { it.stringOrNull("op") == "send" }

    private suspend fun waitUntil(timeoutMs: Long = 10_000, cond: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < deadline) delay(10)
    }

    private fun voiceNote(name: String = "rec-${System.nanoTime()}.m4a"): QueuedMediaAttachment {
        val file = File(sourceDir, name).apply { writeBytes(byteArrayOf(1, 2, 3)) }
        return QueuedMediaAttachment(file, isImage = false, name = "voice-note.m4a", contentType = "audio/mp4")
    }

    private fun photo(): QueuedMediaAttachment {
        val file = File(sourceDir, "p-${System.nanoTime()}.jpg").apply { writeBytes(byteArrayOf(9, 9)) }
        return QueuedMediaAttachment(file, isImage = true, name = "photo.jpg", contentType = "image/jpeg")
    }

    @Test
    fun sendMediaOfflineStoresTheFileAndARowWithoutThrowing() = runBlocking {
        val store = seededStore()
        val uploader = Uploader()
        val engine = makeEngine(store, FakeConnector(emptyList()), uploader)
        var announced = 0
        engine.onQueuedWithoutConnection = { announced += 1 }
        val note = voiceNote()

        val ids = engine.sendMedia("c1", listOf(note), caption = "listen")

        val row = store.mediaOutboxPending().single()
        assertEquals(ids, listOf(row.localID))
        assertEquals("listen", row.caption)
        assertEquals(3L, row.size)
        assertNull("not uploaded yet", row.blobRef)
        assertEquals(0, row.attempts)
        assertFalse("the file is the queue's now", note.file.exists())
        assertTrue(File(queueDir, row.file).exists())
        assertTrue(uploader.uploaded.isEmpty())
        assertEquals("the app is told, so it can ask to be woken when there is a network", 1, announced)
    }

    @Test
    fun connectUploadsThenSendsOnceWithTheRowsIDAndTheJournalRowConfirmsIt() = runBlocking {
        val store = seededStore()
        val uploader = Uploader()
        val socket = FakeWebSocketConnection()
        socket.serve(helloOK(0))
        val engine = makeEngine(store, FakeConnector(listOf(socket)), uploader)
        val id = engine.sendMedia("c1", listOf(voiceNote()), caption = "hi").single()
        val fileName = store.mediaOutboxRow(id)!!.file

        engine.beginSync()
        engine.waitUntilReady()
        waitUntil { sentSendOps(socket).isNotEmpty() }

        val op = sentSendOps(socket).single()
        assertEquals(id, op.stringOrNull("local_id"))
        assertEquals("file", op.stringOrNull("type"))
        assertEquals("blob-$fileName", op.stringOrNull("blob_ref"))
        assertEquals("hi", op.objectOrNull("payload")?.stringOrNull("caption"))
        // Kept until the journal's own row says it landed.
        assertEquals(1, store.mediaOutboxRow(id)?.attempts)
        socket.serve(ownMediaLine(1, blobRef = "blob-$fileName"))
        waitUntil { store.mediaOutboxRow(id) == null }
        assertNull(store.mediaOutboxRow(id))
        waitUntil { !File(queueDir, fileName).exists() }
        assertFalse("the queue's copy goes with the row", File(queueDir, fileName).exists())
        assertEquals("one upload, one send", 1, uploader.uploaded.size)
        assertEquals(1, sentSendOps(socket).size)
        engine.endSync()
    }

    @Test
    fun aDroppedConnectionResendsTheSameIDAndTheSameUpload() = runBlocking {
        val store = seededStore()
        val uploader = Uploader()
        val first = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val second = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(first, second)), uploader)
        val id = engine.sendMedia("c1", listOf(voiceNote()), caption = null).single()

        engine.beginSync()
        engine.waitUntilReady()
        waitUntil { sentSendOps(first).isNotEmpty() }
        first.closeFromServer()
        waitUntil { sentSendOps(second).isNotEmpty() }

        assertEquals(id, sentSendOps(second).single().stringOrNull("local_id"))
        assertEquals(sentSendOps(first).single().stringOrNull("blob_ref"), sentSendOps(second).single().stringOrNull("blob_ref"))
        assertEquals("the bytes are uploaded once", 1, uploader.uploaded.size)
        engine.endSync()
    }

    @Test
    fun anUploadThatDoesNotGetThroughIsRetriedAndStaysWaiting() = runBlocking {
        val store = seededStore()
        var failuresLeft = 2
        val uploader = Uploader()
        uploader.answer = { file ->
            if (failuresLeft > 0) {
                failuresLeft -= 1
                throw JournalApiError.Transport("timeout")
            }
            "blob-${file.name}"
        }
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)), uploader)
        val id = engine.sendMedia("c1", listOf(voiceNote()), caption = null).single()

        engine.beginSync()
        engine.waitUntilReady()
        waitUntil { sentSendOps(socket).isNotEmpty() }

        assertEquals(3, uploader.uploaded.size)
        assertEquals(OutboxEntity.STATE_QUEUED, store.mediaOutboxRow(id)?.state)
        assertEquals(1, sentSendOps(socket).size)
        engine.endSync()
    }

    /// A caller cancelled while its attachments are being queued never
    /// leaves rows whose files were handed back: either the files are back
    /// with nothing queued, or the rows are stored with their files.
    @Test
    fun aCancelledSendNeverLeavesRowsWithoutTheirFiles() = runBlocking {
        val store = seededStore()
        val engine = makeEngine(store, FakeConnector(emptyList()), Uploader())
        repeat(20) {
            val note = voiceNote()
            val job = launch(Dispatchers.Default) { runCatching { engine.sendMedia("c1", listOf(note), caption = null) } }
            job.cancel()
            job.join()
            val rows = store.mediaOutboxPending()
            if (rows.isEmpty()) {
                assertTrue("nothing queued: the file is still the caller's", note.file.exists())
            } else {
                assertFalse(note.file.exists())
                assertTrue("queued: its file is in the queue", rows.all { File(queueDir, it.file).exists() })
                rows.forEach { engine.discardOutboxItem(it.localID) }
            }
        }
    }

    @Test
    fun aServerErrorOnUploadIsNotARefusal() {
        assertFalse(isRefusedUpload(JournalApiError.Http(500, "boom")))
        assertFalse(isRefusedUpload(JournalApiError.Http(408, "slow")))
        assertFalse(isRefusedUpload(JournalApiError.RateLimited))
        assertFalse(isRefusedUpload(JournalApiError.Transport("no route")))
        assertFalse("a locked account says nothing about the file", isRefusedUpload(JournalApiError.AccountLocked(AccountLock(null, false))))
        assertFalse(isRefusedUpload(java.io.IOException("reset")))
        assertTrue(isRefusedUpload(JournalApiError.Http(413, "too large")))
        assertTrue(isRefusedUpload(JournalApiError.Forbidden))
    }

    @Test
    fun aRefusedUploadFailsTheRowAndLetsLaterMessagesGo() = runBlocking {
        val store = seededStore()
        val uploader = Uploader()
        uploader.answer = { throw JournalApiError.Http(413, "That file is too large.") }
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)), uploader)
        val id = engine.sendMedia("c1", listOf(voiceNote()), caption = null, now = 100).single()
        store.outboxInsert("T1", "c1", "after the note", now = 200)

        engine.beginSync()
        engine.waitUntilReady()
        waitUntil { sentSendOps(socket).isNotEmpty() }

        val row = store.mediaOutboxRow(id)!!
        assertEquals(OutboxEntity.STATE_FAILED, row.state)
        assertEquals("That file is too large.", row.lastError)
        assertTrue("the file is kept for Retry", File(queueDir, row.file).exists())
        assertEquals("a failed row holds nothing back", listOf("T1"), sentSendOps(socket).map { it.stringOrNull("local_id") })
        assertEquals("not tried again by itself", 1, uploader.uploaded.size)
        engine.endSync()
    }

    @Test
    fun retryOfAFailedRowUploadsAndSendsIt() = runBlocking {
        val store = seededStore()
        val uploader = Uploader()
        var refuse = true
        uploader.answer = { file -> if (refuse) throw JournalApiError.Http(413, "too large") else "blob-${file.name}" }
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)), uploader)
        val id = engine.sendMedia("c1", listOf(voiceNote()), caption = null).single()
        engine.beginSync()
        engine.waitUntilReady()
        waitUntil { store.mediaOutboxRow(id)?.state == OutboxEntity.STATE_FAILED }

        refuse = false
        engine.retryOutboxItem(id)
        waitUntil { sentSendOps(socket).isNotEmpty() }

        assertEquals(id, sentSendOps(socket).single().stringOrNull("local_id"))
        assertEquals(OutboxEntity.STATE_QUEUED, store.mediaOutboxRow(id)?.state)
        engine.endSync()
    }

    @Test
    fun textQueuedAfterAnAttachmentWaitsForItInThatConversationOnly() = runBlocking {
        val store = seededStore()
        val gate = CompletableDeferred<Unit>()
        val uploader = Uploader()
        uploader.answer = { file -> gate.await(); "blob-${file.name}" }
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)), uploader)
        store.outboxInsert("before", "c1", "typed first", now = 50)
        val id = engine.sendMedia("c1", listOf(voiceNote()), caption = null, now = 100).single()
        store.outboxInsert("after", "c1", "typed after", now = 200)
        store.outboxInsert("elsewhere", "c2", "another chat", now = 300)

        engine.beginSync()
        engine.waitUntilReady()
        waitUntil { sentSendOps(socket).size >= 2 }
        delay(100)
        assertEquals(
            "the note is still uploading: what was typed after it in its chat waits, other chats don't",
            listOf("before", "elsewhere"), sentSendOps(socket).map { it.stringOrNull("local_id") },
        )

        gate.complete(Unit)
        waitUntil { sentSendOps(socket).size >= 4 }
        assertEquals(listOf("before", "elsewhere", id, "after"), sentSendOps(socket).map { it.stringOrNull("local_id") })
        engine.endSync()
    }

    /// One upload that never gets through (a file the network keeps cutting
    /// off) must not hold back the attachments of every other conversation.
    @Test
    fun anUploadThatKeepsFailingHoldsBackOnlyItsOwnConversation() = runBlocking {
        val store = seededStore()
        val uploader = Uploader()
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)), uploader)
        val stuck = engine.sendMedia("c1", listOf(voiceNote()), caption = null, now = 100).single()
        val behindIt = engine.sendMedia("c1", listOf(photo()), caption = null, now = 200).single()
        val elsewhere = engine.sendMedia("c2", listOf(voiceNote()), caption = null, now = 300).single()
        var stuckFile: String? = store.mediaOutboxRow(stuck)!!.file
        uploader.answer = { file -> if (file.name == stuckFile) throw java.io.IOException("reset") else "blob-${file.name}" }

        engine.beginSync()
        engine.waitUntilReady()
        waitUntil { sentSendOps(socket).isNotEmpty() }
        delay(100)
        assertEquals(listOf(elsewhere), sentSendOps(socket).map { it.stringOrNull("local_id") })
        assertEquals("still waiting", OutboxEntity.STATE_QUEUED, store.mediaOutboxRow(stuck)?.state)

        stuckFile = null
        waitUntil { sentSendOps(socket).size >= 3 }
        assertEquals(listOf(elsewhere, stuck, behindIt), sentSendOps(socket).map { it.stringOrNull("local_id") })
        engine.endSync()
    }

    /// With half the queue unreadable nothing is sent, and nothing else asks
    /// for another flush: the engine has to come back to it by itself.
    @Test
    fun aQueueThatCannotBeReadIsReadAgainAndSent() = runBlocking {
        val store = seededStore()
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)), Uploader())
        store.outboxInsert("T1", "c1", "typed offline", now = 100)
        val sql = db.openHelper.writableDatabase
        sql.execSQL("ALTER TABLE media_outbox RENAME TO media_outbox_away")

        engine.beginSync()
        engine.waitUntilReady()
        delay(100)
        assertTrue("half a queue is not sent", sentSendOps(socket).isEmpty())

        sql.execSQL("ALTER TABLE media_outbox_away RENAME TO media_outbox")
        waitUntil { sentSendOps(socket).isNotEmpty() }
        assertEquals(listOf("T1"), sentSendOps(socket).map { it.stringOrNull("local_id") })
        engine.endSync()
    }

    @Test
    fun severalAttachmentsAreOneBatchInOrderWithTheCaptionOnTheFirst() = runBlocking {
        val store = seededStore()
        val uploader = Uploader()
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)), uploader)
        val ids = engine.sendMedia("c1", listOf(voiceNote(), photo(), photo()), caption = "three things")

        engine.beginSync()
        engine.waitUntilReady()
        waitUntil { sentSendOps(socket).size >= 3 }

        val ops = sentSendOps(socket)
        assertEquals(ids, ops.map { it.stringOrNull("local_id") })
        assertEquals(listOf("file", "image", "image"), ops.map { it.stringOrNull("type") })
        val payloads = ops.map { it.objectOrNull("payload")!! }
        assertEquals(listOf("three things", null, null), payloads.map { it.stringOrNull("caption") })
        assertEquals(1, payloads.map { it.stringOrNull("batch_id") }.toSet().size)
        assertNotNull(payloads.first().stringOrNull("batch_id"))
        assertEquals(listOf(1L, 2L, 3L), payloads.map { it.longOrNull("batch_index") })
        assertEquals(listOf(3L, 3L, 3L), payloads.map { it.longOrNull("batch_total") })
        engine.endSync()
    }

    @Test
    fun aServerSendErrorFailsTheQueuedAttachment() = runBlocking {
        val store = seededStore()
        val uploader = Uploader()
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)), uploader)
        val id = engine.sendMedia("c1", listOf(voiceNote()), caption = null).single()
        engine.beginSync()
        engine.waitUntilReady()
        waitUntil { sentSendOps(socket).isNotEmpty() }

        socket.serve("""{"kind":"control","op":"error","code":"bad_request","ref":"send","detail":"files and images do not cross to another person"}""")
        waitUntil { store.mediaOutboxRow(id)?.state == OutboxEntity.STATE_FAILED }

        val row = store.mediaOutboxRow(id)!!
        assertEquals(OutboxEntity.STATE_FAILED, row.state)
        assertEquals("files and images do not cross to another person", row.lastError)
        engine.endSync()
    }

    @Test
    fun discardRemovesTheRowAndItsFile() = runBlocking {
        val store = seededStore()
        val engine = makeEngine(store, FakeConnector(emptyList()), Uploader())
        val id = engine.sendMedia("c1", listOf(voiceNote()), caption = null).single()
        val name = store.mediaOutboxRow(id)!!.file

        engine.discardOutboxItem(id)

        assertNull(store.mediaOutboxRow(id))
        assertFalse(File(queueDir, name).exists())
    }

    @Test
    fun aQueuedAttachmentCountsAsPendingAndSurvivesAMirrorWipeButNotSignOut() = runBlocking {
        val store = seededStore()
        val engine = makeEngine(store, FakeConnector(emptyList()), Uploader())
        val id = engine.sendMedia("c1", listOf(voiceNote()), caption = null).single()
        val name = store.mediaOutboxRow(id)!!.file
        assertTrue(engine.hasPendingOutbox())

        store.wipe()
        assertNotNull("a rebuilt mirror keeps what is waiting to be sent", store.mediaOutboxRow(id))
        assertTrue(File(queueDir, name).exists())

        store.wipeOutbox()
        assertNull(store.mediaOutboxRow(id))
        assertFalse(File(queueDir, name).exists())
    }

    @Test
    fun theSweepRemovesOnlyFilesNoRowNames() = runBlocking {
        val store = seededStore()
        val engine = makeEngine(store, FakeConnector(emptyList()), Uploader())
        val id = engine.sendMedia("c1", listOf(voiceNote()), caption = null).single()
        val kept = File(queueDir, store.mediaOutboxRow(id)!!.file)
        val orphan = File(queueDir, "left-by-a-crash.m4a").apply { writeBytes(byteArrayOf(1)) }

        engine.sweepMediaOutboxFiles()

        assertTrue(kept.exists())
        assertFalse(orphan.exists())
    }

    /// The app was stopped after the file was copied in and before its row was
    /// written: nothing was queued, and the reply it came from keeps it.
    @Test
    fun aFileCopiedInWithoutItsRowIsStillTheRepliesAtTheNextLaunch() = runBlocking {
        val files = MediaOutboxFiles(queueDir)
        val note = voiceNote()
        val name = files.copyIn(note.file, "L1")
        assertTrue(files.hasUnsettledHandovers)

        makeEngine(seededStore(), FakeConnector(emptyList()), Uploader()).sweepMediaOutboxFiles()

        assertEquals(listOf<Byte>(1, 2, 3), note.file.readBytes().toList())
        assertFalse("the queue's copy is of no use", File(queueDir, name).exists())
        assertFalse(files.hasUnsettledHandovers)
    }

    /// Stopped just after the row was written: the message is queued, so the
    /// original goes and its reply is not offered again.
    @Test
    fun anOriginalLeftBehindByAQueuedMessageGoesAtTheNextLaunch() = runBlocking {
        val store = seededStore()
        val engine = makeEngine(store, FakeConnector(emptyList()), Uploader())
        val note = voiceNote()
        val id = engine.sendMedia("c1", listOf(note), caption = null).single()
        assertFalse("nothing is left to settle", MediaOutboxFiles(queueDir).hasUnsettledHandovers)
        val name = store.mediaOutboxRow(id)!!.file
        note.file.writeBytes(byteArrayOf(1, 2, 3))
        File(queueDir, "handovers/$name").apply { parentFile!!.mkdirs() }.writeText(note.file.absolutePath)

        engine.sweepMediaOutboxFiles()

        assertTrue(File(queueDir, name).exists())
        assertFalse(note.file.exists())
        assertFalse(MediaOutboxFiles(queueDir).hasUnsettledHandovers)
    }

    /// An original that can't be deleted yet is tried again, not forgotten.
    @Test
    fun anOriginalThatCannotBeDeletedYetGoesAtALaterLaunch() {
        val files = MediaOutboxFiles(queueDir)
        // A folder with something in it stands in for a file that won't go.
        val original = File(sourceDir, "stuck.jpg").apply { mkdirs() }
        val inside = File(original, "x").apply { writeText("x") }
        val name = "L1.jpg"
        files.file(name).writeText("copy")
        File(queueDir, "handovers/$name").apply { parentFile!!.mkdirs() }.writeText(original.absolutePath)

        files.settle(setOf(name))
        assertTrue(files.hasUnsettledHandovers)

        inside.delete()
        files.settle(setOf(name))
        assertFalse(original.exists())
        assertFalse(files.hasUnsettledHandovers)
        assertTrue(files.file(name).exists())
    }

    /// The row can't be written: the caller still has its file, and the queue
    /// keeps nothing.
    @Test
    fun aMessageWhoseRowCannotBeWrittenLeavesTheFileWithTheCaller() = runBlocking {
        val store = seededStore()
        val engine = makeEngine(store, FakeConnector(emptyList()), Uploader())
        val note = voiceNote()
        db.openHelper.writableDatabase.execSQL("ALTER TABLE media_outbox RENAME TO media_outbox_away")

        assertTrue(runCatching { engine.sendMedia("c1", listOf(note), caption = "x") }.isFailure)

        assertEquals(listOf<Byte>(1, 2, 3), note.file.readBytes().toList())
        assertTrue(queueDir.walkTopDown().none { it.isFile })
    }

    /// History confirms the send, and then the same transaction fails: the
    /// row comes back, so its file (the waiting bubble's picture) must too.
    @Test
    fun aHistoryWriteThatFailsKeepsTheQueuedAttachmentAndItsFile() = runBlocking {
        val store = seededStore()
        val engine = makeEngine(store, FakeConnector(emptyList()), Uploader())
        val id = engine.sendMedia("c1", listOf(photo()), caption = null, now = 5_000).single()
        store.mediaOutboxSetBlobRef(id, "b1")
        store.mediaOutboxMarkAttempt(id)
        val file = File(queueDir, store.mediaOutboxRow(id)!!.file)
        val landed = JournalEvent.fromFrame(parseJsonObjectOrNull(
            """{"kind":"journal","seq":7,"convo_id":"c1","ts":6000,"sender":"user:alice","type":"image","payload":{"blob_ref":"b1","name":"n","size":2}}"""
        )!!)!!
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER disk_full BEFORE INSERT ON meta WHEN NEW.`key` LIKE 'synced_seq:%' BEGIN SELECT RAISE(ABORT, 'disk full'); END")

        assertTrue(runCatching { store.insertConversationTail(listOf(landed), "c1", reachesSyncedSeq = true) }.isFailure)
        assertNotNull(store.mediaOutboxRow(id))
        assertTrue(file.exists())

        sql.execSQL("DROP TRIGGER disk_full")
        store.insertConversationTail(listOf(landed), "c1", reachesSyncedSeq = true)
        assertNull(store.mediaOutboxRow(id))
        assertFalse(file.exists())
    }

    @Test
    fun aFileThatCannotBeStoredIsLeftWhereItWas() = runBlocking {
        val store = seededStore()
        val engine = makeEngine(store, FakeConnector(emptyList()), Uploader())
        val good = voiceNote()
        val missing = QueuedMediaAttachment(File(sourceDir, "gone.jpg"), isImage = true, name = "gone.jpg", contentType = "image/jpeg")

        val failure = runCatching { engine.sendMedia("c1", listOf(good, missing), caption = "x") }

        assertTrue(failure.isFailure)
        assertTrue("the first file is still there for the composer to keep", good.file.exists())
        assertTrue(store.mediaOutboxPending().isEmpty())
    }

    @Test
    fun anOldRowWithTheSameUploadDoesNotConfirmANewerSendThroughHistory() = runBlocking {
        val store = seededStore()
        val engine = makeEngine(store, FakeConnector(emptyList()), Uploader())
        val id = engine.sendMedia("c1", listOf(voiceNote()), caption = null, now = 5_000).single()
        store.mediaOutboxSetBlobRef(id, "b1")
        store.mediaOutboxMarkAttempt(id)
        val old = JournalEvent.fromFrame(parseJsonObjectOrNull(
            """{"kind":"journal","seq":7,"convo_id":"c1","ts":1000,"sender":"user:alice","type":"file","payload":{"blob_ref":"b1","name":"n","size":3}}"""
        )!!)!!

        store.insertHistory(listOf(old))
        assertNotNull("journaled before this send was made", store.mediaOutboxRow(id))

        val later = old.copy(seq = 8, ts = java.time.Instant.ofEpochMilli(6_000))
        store.insertHistory(listOf(later))
        assertNull(store.mediaOutboxRow(id))
    }
}
