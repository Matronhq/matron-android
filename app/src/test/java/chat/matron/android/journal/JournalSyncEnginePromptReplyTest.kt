package chat.matron.android.journal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import chat.matron.android.journal.db.MatronDatabase
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import kotlinx.coroutines.CompletableDeferred
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/// Answers to prompts are kept from the tap until the journal's own row for
/// them is seen: an answer given offline, or written to a connection that
/// died before carrying it, still arrives, and one the journal already has
/// is not sent a second time.
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class JournalSyncEnginePromptReplyTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun helloOK(head: Long) = """{"kind":"control","op":"hello_ok","seq":$head}"""

    private fun ownReplyLine(seq: Long, target: Long, choice: String?, text: String? = null) =
        """{"kind":"journal","seq":$seq,"convo_id":"c1","ts":${seq * 1000},"sender":"user:alice","type":"prompt_reply","payload":{"target_seq":$target,"choice":${choice?.let { "\"$it\"" }},"text":${text?.let { "\"$it\"" }}}}"""

    private suspend fun seededStore(): JournalStore {
        val store = JournalStore(MatronDatabase.inMemory(context), ownSender = "user:alice")
        store.applyColdSnapshot(listOf(ConvoSummaryDTO("c1", "", "running", 0, "", 0)), headSeq = 0)
        return store
    }

    private fun makeEngine(
        store: JournalStore,
        connector: WebSocketConnecting,
        queue: PromptReplyQueue = PromptReplyQueue(),
        pages: ConversationPageSource? = null,
    ) = JournalSyncEngine(
        api = FakeSnapshotSource(), store = store, connector = connector, token = "t",
        ownSender = "user:alice", search = null, backoffBaseSeconds = 0.01, pages = pages,
        promptReplies = queue,
    )

    private fun replyOps(socket: FakeWebSocketConnection) =
        socket.sent.mapNotNull { parseJsonObjectOrNull(it) }.filter { it.stringOrNull("op") == "prompt_reply" }

    private suspend fun waitUntil(timeoutMs: Long = 10_000, cond: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < deadline) delay(10)
    }

    @Test
    fun anAnswerGivenOfflineIsKeptAndSentOnConnect() = runBlocking {
        val store = seededStore()
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)))

        // No connection yet: stored, not thrown.
        engine.sendPromptReply("c1", targetSeq = 7, choice = "yes", text = null)
        assertEquals(1, engine.promptReplies.pending().size)
        assertEquals(0, engine.promptReplies.pending().single().attempts)

        engine.beginSync()
        engine.waitUntilReady()
        waitUntil { replyOps(socket).isNotEmpty() }

        val op = replyOps(socket).single()
        assertEquals(7L, op.longOrNull("target_seq"))
        assertEquals("yes", op.stringOrNull("choice"))
        assertEquals("kept until the journal confirms it", 1, engine.promptReplies.pending().size)

        socket.serve(ownReplyLine(1, target = 7, choice = "yes"))
        waitUntil { engine.promptReplies.pending().isEmpty() }
        assertTrue(engine.promptReplies.pending().isEmpty())
        engine.endSync()
    }

    @Test
    fun anAnswerSurvivesARestartOfTheApp() {
        val file = File.createTempFile("prompt-replies", ".json").also { it.delete() }
        try {
            PromptReplyQueue(file).add("c1", 7, "yes", null, now = 1)
            val reopened = PromptReplyQueue(file)
            assertEquals(listOf(7L), reopened.pending().map { it.targetSeq })
            reopened.clear()
            assertTrue(PromptReplyQueue(file).pending().isEmpty())
        } finally {
            file.delete()
        }
    }

    @Test
    fun anAnswerTheDeadConnectionNeverCarriedIsSentAgain() = runBlocking {
        val store = seededStore()
        val first = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val second = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(first, second)))
        engine.beginSync()
        engine.waitUntilReady()
        engine.sendPromptReply("c1", 7, "yes", null)
        waitUntil { replyOps(first).isNotEmpty() }

        // No row comes back; the socket dies. The journal never had it.
        first.closeFromServer()
        waitUntil { replyOps(second).isNotEmpty() }

        assertEquals(1, replyOps(second).size)
        assertEquals("the same queued answer", 1, engine.promptReplies.pending().size)
        assertEquals(2, engine.promptReplies.pending().single().attempts)
        engine.endSync()
    }

    /// One id for the answer's whole life: the queued row's, sent as
    /// `local_id` on the first write and on the re-send over a new socket.
    @Test
    fun everyAttemptCarriesTheAnswersOwnId() = runBlocking {
        val store = seededStore()
        val first = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val second = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(first, second)))
        engine.beginSync()
        engine.waitUntilReady()
        val id = engine.sendPromptReply("c1", 7, "yes", null)
        waitUntil { replyOps(first).isNotEmpty() }
        first.closeFromServer()
        waitUntil { replyOps(second).isNotEmpty() }

        assertEquals(id, replyOps(first).single().stringOrNull("local_id"))
        assertEquals("the same id again", id, replyOps(second).single().stringOrNull("local_id"))
        assertTrue(id.length in 1..128)
        engine.endSync()
    }

    @Test
    fun aRetriedAnswerKeepsItsId() = runBlocking {
        val store = seededStore()
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)))
        engine.beginSync()
        engine.waitUntilReady()
        val id = engine.sendPromptReply("c1", 7, "yes", null)
        waitUntil { replyOps(socket).size == 1 }
        socket.serve("""{"kind":"control","op":"error","code":"forbidden","ref":"prompt_reply","detail":"not now"}""")
        waitUntil { engine.promptReplies.entry(id)?.isRefused == true }

        engine.retryPromptReply(id)
        waitUntil { replyOps(socket).size == 2 }

        assertEquals(listOf(id, id), replyOps(socket).map { it.stringOrNull("local_id") })
        assertEquals("still the one queued answer", listOf(id), engine.promptReplies.pending().map { it.id })
        engine.endSync()
    }

    /// A directly sent answer (a queued message's Edit, Save or Cancel) is
    /// written once and carries an id too.
    @Test
    fun aDirectlySentAnswerCarriesAnId() = runBlocking {
        val store = seededStore()
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)))
        engine.beginSync()
        engine.waitUntilReady()
        engine.sendOp(ClientOp.PromptReply("c1", 9, choice = "edit", text = null))
        engine.sendOp(ClientOp.PromptReply("c1", 9, choice = "save", text = "new words"))
        engine.sendOp(ClientOp.PromptReply("c1", 9, choice = "cancel", text = null, localID = "given"))

        val ids = replyOps(socket).map { it.stringOrNull("local_id") }
        assertEquals(3, ids.size)
        assertTrue(ids.all { it != null && it.length in 1..128 })
        assertTrue("each its own", ids.toSet().size == 3)
        assertEquals("one the caller gave is kept", "given", ids.last())
        engine.endSync()
    }

    @Test
    fun anAnswerTheReplayBringsBackIsNotSentAgain() = runBlocking {
        val store = seededStore()
        val first = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        // The journal did get it: the reconnect's replay carries its row.
        val second = FakeWebSocketConnection().apply {
            serve(helloOK(1))
            serve(ownReplyLine(1, target = 7, choice = "yes"))
        }
        val engine = makeEngine(store, FakeConnector(listOf(first, second)))
        engine.beginSync()
        engine.waitUntilReady()
        engine.sendPromptReply("c1", 7, "yes", null)
        waitUntil { replyOps(first).isNotEmpty() }

        first.closeFromServer()
        waitUntil { engine.promptReplies.pending().isEmpty() }
        delay(100)

        assertTrue(engine.promptReplies.pending().isEmpty())
        assertTrue("answered once", replyOps(second).isEmpty())
        engine.endSync()
    }

    @Test
    fun anAnswerTheJournalAlreadyHoldsIsDroppedNotSentAgain() = runBlocking {
        val store = seededStore()
        val first = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val second = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        // The socket does not carry this conversation; the journal's newest
        // page shows the answer landed.
        val landed = JournalEvent.fromFrame(parseJsonObjectOrNull(ownReplyLine(9, target = 7, choice = "yes"))!!)!!
        var asked = 0
        val pages = ConversationPageSource { _, _, _ -> asked += 1; listOf(landed) }
        val engine = makeEngine(store, FakeConnector(listOf(first, second)), pages = pages)
        engine.beginSync()
        engine.waitUntilReady()
        engine.sendPromptReply("c1", 7, "yes", null)
        waitUntil { replyOps(first).isNotEmpty() }
        assertEquals("a first send asks nothing", 0, asked)

        first.closeFromServer()
        waitUntil { engine.promptReplies.pending().isEmpty() }

        assertTrue(engine.promptReplies.pending().isEmpty())
        assertTrue(replyOps(second).isEmpty())
        engine.endSync()
    }

    /// The journal is being asked about a written answer when the replay
    /// brings that answer's own row. The (older) page says it is not there;
    /// the answer is already confirmed and must not go out a second time.
    @Test
    fun anAnswerConfirmedWhileTheJournalIsBeingAskedIsNotSentAgain() = runBlocking {
        val store = seededStore()
        val first = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val second = FakeWebSocketConnection().apply { serve(helloOK(1)) }
        val asking = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val pages = ConversationPageSource { _, _, _ -> asking.complete(Unit); answer.await(); emptyList() }
        val engine = makeEngine(store, FakeConnector(listOf(first, second)), pages = pages)
        engine.beginSync()
        engine.waitUntilReady()
        engine.sendPromptReply("c1", 7, "yes", null)
        waitUntil { replyOps(first).isNotEmpty() }

        first.closeFromServer()
        asking.await()
        second.serve(ownReplyLine(1, target = 7, choice = "yes"))
        waitUntil { engine.promptReplies.pending().isEmpty() }
        answer.complete(Unit)
        delay(150)

        assertTrue("answered once", replyOps(second).isEmpty())
        engine.endSync()
    }

    /// A queued message's Edit / Save / Cancel is sent directly, in the
    /// same refusal namespace. Its refusal is its own, never the queued
    /// answer's written before it.
    @Test
    fun aRefusedDirectAnswerIsNotChargedToAQueuedOne() = runBlocking {
        val store = seededStore()
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)))
        engine.beginSync()
        engine.waitUntilReady()
        val id = engine.sendPromptReply("c1", 7, "yes", null)
        waitUntil { replyOps(socket).size == 1 }
        engine.sendOp(ClientOp.PromptReply("c1", 9, choice = "edit", text = null))
        // The queued answer's row arrives; then the journal refuses the edit.
        socket.serve(ownReplyLine(1, target = 7, choice = "yes"))
        waitUntil { engine.promptReplies.entry(id) == null }
        val later = engine.sendPromptReply("c1", 11, "no", null)
        waitUntil { replyOps(socket).size == 3 }
        socket.serve("""{"kind":"control","op":"error","code":"forbidden","ref":"prompt_reply","detail":"too late to edit"}""")
        delay(150)

        assertNull("the answer written after the edit is not the one refused", engine.promptReplies.entry(later)?.refusedReason)
        engine.endSync()
    }

    @Test
    fun anAnswerWhoseWriteFailedStillReadsAsWaiting() {
        val queue = PromptReplyQueue()
        val entry = queue.add("c1", 7, "yes", null, now = 1)
        assertFalse(queue.entry(entry.id)!!.isWritten)
        queue.markAttempt(entry.id)
        assertTrue("written: reads as answered", queue.entry(entry.id)!!.isWritten)
        queue.markWriteFailed(entry.id)
        assertFalse("the write did not go: still waiting", queue.entry(entry.id)!!.isWritten)
        assertEquals("but it is still checked before any re-send", 1, queue.entry(entry.id)!!.attempts)
        queue.markAttempt(entry.id)
        assertTrue(queue.entry(entry.id)!!.isWritten)
    }

    @Test
    fun whenTheJournalCannotBeAskedAWrittenAnswerWaitsRatherThanRiskATwin() = runBlocking {
        val store = seededStore()
        val first = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val second = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val pages = ConversationPageSource { _, _, _ -> throw JournalApiError.Transport("timeout") }
        val engine = makeEngine(store, FakeConnector(listOf(first, second)), pages = pages)
        engine.beginSync()
        engine.waitUntilReady()
        engine.sendPromptReply("c1", 7, "yes", null)
        waitUntil { replyOps(first).isNotEmpty() }

        first.closeFromServer()
        waitUntil { first.isClosed && engine.stateStream.value is chat.matron.android.models.SyncConnectionState.Running }
        delay(150)

        assertTrue(replyOps(second).isEmpty())
        assertEquals("still queued", 1, engine.promptReplies.pending().size)
        engine.endSync()
    }

    @Test
    fun aDifferentAnswerToTheSamePromptDoesNotConfirmThisOne() = runBlocking {
        val store = seededStore()
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)))
        engine.beginSync()
        engine.waitUntilReady()
        engine.sendPromptReply("c1", 7, "yes", null)
        waitUntil { replyOps(socket).isNotEmpty() }

        socket.serve(ownReplyLine(1, target = 7, choice = "no"))
        waitUntil { store.events("c1").size == 1 }

        assertEquals(1, engine.promptReplies.pending().size)
        engine.endSync()
    }

    @Test
    fun aRefusedAnswerStopsAndSaysWhy() = runBlocking {
        val store = seededStore()
        val socket = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val engine = makeEngine(store, FakeConnector(listOf(socket)))
        engine.beginSync()
        engine.waitUntilReady()
        val id = engine.sendPromptReply("c1", 7, "yes", null)
        waitUntil { replyOps(socket).isNotEmpty() }

        socket.serve("""{"kind":"control","op":"error","code":"forbidden","ref":"prompt_reply","detail":"sub-chat is read-only"}""")
        waitUntil { engine.promptReplies.entry(id)?.isRefused == true }

        assertEquals("sub-chat is read-only", engine.promptReplies.entry(id)?.refusedReason)
        assertTrue("not sent again by itself", engine.promptReplies.pending().isEmpty())
        engine.discardPromptReply(id)
        assertNull(engine.promptReplies.entry(id))
        engine.endSync()
    }

    // MARK: Reconnect now

    @Test
    fun reconnectNowMidBackoffRetriesAtOnce() = runBlocking {
        val connector = FakeConnector(emptyList())
        connector.connectError = JournalConnectionError.SocketClosed
        val store = seededStore()
        val engine = JournalSyncEngine(
            api = FakeSnapshotSource(), store = store, connector = connector, token = "t",
            ownSender = "user:alice", backoffBaseSeconds = 30.0,
        )
        engine.beginSync()
        waitUntil { connector.connectCount >= 1 }
        delay(50) // settled into its backoff sleep
        val before = connector.connectCount

        engine.reconnectNow(networkChanged = false)

        waitUntil(timeoutMs = 1_000) { connector.connectCount > before }
        assertTrue("an immediate retry, not the rest of the backoff", connector.connectCount > before)
        engine.endSync()
    }

    @Test
    fun aNetworkChangeDuringTheHandshakeGivesThatAttemptUp() = runBlocking {
        // The first socket never answers the hello: left alone, the attempt
        // would sit there until the handshake times out.
        val stuck = FakeWebSocketConnection()
        val second = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val connector = FakeConnector(listOf(stuck, second))
        val engine = JournalSyncEngine(
            api = FakeSnapshotSource(), store = seededStore(), connector = connector, token = "t",
            ownSender = "user:alice", backoffBaseSeconds = 30.0,
        )
        engine.beginSync()
        waitUntil { stuck.sent.isNotEmpty() }

        engine.reconnectNow(networkChanged = false)
        delay(100)
        assertEquals("coming to the front alone leaves a handshake be", 1, connector.connectCount)

        engine.reconnectNow(networkChanged = true)
        waitUntil(timeoutMs = 2_000) { second.sent.isNotEmpty() }
        assertEquals(2, connector.connectCount)
        assertTrue("the abandoned socket is closed", runCatching { stuck.sendText("x") }.isFailure)
        engine.endSync()
    }

    @Test
    fun reconnectNowLeavesAHealthyConnectionAloneUnlessTheNetworkChanged() = runBlocking {
        val first = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val second = FakeWebSocketConnection().apply { serve(helloOK(0)) }
        val connector = FakeConnector(listOf(first, second))
        val engine = makeEngine(seededStore(), connector)
        engine.beginSync()
        engine.waitUntilReady()

        // The app came to the front: nothing to do.
        engine.reconnectNow(networkChanged = false)
        delay(100)
        assertFalse(first.isClosed)
        assertEquals(1, connector.connectCount)

        // The default network was replaced: the socket is on the old one.
        engine.reconnectNow(networkChanged = true)
        waitUntil { connector.connectCount == 2 }
        assertTrue(first.isClosed)
        assertEquals(2, connector.connectCount)
        engine.endSync()
    }
}
