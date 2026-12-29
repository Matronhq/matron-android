package chat.matron.android.viewmodels

import chat.matron.android.chat.FakeTimelineService
import chat.matron.android.chat.TimelineService
import chat.matron.android.journal.QueuedMediaAttachment
import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/// The composer over a timeline that queues attachments: the message leaves
/// the composer as soon as it is stored, with nothing waiting on an upload.
class ComposerMediaQueueTest {
    @Before
    fun setUp() {
        ComposerDraftMemory.resetForTesting()
    }

    /// Stores what it is given by moving the files into [queueDirectory],
    /// as the real queue does.
    private class QueueingTimeline(
        val queueDirectory: File,
        private val plain: FakeTimelineService = FakeTimelineService(),
    ) : TimelineService by plain {
        data class Queued(val attachments: List<QueuedMediaAttachment>, val caption: String?)
        val queued = mutableListOf<Queued>()
        var nextError: Throwable? = null
        var gate: CompletableDeferred<Unit>? = null
        /// Holds the composer between the queue's write and hearing of it.
        var afterStoring: CompletableDeferred<Unit>? = null
        val directSends: Int get() = plain.sentFiles.size + plain.sentImages.size

        override val queuesMedia: Boolean get() = true

        override suspend fun queueMedia(attachments: List<QueuedMediaAttachment>, caption: String?) {
            gate?.await()
            nextError?.let { nextError = null; throw it }
            attachments.forEachIndexed { index, attachment ->
                check(attachment.file.renameTo(File(queueDirectory, "$index-${queued.size}-${attachment.file.name}")))
            }
            queued += Queued(attachments, caption)
            afterStoring?.await()
        }
    }

    private val root: File = Files.createTempDirectory("composer-queue").toFile()
    private val store = UnsentReplyStore(File(root, "boxes"), File(root, "staging"))
    private val timeline = QueueingTimeline(File(root, "queue").apply { mkdirs() })

    private fun makeVM(store: UnsentReplyStore = this.store) = ComposerViewModel(
        "c1", timeline, emptyList(), RecentStartFolders(InMemoryKeyValueStore()),
        store.stagingDirectory, unsentReplies = store,
    )

    /// What the next launch reads from disk at this point.
    private fun relaunchedStore() =
        UnsentReplyStore(store.directory, store.stagingDirectory).apply { sweepOrphans() }

    private fun tempFile(name: String): File =
        File(Files.createTempDirectory("attach").toFile(), name).apply { writeText("bytes") }

    @Test
    fun sendQueuesTheAttachmentsWithTheCaptionAndClearsTheComposer() = runBlocking {
        val vm = makeVM()
        vm.attachFiles(listOf(tempFile("a.jpg"), tempFile("notes.txt")))
        vm.input = "two things"

        vm.send()

        val sent = timeline.queued.single()
        assertEquals("two things", sent.caption)
        assertEquals(listOf("a.jpg", "notes.txt"), sent.attachments.map { it.name })
        assertEquals(listOf(true, false), sent.attachments.map { it.isImage })
        assertEquals("", vm.input)
        assertTrue(vm.stagedAttachments.value.isEmpty())
        assertFalse(vm.isSending.value)
        assertNull(vm.uploadProgress.value)
        assertNull(vm.sendError.value)
        assertEquals("nothing is uploaded while the composer waits", 0, timeline.directSends)
        assertTrue("the saved reply is empty once the queue has it", store.reply(UnsentReplyStore.Place.Conversation("c1")).isEmpty)
    }

    @Test
    fun aVoiceNoteIsQueuedWithTheTextAndTrayAsOneMessage() = runBlocking {
        val vm = makeVM()
        vm.attachFiles(listOf(tempFile("a.jpg")))
        vm.input = "listen to this"
        val recording = tempFile("rec-1.m4a")

        vm.sendVoiceNote(recording, 3.seconds)

        val sent = timeline.queued.single()
        assertEquals("listen to this", sent.caption)
        assertEquals(listOf("voice-note.m4a", "a.jpg"), sent.attachments.map { it.name })
        assertEquals("audio/mp4", sent.attachments.first().contentType)
        assertEquals("", vm.input)
        assertTrue(vm.stagedAttachments.value.isEmpty())
    }

    /// The send is called off while the queue is storing the message. The
    /// message is in the queue, so it must not also come back in the box.
    @Test
    fun aSendCancelledWhileItIsBeingStoredIsQueuedOnceAndNotPutBack() = runBlocking {
        val vm = makeVM()
        vm.attachFiles(listOf(tempFile("a.jpg")))
        vm.input = "caption"
        val gate = CompletableDeferred<Unit>()
        timeline.gate = gate

        val sending = launch(Dispatchers.Default) { runCatching { vm.send() } }
        delay(100) // inside the queue's store
        sending.cancel()
        gate.complete(Unit)
        sending.join()

        assertEquals("stored once", 1, timeline.queued.size)
        assertEquals("caption", timeline.queued.single().caption)
        assertEquals("not put back beside the queued copy", "", vm.input)
        assertTrue(vm.stagedAttachments.value.isEmpty())
        assertFalse(vm.isSending.value)
    }

    @Test
    fun aMessageThatCannotBeStoredGoesBackInTheComposer() = runBlocking {
        val vm = makeVM()
        vm.attachFiles(listOf(tempFile("a.jpg")))
        vm.input = "caption"
        timeline.nextError = java.io.IOException("No space left on device")

        vm.send()

        assertEquals("caption", vm.input)
        assertEquals(listOf("a.jpg"), vm.stagedAttachments.value.map { it.filename })
        assertTrue(vm.stagedAttachments.value.single().file.exists())
        assertEquals("No space left on device", vm.sendError.value)
        val saved = store.reply(UnsentReplyStore.Place.Conversation("c1"))
        assertEquals("caption", saved.text)
        assertEquals(1, saved.attachments.size)
    }

    /// Stopping the app between the tap and the queue's write must lose
    /// nothing: until the queue has the message, its text and files are kept
    /// on disk, and the next launch puts them back in the composer.
    @Test
    fun aMessageTheQueueNeverTookIsBackInTheComposerAfterARelaunch() = runBlocking {
        val vm = makeVM()
        vm.attachFiles(listOf(tempFile("a.jpg")))
        vm.input = "caption"
        val staged = vm.stagedAttachments.value.single().file
        timeline.gate = CompletableDeferred()

        val sending = launch { vm.send() }
        while (!vm.isSending.value) yield()
        assertEquals("the composer is already clear", "", vm.input)

        vm.input = "typed since"
        val relaunched = relaunchedStore()
        val again = makeVM(relaunched)
        assertEquals("typed since\n\ncaption", again.input)
        assertEquals(listOf("a.jpg"), again.stagedAttachments.value.map { it.filename })
        assertTrue(staged.exists())
        // Once: it is the box's again, not a send still to be recovered.
        assertEquals("typed since\n\ncaption", makeVM(relaunchedStore()).input)

        timeline.gate!!.complete(Unit)
        sending.join()
        assertEquals("typed since", store.reply(UnsentReplyStore.Place.Conversation("c1")).text)
    }

    /// Stopped after the queue took the message and before the composer heard:
    /// it will be sent, so its words must not be offered for sending again.
    @Test
    fun aMessageTheQueueTookIsNotBackInTheComposerAfterARelaunch() = runBlocking {
        val vm = makeVM()
        vm.attachFiles(listOf(tempFile("a.jpg")))
        vm.input = "caption"
        timeline.afterStoring = CompletableDeferred()

        val sending = launch { vm.send() }
        while (timeline.queued.isEmpty()) yield()

        val again = makeVM(relaunchedStore())
        assertEquals("", again.input)
        assertTrue(again.stagedAttachments.value.isEmpty())

        timeline.afterStoring!!.complete(Unit)
        sending.join()
        assertTrue(store.reply(UnsentReplyStore.Place.Conversation("c1")).isEmpty)
    }

    /// The queue keeps its files outside the staging folder, so the launch
    /// sweep (staged files no reply box names) cannot delete a queued send.
    @Test
    fun theLaunchSweepLeavesQueuedFilesAlone() = runBlocking {
        val vm = makeVM()
        vm.attachFiles(listOf(tempFile("a.jpg")))
        vm.send()
        val queuedFiles = timeline.queueDirectory.listFiles()!!.toList()
        assertEquals(1, queuedFiles.size)

        UnsentReplyStore(store.directory, store.stagingDirectory).sweepOrphans()

        assertTrue(queuedFiles.single().exists())
    }
}
