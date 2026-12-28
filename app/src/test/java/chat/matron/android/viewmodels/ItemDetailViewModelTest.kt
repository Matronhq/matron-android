package chat.matron.android.viewmodels

import chat.matron.android.journal.ItemsSync
import chat.matron.android.journal.JournalApiError
import chat.matron.android.journal.MatronJson
import chat.matron.android.journal.db.ItemOutboxEntity
import chat.matron.android.models.AttachmentLimits
import chat.matron.android.models.ItemAuthor
import chat.matron.android.models.ItemAwaiting
import chat.matron.android.models.ItemKind
import chat.matron.android.models.ItemResolution
import chat.matron.android.models.ItemState
import chat.matron.android.models.TrackerComment
import chat.matron.android.models.TrackerItem
import chat.matron.android.models.TrackerLink
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import chat.matron.android.models.TrackerAttachment
import kotlinx.coroutines.launch

/// Ported from matron-apple's `ItemDetailViewModelTests`.
class ItemDetailViewModelTest {
    private open class Sync : FakeItemsSync() {
        /// When set, the next `refreshItem` suspends until [releaseRefresh].
        var holdRefresh = false
        private var gate: CompletableDeferred<Unit>? = null
        val isHeld: Boolean get() = gate != null
        fun releaseRefresh() { val g = gate; gate = null; g?.complete(Unit) }
        /// The order of the store writes a mutation makes: `apply` is the
        /// item the journal handed straight back, `refetch` the follow-up
        /// that brings the comment thread down.
        val log = mutableListOf<String>()
        override suspend fun refreshItem(id: String) {
            log += "refetch"
            if (holdRefresh) { holdRefresh = false; val g = CompletableDeferred<Unit>(); gate = g; g.await() }
            refetched += id
        }
        override suspend fun applyItem(item: TrackerItem) {
            log += "apply"
            super.applyItem(item)
        }
    }

    private class Api : FakeItemsApi() {
        val uploads = mutableListOf<String>()
        /// The byte count of every upload, in order.
        val uploadSizes = mutableListOf<Int>()
        /// Called as each upload starts, before the gate (index from 0).
        var onUploadStart: (Int) -> Unit = {}
        private var uploadStarts = 0
        val closes = mutableListOf<Pair<ItemResolution, String?>>()
        var reopens = 0
        var failUpload = false
        /// When set, every upload suspends until it completes; a
        /// completed-exceptionally gate fails the upload.
        var gate: CompletableDeferred<Unit>? = null
        val started = CompletableDeferred<Unit>()
        /// The file name of every upload sent from a file.
        val fileUploads = mutableListOf<String>()
        override suspend fun uploadMedia(file: File, contentType: String, progress: ((Double) -> Unit)?): String {
            fileUploads += file.name
            return super.uploadMedia(file, contentType, progress)
        }
        override suspend fun uploadMedia(data: ByteArray, contentType: String, progress: ((Double) -> Unit)?): String {
            onUploadStart(uploadStarts++)
            started.complete(Unit)
            gate?.await()
            uploadSizes += data.size
            if (failUpload) throw JournalApiError.Transport("upload failed")
            uploads += contentType
            return "blob-${uploads.size}"
        }
        override suspend fun closeItem(id: String, resolution: ItemResolution, comment: String?): TrackerItem {
            closes += resolution to comment
            return TrackerItem(id = id, num = 1, kind = ItemKind.TASK, state = ItemState.CLOSED, title = "", originConvoID = "c1")
        }
        override suspend fun reopenItem(id: String, comment: String?): TrackerItem {
            reopens += 1
            return TrackerItem(id = id, num = 1, kind = ItemKind.TASK, title = "", originConvoID = "c1")
        }
    }

    private val staging: File = Files.createTempDirectory("staging-").toFile()

    @Test
    fun commentLinksFollowLocalConversationsAndStopWithTheScreen() = runBlocking {
        val base = FakeItemsStore()
        val known = kotlinx.coroutines.flow.MutableStateFlow(setOf("c1"))
        val requested = mutableListOf<Set<String>>()
        val store = object : chat.matron.android.journal.ItemsStoreReading by base {
            override fun knownConversationIDsFlow(ids: Set<String>): kotlinx.coroutines.flow.Flow<Set<String>> {
                requested += ids
                return kotlinx.coroutines.flow.flow {
                    known.collect { emit(it.intersect(ids)) }
                }
            }
        }
        val first = TrackerComment("ic_1", "it_1", ItemAuthor.AGENT, body = "one", convoID = "c1", convoTitle = "Audit")
        val second = first.copy(id = "ic_2", convoID = "c2", convoTitle = "Runner")
        base.storedComments = listOf(first, second, first.copy(id = "ic_3", author = ItemAuthor.USER, convoID = "user-chat"))
        val vm = ItemDetailViewModel("it_1", store, Api(), Sync(), this, staging)
        try {
            vm.start()
            waitUntil { vm.loadedCommentCount.value == 3 && vm.openableCommentConvoIDs.value == setOf("c1") }
            assertEquals(setOf("c1", "c2"), requested.last())
            known.value = setOf("c1", "c2", "unrelated")
            waitUntil { vm.openableCommentConvoIDs.value == setOf("c1", "c2") }
            known.value = setOf("c2")
            waitUntil { vm.openableCommentConvoIDs.value == setOf("c2") }
            base.comments.emit(listOf(first))
            waitUntil { requested.last() == setOf("c1") && vm.openableCommentConvoIDs.value.isEmpty() }
            known.value = setOf("c1")
            waitUntil { vm.openableCommentConvoIDs.value == setOf("c1") }
            base.comments.emit(emptyList())
            waitUntil { vm.openableCommentConvoIDs.value.isEmpty() }
            vm.stop()
            waitUntil { known.subscriptionCount.value == 0 }
            base.storedComments = listOf(second)
            base.comments.emit(listOf(second))
            known.value = setOf("c2")
            vm.start()
            waitUntil { vm.openableCommentConvoIDs.value == setOf("c2") }
        } finally {
            vm.stop()
        }
    }
    private fun picked(name: String, bytes: ByteArray = byteArrayOf(1)): File =
        File(Files.createTempDirectory("picked-").toFile(), name).also { it.writeBytes(bytes) }
    private fun tempNote(bytes: ByteArray): File = Files.createTempFile("v-", ".m4a").toFile().also { it.writeBytes(bytes) }

    @Test
    fun loadedCommentCountIsSetFromTheStoreOnceTheOpeningRefetchCompletes() = runBlocking {
        val sync = Sync(); val store = FakeItemsStore()
        store.storedComments = listOf(TrackerComment("ic_1", "it_1", ItemAuthor.USER, body = "x"))
        val vm = ItemDetailViewModel("it_1", store, Api(), sync, this, staging)
        assertNull(vm.loadedCommentCount.value)
        vm.start()
        waitUntil { vm.loadedCommentCount.value != null }
        assertEquals(listOf("it_1"), sync.refetched)
        assertEquals("comments are read from the store before the count is set", listOf("ic_1"), vm.comments.value.map { it.id })
        assertEquals(1, vm.loadedCommentCount.value)
        vm.stop()
        vm.start()
        waitUntil { sync.refetched.size == 2 && vm.loadedCommentCount.value == 1 }
        vm.stop()
    }

    /// The comments subscription taken at `start()` may still hold a
    /// pre-refetch snapshot when the refetch completes; it is dropped and
    /// re-taken, so that snapshot can never overwrite the loaded thread.
    @Test
    fun staleSubscriptionIsReplacedOnceTheThreadIsLoaded() = runBlocking {
        val sync = Sync(); val store = FakeItemsStore()
        store.storedComments = listOf(
            TrackerComment("ic_1", "it_1", ItemAuthor.USER, body = "x"),
            TrackerComment("ic_2", "it_1", ItemAuthor.AGENT, body = "y"),
        )
        val vm = ItemDetailViewModel("it_1", store, Api(), sync, this, staging)
        sync.holdRefresh = true
        vm.start()
        waitUntil { store.commentsSubscriptions == 1 && sync.isHeld }
        sync.releaseRefresh()
        waitUntil { vm.loadedCommentCount.value == 2 }
        assertEquals("the opening subscription was dropped and re-taken", 2, store.commentsSubscriptions)
        assertEquals(listOf("ic_1", "ic_2"), vm.comments.value.map { it.id })
        store.comments.emit(store.storedComments + TrackerComment("ic_3", "it_1", ItemAuthor.USER, body = "z"))
        waitUntil { vm.comments.value.size == 3 }
        vm.stop()
    }

    @Test
    fun submitUploadsThenEnqueuesAndClearsDraft() = runBlocking {
        val api = Api(); val sync = Sync()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.draft = " use A "
        vm.attachFiles(listOf(picked("s.png")))
        vm.submitComment()
        assertEquals(listOf("image/png"), api.uploads)
        assertEquals("use A", sync.comments.first().second)
        assertEquals("blob-1", sync.comments.first().third.first().blobRef)
        assertEquals("s.png", sync.comments.first().third.first().name)
        assertEquals("", vm.draft)
        vm.submitComment()
        assertEquals("empty draft + empty tray is a no-op", 1, sync.comments.size)
    }

    /// Picking a photo/file stages it in the tray — nothing is uploaded or
    /// posted, and the draft is left alone, until the user sends.
    @Test
    fun attachFilesStagesIntoTheTrayWithoutPosting() = runBlocking {
        val api = Api(); val sync = Sync()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.draft = "still composing this"
        vm.attachFiles(listOf(picked("a.png"), picked("b.txt")))
        assertEquals(listOf("a.png", "b.txt"), vm.stagedAttachments.value.map { it.filename })
        assertEquals(listOf("image/png", "text/plain"), vm.stagedAttachments.value.map { it.mimeType })
        assertTrue(api.uploads.isEmpty())
        assertTrue(sync.comments.isEmpty())
        assertEquals("still composing this", vm.draft)
    }

    @Test
    fun removeAttachmentDropsItFromTheTrayAndDeletesTheCopy() = runBlocking {
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), Api(), Sync(), this, staging)
        vm.attachFiles(listOf(picked("a.png"), picked("b.txt")))
        val first = vm.stagedAttachments.value.first()
        vm.removeAttachment(first.id)
        assertEquals(listOf("b.txt"), vm.stagedAttachments.value.map { it.filename })
        assertFalse(first.file.exists())
    }

    /// The tray takes a file of exactly 100 MB and refuses one byte more,
    /// with the shared wording, before anything is copied. Sparse files keep
    /// the test cheap on disk.
    @Test
    fun aPickOver100MBIsRefusedAndExactly100MBIsStaged() = runBlocking {
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), Api(), Sync(), this, staging)
        val over = sparse("big.mov", AttachmentLimits.MAX_BYTES + 1)
        vm.attachFiles(listOf(over))
        assertTrue(vm.stagedAttachments.value.isEmpty())
        assertEquals("big.mov is larger than 100 MB and wasn't attached.", vm.error.value)

        vm.dismissError()
        vm.attachFiles(listOf(sparse("edge.mov", AttachmentLimits.MAX_BYTES)))
        assertEquals(listOf(AttachmentLimits.MAX_BYTES), vm.stagedAttachments.value.map { it.sizeBytes })
        assertNull(vm.error.value)
        vm.stagedAttachments.value.forEach { vm.removeAttachment(it.id) }
    }

    private fun sparse(name: String, length: Long): File =
        File(Files.createTempDirectory("picked-").toFile(), name).also {
            java.io.RandomAccessFile(it, "rw").use { raf -> raf.setLength(length) }
        }

    /// A send uploads each attachment from its staged file, not from bytes
    /// read into memory first.
    @Test
    fun sendUploadsStraightFromTheStagedFile() = runBlocking {
        val api = Api(); val sync = Sync()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.attachFiles(listOf(picked("a.png", byteArrayOf(1, 2, 3))))
        vm.submitComment()
        assertEquals(listOf("a.png"), api.fileUploads)
        assertEquals(3L, sync.comments.single().third.single().size)
    }

    @Test
    fun anUnreadablePickIsReportedAndStagesNothing() = runBlocking {
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), Api(), Sync(), this, staging)
        vm.attachFiles(listOf(File(staging, "missing.png")))
        assertTrue(vm.stagedAttachments.value.isEmpty())
        assertNotNull(vm.error.value)
    }

    /// Send posts the text and the whole tray as ONE comment, in tray order,
    /// then empties the tray and deletes the staged copies.
    @Test
    fun submitSendsTheDraftAndTheTrayAsOneComment() = runBlocking {
        val api = Api(); val sync = Sync()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.draft = "look at these"
        vm.attachFiles(listOf(picked("a.png"), picked("b.txt")))
        val staged = vm.stagedAttachments.value
        vm.submitComment()
        assertEquals(1, sync.comments.size)
        val (_, body, attachments) = sync.comments.single()
        assertEquals("look at these", body)
        assertEquals(listOf("a.png", "b.txt"), attachments.map { it.name })
        assertEquals(listOf("image/png", "text/plain"), attachments.map { it.mime })
        assertEquals(listOf(1L, 1L), attachments.map { it.size })
        assertTrue(vm.stagedAttachments.value.isEmpty())
        assertEquals("", vm.draft)
        assertTrue("sent copies are cleaned up", staged.none { it.file.exists() })
    }

    @Test
    fun submitWithOnlyATraySendsAnAttachmentOnlyComment() = runBlocking {
        val api = Api(); val sync = Sync()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.attachFiles(listOf(picked("a.png")))
        vm.submitComment()
        assertEquals("", sync.comments.single().second)
        assertEquals(listOf("a.png"), sync.comments.single().third.map { it.name })
    }

    @Test
    fun tapActionQueuesTheLabelAsAnAnswerToThatComment() = runBlocking {
        val sync = Sync(); val store = FakeItemsStore()
        val vm = ItemDetailViewModel("it_1", store, Api(), sync, this, staging)
        val asking = TrackerComment("ic_q", "it_1", ItemAuthor.AGENT, body = "Merge it?", actions = listOf("Merge", "Wait"))
        vm.start()
        store.item.emit(TrackerItem(id = "it_1", num = 1, kind = ItemKind.TASK, awaiting = ItemAwaiting.USER, title = "T", originConvoID = "c1"))
        waitUntil { vm.item.value != null }
        vm.tapAction(asking, "Nope")
        assertTrue("a label the comment does not offer is ignored", sync.taps.isEmpty())
        vm.tapAction(asking, "Wait")
        assertEquals(listOf(Triple("it_1", "Wait", "ic_q")), sync.taps)
        assertEquals("the comment's body is the label", "Wait", sync.comments.single().second)
        // The same answer already on its way is not queued twice — read from
        // the store, so it holds before the pending flow has caught up.
        store.storedOutbox = listOf(outboxTap("L1", "Wait", "ic_q"))
        assertTrue("the flow has not emitted the row", vm.pendingComments.value.isEmpty())
        vm.tapAction(asking, "Wait")
        assertEquals(1, sync.taps.size)
        // A different answer is queued.
        vm.tapAction(asking, "Merge")
        assertEquals(listOf("Wait", "Merge"), sync.taps.map { it.second })
        vm.stop()
    }

    @Test
    fun tapActionSkipsTheAnswerThatHasAlreadyLandedButAllowsChangingIt() = runBlocking {
        val sync = Sync(); val store = FakeItemsStore()
        val vm = ItemDetailViewModel("it_1", store, Api(), sync, this, staging)
        // The view still holds the comment as it was before the tap landed.
        val asking = TrackerComment("ic_q", "it_1", ItemAuthor.AGENT, body = "Merge it?", actions = listOf("Merge", "Wait"))
        store.storedComments = listOf(asking.copy(chosenAction = "Wait"))
        vm.start()
        store.item.emit(TrackerItem(id = "it_1", num = 1, kind = ItemKind.TASK, awaiting = ItemAwaiting.AGENT, title = "T", originConvoID = "c1"))
        waitUntil { vm.item.value != null }
        vm.tapAction(asking, "Wait")
        assertTrue("already the answer", sync.taps.isEmpty())
        vm.tapAction(asking, "Merge")
        assertEquals(listOf("Merge"), sync.taps.map { it.second })
        // Changing back while that change is still queued is a new answer too.
        store.storedOutbox = listOf(outboxTap("L1", "Merge", "ic_q"))
        vm.tapAction(asking, "Wait")
        assertEquals(listOf("Merge", "Wait"), sync.taps.map { it.second })
        vm.stop()
    }

    @Test
    fun overlappingTapsOnOneButtonQueueOneAnswer() = runBlocking {
        val store = FakeItemsStore()
        // The enqueue is slow, and only once it returns is the row in the outbox.
        val sync = object : Sync() {
            override suspend fun enqueueComment(
                itemID: String, localID: String, body: String, attachments: List<TrackerAttachment>, action: String?, replyTo: String?, replaces: String?,
                selected: List<String>?,
            ): Boolean {
                kotlinx.coroutines.delay(50)
                super.enqueueComment(itemID, localID, body, attachments, action, replyTo, replaces, selected)
                store.storedOutbox = store.storedOutbox + outboxTap(localID, action!!, replyTo!!)
                return true
            }
        }
        val vm = ItemDetailViewModel("it_1", store, Api(), sync, this, staging)
        val asking = TrackerComment("ic_q", "it_1", ItemAuthor.AGENT, body = "Merge it?", actions = listOf("Merge", "Wait"))
        vm.start()
        store.item.emit(TrackerItem(id = "it_1", num = 1, kind = ItemKind.TASK, awaiting = ItemAwaiting.USER, title = "T", originConvoID = "c1"))
        waitUntil { vm.item.value != null }
        val first = launch { vm.tapAction(asking, "Merge") }
        val second = launch { vm.tapAction(asking, "Merge") }
        first.join(); second.join()
        assertEquals(listOf("Merge"), sync.taps.map { it.second })
        vm.stop()
    }

    @Test
    fun tapActionIsIgnoredOnAClosedItem() = runBlocking {
        val sync = Sync(); val store = FakeItemsStore()
        val vm = ItemDetailViewModel("it_1", store, Api(), sync, this, staging)
        val asking = TrackerComment("ic_q", "it_1", ItemAuthor.AGENT, body = "Merge it?", actions = listOf("Merge"))
        vm.tapAction(asking, "Merge")
        assertTrue("not loaded yet", sync.taps.isEmpty())
        vm.start()
        store.item.emit(TrackerItem(id = "it_1", num = 1, kind = ItemKind.TASK, state = ItemState.CLOSED, title = "T", originConvoID = "c1"))
        waitUntil { vm.item.value != null }
        vm.tapAction(asking, "Merge")
        assertTrue(sync.taps.isEmpty())
        vm.stop()
    }

    @Test
    fun pendingTapsReadTheOutboxLatestWinsAndSkipTypedReplies() {
        val rows = listOf(
            outboxTap("L1", "Wait", "ic_q"),
            ItemOutboxEntity("L2", "it_1", ItemOutboxEntity.OP_COMMENT, """{"body":"typed"}""", 2, 0, null),
            outboxTap("L3", "Merge", "ic_q"),
            outboxTap("L4", "Now", "ic_q2"),
            ItemOutboxEntity("L5", "it_1", ItemOutboxEntity.OP_COMMENT, "not json", 5, 0, null),
        )
        assertEquals(mapOf("ic_q" to "Merge", "ic_q2" to "Now"), ItemDetailViewModel.pendingTaps(rows))
        assertTrue(ItemDetailViewModel.pendingTaps(emptyList()).isEmpty())
    }

    @Test
    fun tapItemActionQueuesSeenOnTheItemItself() = runBlocking {
        val sync = Sync(); val store = FakeItemsStore()
        val vm = ItemDetailViewModel("it_1", store, Api(), sync, this, staging)
        val notice = TrackerItem(
            id = "it_1", num = 1, kind = ItemKind.NOTICE, awaiting = ItemAwaiting.USER, title = "Deploy finished",
            originConvoID = "c1", actions = listOf(TrackerItem.SEEN_ACTION),
        )
        vm.start()
        store.item.emit(notice)
        waitUntil { vm.item.value != null }
        assertTrue("a notice has no close menu: Seen is the way", vm.availableResolutions.isEmpty())
        vm.tapItemAction("Nope")
        assertTrue("a label the item does not offer is ignored", sync.taps.isEmpty())
        vm.tapItemAction("Seen")
        assertEquals("an item-level tap names no comment", listOf(Triple("it_1", "Seen", null as String?)), sync.taps)
        assertEquals("Seen", sync.comments.single().second)
        // Already on its way: not queued twice.
        store.storedOutbox = listOf(outboxItemTap("L1", "Seen"))
        assertEquals("Seen", ItemDetailViewModel.pendingItemTap(store.storedOutbox))
        assertNull("a comment tap is not an item tap", ItemDetailViewModel.pendingItemTap(listOf(outboxTap("L2", "Go", "ic_q"))))
        vm.tapItemAction("Seen")
        assertEquals(1, sync.taps.size)
        // Once the journal's close lands, the buttons are a record.
        store.storedOutbox = emptyList()
        store.item.emit(notice.copy(state = ItemState.CLOSED, resolution = ItemResolution.DONE, awaiting = null, chosenAction = "Seen"))
        waitUntil { vm.item.value?.state == ItemState.CLOSED }
        vm.tapItemAction("Seen")
        assertEquals(1, sync.taps.size)
        vm.stop()
    }

    @Test
    fun aConsentRequestsButtonIsSentAtOnceAndNeverQueued() = runBlocking {
        val sync = Sync(); val store = FakeItemsStore()
        val vm = ItemDetailViewModel("it_1", store, Api(), sync, this, staging)
        val ask = TrackerItem(
            id = "it_1", num = 1, kind = ItemKind.QUESTION, awaiting = ItemAwaiting.USER, title = "Start a session?",
            originConvoID = "c1", actions = listOf("Approve", "Decline"), labels = listOf(TrackerItem.CONSENT_LABEL),
        )
        vm.start()
        store.item.emit(ask)
        waitUntil { vm.item.value != null }

        sync.sendNowError = JournalApiError.Transport("no connection")
        vm.tapItemAction("Approve")
        assertTrue("offline: nothing is queued", sync.taps.isEmpty() && sync.sentNow.isEmpty())
        assertEquals("You're offline. This request can't be answered until you're back online.", vm.error.value)

        sync.sendNowError = null
        vm.tapItemAction("Approve")
        assertEquals(listOf("it_1" to "Approve"), sync.sentNow)
        assertTrue(sync.taps.isEmpty())
        vm.stop()
    }

    private fun outboxItemTap(localID: String, label: String) = ItemOutboxEntity(
        localID, "it_1", ItemOutboxEntity.OP_COMMENT, """{"body":"$label","action":"$label"}""", 1, 0, null,
    )

    private fun outboxTap(localID: String, label: String, replyTo: String) = ItemOutboxEntity(
        localID, "it_1", ItemOutboxEntity.OP_COMMENT,
        """{"body":"$label","action":"$label","replyTo":"$replyTo"}""", 1, 0, null,
    )

    private fun outboxSelection(localID: String, labels: List<String>, replyTo: String?) = ItemOutboxEntity(
        localID, "it_1", ItemOutboxEntity.OP_COMMENT,
        MatronJson.encodeToString(
            ItemsSync.CommentPayload.serializer(),
            ItemsSync.CommentPayload(labels.joinToString(", "), replyTo = replyTo, selected = labels),
        ),
        1, 0, null,
    )

    @Test
    fun sendSelectionQueuesEveryTickedLabelAsOneAnswer() = runBlocking {
        val sync = Sync(); val store = FakeItemsStore()
        val vm = ItemDetailViewModel("it_1", store, Api(), sync, this, staging)
        val asking = TrackerComment(
            "ic_q", "it_1", ItemAuthor.AGENT, body = "Which areas?",
            actions = listOf("Docs", "Billing", "Search"), multiSelect = true,
        )
        vm.start()
        store.item.emit(TrackerItem(id = "it_1", num = 1, kind = ItemKind.QUESTION, awaiting = ItemAwaiting.USER, title = "T", originConvoID = "c1"))
        waitUntil { vm.item.value != null }
        vm.sendSelection(asking, emptyList())
        assertTrue("nothing ticked is no answer", sync.selections.isEmpty())
        vm.sendSelection(asking, listOf("Docs", "Nope"))
        assertTrue("a label the question does not offer is ignored", sync.selections.isEmpty())
        vm.sendSelection(asking.copy(multiSelect = false), listOf("Docs"))
        assertTrue("a one-tap question takes no selection", sync.selections.isEmpty())
        vm.sendSelection(asking, setOf("Search", "Docs"))
        assertEquals("in the order offered", listOf(Triple("it_1", listOf("Docs", "Search"), "ic_q")), sync.selections)
        assertEquals("Docs, Search", sync.comments.single().second)
        assertTrue("never a one-tap action with it", sync.taps.isEmpty())
        // The same answer already queued is not queued twice; a change is.
        store.storedOutbox = listOf(outboxSelection("L1", listOf("Docs", "Search"), "ic_q"))
        vm.sendSelection(asking, listOf("Search", "Docs"))
        assertEquals(1, sync.selections.size)
        vm.sendSelection(asking, listOf("Billing"))
        assertEquals(listOf("Billing"), sync.selections.last().second)
        vm.stop()
    }

    @Test
    fun sendSelectionOnTheItemsOwnQuestionSkipsTheLandedAnswer() = runBlocking {
        val sync = Sync(); val store = FakeItemsStore()
        val vm = ItemDetailViewModel("it_1", store, Api(), sync, this, staging)
        vm.start()
        val question = TrackerItem(
            id = "it_1", num = 1, kind = ItemKind.QUESTION, awaiting = ItemAwaiting.USER, title = "T", originConvoID = "c1",
            actions = listOf("Docs", "Billing"), multiSelect = true, chosenActions = listOf("Billing"), chosenAction = "Billing",
        )
        store.item.emit(question)
        waitUntil { vm.item.value != null }
        vm.sendSelection(null, listOf("Billing"))
        assertTrue("already the answer", sync.selections.isEmpty())
        vm.sendSelection(null, listOf("Billing", "Docs"))
        assertEquals(listOf(Triple("it_1", listOf("Docs", "Billing"), null)), sync.selections)
        // Closed: the boxes are a record.
        store.item.emit(question.copy(state = ItemState.CLOSED, resolution = ItemResolution.ANSWERED))
        waitUntil { vm.item.value?.state == ItemState.CLOSED }
        vm.sendSelection(null, listOf("Docs"))
        assertEquals(1, sync.selections.size)
        vm.stop()
    }

    @Test
    fun pendingSelectionsReadTheQueuedAnswersAndSkipTapsAndRefusals() {
        val rows = listOf(
            outboxSelection("L1", listOf("Docs"), "ic_q"),
            outboxSelection("L2", listOf("Docs", "Billing"), "ic_q"),
            outboxSelection("L3", listOf("Search"), null),
            outboxTap("L4", "Merge", "ic_t"),
            outboxSelection("L5", listOf("Billing"), "ic_r").copy(rejectedReason = "unknown_action"),
        )
        assertEquals(mapOf("ic_q" to listOf("Docs", "Billing")), ItemDetailViewModel.pendingSelections(rows))
        assertEquals(listOf("Search"), ItemDetailViewModel.pendingItemSelection(rows))
        assertEquals("a selection is not a tap", mapOf("ic_t" to "Merge"), ItemDetailViewModel.pendingTaps(rows))
        assertNull(ItemDetailViewModel.pendingItemTap(rows))
    }

    @Test
    fun voiceNoteIsAnAudioAttachmentComment() = runBlocking {
        val api = Api(); val sync = Sync()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        val file = tempNote(byteArrayOf(0, 1, 2))
        vm.sendVoiceNote(file)
        assertEquals(listOf("audio/mp4"), api.uploads)
        assertEquals("audio/mp4", sync.comments.first().third.first().mime)
        assertEquals("voice-note.m4a", sync.comments.first().third.first().name)
        assertFalse("the recording is deleted once uploaded", file.exists())
    }

    @Test
    fun questionOffersAnsweredOnlyOnceTheUserHasReplied() {
        assertEquals(listOf(ItemResolution.CANCELLED), ItemDetailViewModel.resolutions(ItemKind.QUESTION, userHasReplied = false))
        assertEquals(listOf(ItemResolution.ANSWERED, ItemResolution.CANCELLED), ItemDetailViewModel.resolutions(ItemKind.QUESTION, userHasReplied = true))
        assertEquals(listOf(ItemResolution.DONE, ItemResolution.CANCELLED), ItemDetailViewModel.resolutions(ItemKind.TASK, userHasReplied = false))
        assertEquals(emptyList<ItemResolution>(), ItemDetailViewModel.resolutions(null, userHasReplied = true))
    }

    @Test
    fun userHasRepliedCountsOnlyTheirOwnComments() = runBlocking {
        val api = Api(); val sync = Sync(); val store = FakeItemsStore()
        val vm = ItemDetailViewModel("it_1", store, api, sync, this, staging)
        vm.start()
        waitUntil { sync.refetched == listOf("it_1") }
        store.item.emit(TrackerItem(id = "it_1", num = 1, kind = ItemKind.QUESTION, awaiting = ItemAwaiting.USER, title = "Q", originConvoID = "c1"))
        waitUntil { vm.item.value?.kind == ItemKind.QUESTION }
        assertEquals(listOf(ItemResolution.CANCELLED), vm.availableResolutions)
        // An agent comment and a status row are not a reply from the user.
        store.comments.emit(
            listOf(
                TrackerComment("a", "it_1", ItemAuthor.AGENT, body = "Options are…"),
                TrackerComment("s", "it_1", ItemAuthor.USER, kind = TrackerComment.Kind.STATUS, body = ""),
            ),
        )
        waitUntil { vm.comments.value.size == 2 }
        assertEquals(listOf(ItemResolution.CANCELLED), vm.availableResolutions)
        store.comments.emit(listOf(TrackerComment("u", "it_1", ItemAuthor.USER, body = "Keep it.")))
        waitUntil { vm.comments.value.size == 1 }
        assertEquals(listOf(ItemResolution.ANSWERED, ItemResolution.CANCELLED), vm.availableResolutions)
        vm.stop()
    }

    /// A reply the user just sent sits in the outbox until the thread catches
    /// up — it is still their reply, so the question must not read as
    /// unanswered in the meantime.
    @Test
    fun aPendingReplyCountsAsHavingReplied() = runBlocking {
        val api = Api(); val sync = Sync(); val store = FakeItemsStore()
        val vm = ItemDetailViewModel("it_1", store, api, sync, this, staging)
        vm.start()
        waitUntil { sync.refetched == listOf("it_1") }
        store.item.emit(TrackerItem(id = "it_1", num = 1, kind = ItemKind.QUESTION, awaiting = ItemAwaiting.USER, title = "Q", originConvoID = "c1"))
        waitUntil { vm.item.value?.kind == ItemKind.QUESTION }
        assertEquals(listOf(ItemResolution.CANCELLED), vm.availableResolutions)
        store.outbox.emit(listOf(ItemOutboxEntity("L1", "it_1", "comment", """{"body":"Keep it.","attachments":[]}""", 0, 0, null)))
        waitUntil { vm.pendingComments.value.size == 1 }
        assertEquals(listOf(ItemResolution.ANSWERED, ItemResolution.CANCELLED), vm.availableResolutions)
        vm.stop()
    }

    @Test
    fun closeReopenReverseAndResolutions() = runBlocking {
        val api = Api(); val sync = Sync(); val store = FakeItemsStore()
        val vm = ItemDetailViewModel("it_1", store, api, sync, this, staging)
        vm.start()
        // Opening the detail screen must itself trigger a refetch (that's
        // the only path comments reach the local cache).
        waitUntil { sync.refetched == listOf("it_1") }
        store.item.emit(TrackerItem(id = "it_1", num = 1, kind = ItemKind.DECISION, title = "D", originConvoID = "c1"))
        waitUntil { vm.item.value?.kind == ItemKind.DECISION }
        assertEquals(listOf(ItemResolution.REVERSED, ItemResolution.DECIDED, ItemResolution.CANCELLED), vm.availableResolutions)
        vm.reverse()
        assertEquals(ItemResolution.REVERSED, api.closes.first().first)
        vm.reopen()
        assertEquals(1, api.reopens)
        assertEquals(listOf("it_1", "it_1", "it_1"), sync.refetched)
        assertFalse(vm.isBusy.value)
        vm.stop()
    }

    /// The journal refuses to reopen a consent ask's mirror (409), so a closed
    /// one offers no Reopen; an ordinary closed item still does.
    @Test
    fun aConsentAskCannotBeReopened() = runBlocking {
        val api = Api(); val sync = Sync(); val store = FakeItemsStore()
        val vm = ItemDetailViewModel("it_1", store, api, sync, this, staging)
        vm.start()
        waitUntil { sync.refetched == listOf("it_1") }
        val plain = TrackerItem(id = "it_1", num = 1, kind = ItemKind.QUESTION, state = ItemState.CLOSED, title = "Q", originConvoID = "c1")
        store.item.emit(plain)
        waitUntil { vm.item.value != null }
        assertTrue(vm.canReopen)
        store.item.emit(plain.copy(labels = listOf("consent"), links = listOf(TrackerLink("matron://consent/spawn/sp_1"))))
        waitUntil { vm.item.value?.links?.isNotEmpty() == true }
        assertFalse(vm.canReopen)
        vm.stop()
    }

    @Test
    fun consentLinksAreReadFromTheLinkNotTheLabel() {
        fun item(vararg urls: String, labels: List<String> = emptyList()) =
            TrackerItem(id = "it_1", num = 1, kind = ItemKind.QUESTION, title = "Q", originConvoID = "c1", labels = labels, links = urls.map { TrackerLink(it) })
        for (url in listOf(
            "matron://consent/spawn/sp_1",
            "matron://consent/chat/room_1/7",
            "matron://consent/contact/ct_1",
            "matron://consent/share/gr_1",
            "MATRON://Consent/spawn/sp_1",
        )) {
            assertTrue(url, item(url).isConsentAsk)
        }
        assertTrue("any one link is enough", item("https://example.com/pr/1", "matron://consent/spawn/sp_1").isConsentAsk)
        for (url in listOf(
            "matron://consent",
            "matron://consent/",
            "matron://consent/spawn/sp_1?x=1",
            "matron://consent/spawn/sp_1#f",
            "matron://item/65",
            "https://consent/spawn/sp_1",
            "not a url",
        )) {
            assertFalse(url, item(url).isConsentAsk)
        }
        assertFalse("the label alone is decoration", item(labels = listOf("consent")).isConsentAsk)
    }

    /// A failed send puts the text and the tray back for another go.
    @Test
    fun submitUploadFailureRestoresTheDraftAndTrayAndSetsError() = runBlocking {
        val api = Api(); val sync = Sync()
        api.failUpload = true
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.draft = "keep me"
        vm.attachFiles(listOf(picked("a.png")))
        val staged = vm.stagedAttachments.value
        vm.submitComment()
        assertNotNull(vm.error.value)
        assertEquals("keep me", vm.draft)
        assertEquals(staged, vm.stagedAttachments.value)
        assertTrue(staged.single().file.exists())
        assertTrue(sync.comments.isEmpty())
        assertFalse(vm.isBusy.value)
    }

    /// The draft and tray clear as the send starts (so the field is ready for
    /// the next reply), and a late failure does not overwrite what the user
    /// typed meanwhile — the tray still comes back.
    @Test
    fun sendClearsAtStartAndAFailureDoesNotOverwriteNewText() = runBlocking {
        val api = Api(); val sync = Sync()
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.draft = "first"
        vm.attachFiles(listOf(picked("a.png")))
        val job = launch { vm.submitComment() }
        api.started.await()
        assertEquals("", vm.draft)
        assertTrue(vm.stagedAttachments.value.isEmpty())
        vm.draft = "typed meanwhile"
        api.failUpload = true
        gate.complete(Unit)
        job.join()
        assertEquals("typed meanwhile", vm.draft)
        assertEquals(listOf("a.png"), vm.stagedAttachments.value.map { it.filename })
        assertTrue(sync.comments.isEmpty())
    }

    /// A voice note with a draft is ONE comment: the text as its body, the
    /// recording first, then the tray.
    @Test
    fun voiceNoteCarriesTheDraftAndTheTrayAsOneComment() = runBlocking {
        val api = Api(); val sync = Sync()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.draft = " see recording "
        vm.attachFiles(listOf(picked("a.png"), picked("b.txt")))
        val file = tempNote(byteArrayOf(0, 1, 2))
        vm.sendVoiceNote(file)
        assertEquals(1, sync.comments.size)
        val (_, body, attachments) = sync.comments.single()
        assertEquals("see recording", body)
        assertEquals(listOf("voice-note.m4a", "a.png", "b.txt"), attachments.map { it.name })
        assertEquals(listOf("audio/mp4", "image/png", "text/plain"), attachments.map { it.mime })
        assertEquals(listOf("audio/mp4", "image/png", "text/plain"), api.uploads)
        assertEquals("", vm.draft)
        assertTrue(vm.stagedAttachments.value.isEmpty())
        assertFalse("the recording's temp file is gone", file.exists())
    }

    /// An upload failure must not destroy the recording: it goes back in the
    /// tray (first, ahead of the rest) with the draft restored, ready to send.
    @Test
    fun sendVoiceNoteUploadFailurePutsTheRecordingInTheTrayAndRestoresTheDraft() = runBlocking {
        val api = Api(); val sync = Sync()
        api.failUpload = true
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.draft = "about this"
        vm.attachFiles(listOf(picked("a.png")))
        vm.sendVoiceNote(tempNote(byteArrayOf(0, 1, 2)))
        assertNotNull(vm.error.value)
        assertTrue(sync.comments.isEmpty())
        assertEquals("about this", vm.draft)
        val tray = vm.stagedAttachments.value
        assertEquals(listOf("voice-note.m4a", "a.png"), tray.map { it.filename })
        assertEquals("audio/mp4", tray.first().mimeType)
        assertTrue("the recording survives a failed upload", tray.first().file.exists())

        // ...and sending again posts it, the recording still first.
        api.failUpload = false
        vm.submitComment()
        assertEquals(listOf("voice-note.m4a", "a.png"), sync.comments.single().third.map { it.name })
        assertEquals("about this", sync.comments.single().second)
    }

    /// Leaving the screen mid-upload (its composition scope cancelled) must
    /// not drop the reply: the send runs on the view model's session scope,
    /// so the upload finishes and the comment reaches the outbox anyway.
    @Test
    fun leavingTheScreenMidSendStillEnqueuesTheReply() = runBlocking {
        val api = Api(); val sync = Sync()
        api.gate = CompletableDeferred()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.draft = "keep this"
        vm.attachFiles(listOf(picked("a.png")))
        val staged = vm.stagedAttachments.value
        val screen = launch { vm.submitComment() }
        api.started.await()
        screen.cancel(); screen.join()
        api.gate!!.complete(Unit)
        waitUntil { sync.comments.isNotEmpty() && !vm.isBusy.value }
        assertEquals("keep this", sync.comments.single().second)
        assertEquals(listOf("a.png"), sync.comments.single().third.map { it.name })
        assertTrue(vm.stagedAttachments.value.isEmpty())
        assertTrue("sent copies are cleaned up", staged.none { it.file.exists() })
    }

    @Test
    fun leavingTheScreenMidVoiceNoteSendStillEnqueuesIt() = runBlocking {
        val api = Api(); val sync = Sync()
        api.gate = CompletableDeferred()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.draft = "about this"
        vm.attachFiles(listOf(picked("a.png")))
        val screen = launch { vm.sendVoiceNote(tempNote(byteArrayOf(0, 1, 2))) }
        api.started.await()
        screen.cancel(); screen.join()
        api.gate!!.complete(Unit)
        waitUntil { sync.comments.isNotEmpty() && !vm.isBusy.value }
        assertEquals("about this", sync.comments.single().second)
        assertEquals(listOf("voice-note.m4a", "a.png"), sync.comments.single().third.map { it.name })
    }

    /// The session itself ending (sign-out cancels the view model's scope)
    /// mid-upload: what the user made comes back rather than vanishing.
    @Test
    fun aCancelledVoiceNoteSendRestoresTheDraftAndTray() = runBlocking {
        val api = Api(); val sync = Sync()
        api.gate = CompletableDeferred()
        val session = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, session, staging)
        vm.draft = "about this"
        vm.attachFiles(listOf(picked("a.png")))
        val screen = launch { vm.sendVoiceNote(tempNote(byteArrayOf(0, 1, 2))) }
        api.started.await()
        session.cancel()
        withTimeout(5_000) { screen.join() }
        assertEquals("about this", vm.draft)
        assertEquals(listOf("voice-note.m4a", "a.png"), vm.stagedAttachments.value.map { it.filename })
        assertTrue(sync.comments.isEmpty())
        assertFalse(vm.isBusy.value)
    }

    /// Attachments are read and uploaded one at a time, so at most one is
    /// held in memory: a staged copy that changes while an earlier one is
    /// uploading goes out as it is when ITS turn comes, not as it was when
    /// the send started.
    @Test
    fun attachmentsAreReadOneAtATimeAsEachUploads() = runBlocking {
        val api = Api(); val sync = Sync()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.attachFiles(listOf(picked("a.png"), picked("b.txt")))
        val second = vm.stagedAttachments.value[1].file
        api.onUploadStart = { index -> if (index == 0) second.writeBytes(ByteArray(5)) }
        vm.submitComment()
        assertEquals(listOf(1, 5), api.uploadSizes)
        assertEquals(listOf(1L, 5L), sync.comments.single().third.map { it.size })
    }

    /// Staging the recording can fail (a full disk): it then goes out on its
    /// own straight from the temp file, leaving the draft alone.
    @Test
    fun voiceNoteThatCannotBeStagedGoesOutAlone() = runBlocking {
        val api = Api(); val sync = Sync()
        val notADirectory = Files.createTempFile("staging-", ".file").toFile()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, notADirectory)
        vm.draft = "still composing this"
        val file = tempNote(byteArrayOf(0, 1, 2))
        vm.sendVoiceNote(file)
        assertEquals("", sync.comments.single().second)
        assertEquals(listOf("voice-note.m4a"), sync.comments.single().third.map { it.name })
        assertEquals("still composing this", vm.draft)
        assertFalse(file.exists())
        notADirectory.delete()
        Unit
    }

    /// Unlike an upload failure, an empty recording will read the same way
    /// again — nothing worth keeping the temp file around for.
    @Test
    fun sendVoiceNoteEmptyRecordingDeletesFileAndSetsError() = runBlocking {
        val api = Api(); val sync = Sync()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        val file = tempNote(byteArrayOf())
        vm.sendVoiceNote(file)
        assertNotNull(vm.error.value)
        assertFalse("an empty recording's temp file must not be orphaned", file.exists())
        assertTrue(sync.comments.isEmpty())
        assertTrue(api.uploads.isEmpty())
    }

    @Test
    fun closeAndReopenLandTheReturnedItemBeforeTheRefetch() = runBlocking {
        val api = Api(); val sync = Sync(); val store = FakeItemsStore()
        val vm = ItemDetailViewModel("it_1", store, api, sync, this, staging)
        // No `start()`: nothing is feeding the store's item flow, which is
        // exactly the case the refetch can't rescue — it swallows its failures.
        vm.close(ItemResolution.DONE, null)
        assertEquals("the returned item lands before the refetch", listOf("apply", "refetch"), sync.log)
        assertEquals(listOf(ItemState.CLOSED), sync.applied.map { it.state })
        assertEquals("the screen shows the item as closed straight away", ItemState.CLOSED, vm.item.value?.state)

        sync.log.clear()
        vm.reopen()
        assertEquals(listOf("apply", "refetch"), sync.log)
        assertEquals(ItemState.OPEN, sync.applied.last().state)
        assertEquals(ItemState.OPEN, vm.item.value?.state)
        assertNull(vm.error.value)
    }

    @Test
    fun closeWithCommentPassesCommentThrough() = runBlocking {
        val api = Api(); val sync = Sync()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.close(ItemResolution.DONE, "why")
        assertEquals(ItemResolution.DONE to "why", api.closes.first())
    }

    /// The tray takes more than one comment may carry: the whole reply —
    /// text, voice note first, then every picked file in order — goes to the
    /// outbox as one reply, which queues it as several comments.
    @Test
    fun aTrayPastTheAttachmentLimitGoesAsOneReply() = runBlocking {
        val api = Api(); val sync = Sync()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.draft = "all of them"
        vm.attachFiles((0 until 41).map { picked("f$it.png") })
        assertEquals(41, vm.stagedAttachments.value.size)
        assertNull(vm.error.value)

        vm.sendVoiceNote(tempNote(byteArrayOf(1, 2, 3)))

        val (_, body, sent) = sync.comments.single()
        assertEquals("all of them", body)
        assertEquals(listOf("voice-note.m4a") + (0 until 41).map { "f$it.png" }, sent.map { it.name })
        assertEquals("", vm.draft)
        assertTrue(vm.stagedAttachments.value.isEmpty())
    }

    /// A reply the journal refused is not an answer to a question, and a
    /// refused button tap is not a choice: the user can tap again.
    @Test
    fun aRefusedReplyIsNotAReplyOrAChoice() = runBlocking {
        val sync = Sync(); val store = FakeItemsStore()
        val vm = ItemDetailViewModel("it_1", store, Api(), sync, this, staging)
        vm.start()
        waitUntil { sync.refetched == listOf("it_1") }
        store.item.emit(TrackerItem(id = "it_1", num = 1, kind = ItemKind.QUESTION, awaiting = ItemAwaiting.USER, title = "Q", originConvoID = "c1"))
        waitUntil { vm.item.value?.kind == ItemKind.QUESTION }
        val refused = ItemOutboxEntity(
            "L1", "it_1", "comment", """{"body":"Keep it.","attachments":[]}""", 0, 0, null, rejectedReason = "The server refused it (HTTP 400).",
        )
        store.outbox.emit(listOf(refused))
        waitUntil { vm.pendingComments.value.size == 1 }
        assertEquals(listOf(ItemResolution.CANCELLED), vm.availableResolutions)
        vm.stop()

        val refusedTap = outboxTap("L2", "Merge", "ic_q").copy(rejectedReason = "unknown_action")
        val refusedItemTap = outboxItemTap("L3", "Seen").copy(rejectedReason = "unknown_action")
        assertTrue(ItemDetailViewModel.pendingTaps(listOf(refusedTap)).isEmpty())
        assertNull(ItemDetailViewModel.pendingItemTap(listOf(refusedItemTap)))
    }

    /// Retry and Discard under a refused reply go straight to the outbox; a
    /// failure there reaches the error banner.
    @Test
    fun retryAndDiscardReachTheOutbox() = runBlocking {
        val sync = object : Sync() {
            var failDiscard = false
            override suspend fun discardComment(localID: String) {
                if (failDiscard) throw IllegalStateException("disk full")
                super.discardComment(localID)
            }
        }
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), Api(), sync, this, staging)
        vm.retryComment("L1")
        vm.discardComment("L2")
        assertEquals(listOf("L1"), sync.retried)
        assertEquals(listOf("L2"), sync.discarded)
        sync.failDiscard = true
        vm.discardComment("L3")
        assertEquals("disk full", vm.error.value)
    }

    /// A restore lands on [ItemDetailViewModel.draftFlow], so a field that was
    /// remounted while the send was in flight picks the words back up.
    @Test
    fun aFailedSendRestoresTheDraftThroughTheFlow() = runBlocking {
        val api = Api(); val sync = Sync()
        api.failUpload = true
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, sync, this, staging)
        vm.draft = "keep me"
        vm.attachFiles(listOf(picked("a.png")))
        vm.submitComment()
        waitUntil { !vm.isBusy.value }
        assertEquals("keep me", vm.draftFlow.value)
    }

    // MARK: - unsent reply kept on disk

    private fun unsentStore(root: File) = UnsentReplyStore(File(root, "boxes"), File(root, "staging"))

    @Test
    fun theUnsentReplySurvivesANewViewModelAndStore() = runBlocking {
        val root = Files.createTempDirectory("unsent-").toFile()
        val store = unsentStore(root)
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), Api(), Sync(), this, store.stagingDirectory, unsentReplies = store)
        vm.draft = "half a reply"
        vm.attachFiles(listOf(picked("a.png")))

        val again = unsentStore(root)
        val reopened = ItemDetailViewModel("it_1", FakeItemsStore(), Api(), Sync(), this, again.stagingDirectory, unsentReplies = again)
        assertEquals("half a reply", reopened.draftFlow.value)
        assertEquals(listOf("a.png"), reopened.stagedAttachments.value.map { it.filename })
        val other = ItemDetailViewModel("it_2", FakeItemsStore(), Api(), Sync(), this, again.stagingDirectory, unsentReplies = again)
        assertEquals("", other.draft)
    }

    @Test
    fun aSentReplyIsNotKeptAndAFailedOneIs() = runBlocking {
        val root = Files.createTempDirectory("unsent-").toFile()
        val store = unsentStore(root)
        val api = Api()
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, Sync(), this, store.stagingDirectory, unsentReplies = store)
        vm.draft = "goes out"
        vm.submitComment()
        assertEquals("", unsentStore(root).reply(UnsentReplyStore.Place.Item("it_1")).text)

        api.failUpload = true
        vm.draft = "stays"
        vm.attachFiles(listOf(picked("a.png")))
        vm.submitComment()
        val kept = unsentStore(root).reply(UnsentReplyStore.Place.Item("it_1"))
        assertEquals("stays", kept.text)
        assertEquals(listOf("a.png"), kept.attachments.map { it.filename })
    }

    /// A reply still uploading when the app is killed is back in the box the
    /// next time the item opens.
    @Test
    fun aReplyStillUploadingWhenTheAppStopsComesBack() = runBlocking {
        val root = Files.createTempDirectory("unsent-").toFile()
        val store = unsentStore(root)
        val api = Api().apply { gate = CompletableDeferred() }
        val scope = CoroutineScope(Job())
        val vm = ItemDetailViewModel("it_1", FakeItemsStore(), api, Sync(), scope, store.stagingDirectory, unsentReplies = store)
        vm.draft = "in flight"
        vm.attachFiles(listOf(picked("a.png")))
        scope.launch { vm.submitComment() }
        withTimeout(5_000) { api.started.await() }
        // The process dies here: a fresh store reads what was on disk.
        val again = unsentStore(root)
        val reopened = ItemDetailViewModel("it_1", FakeItemsStore(), Api(), Sync(), this, again.stagingDirectory, unsentReplies = again)
        waitUntil { reopened.draftFlow.value == "in flight" }
        assertEquals(listOf("a.png"), reopened.stagedAttachments.value.map { it.filename })
        assertTrue(unsentStore(root).strandedSends(UnsentReplyStore.Place.Item("it_1")).isEmpty())
        scope.cancel()
    }

    /// A send that had reached the outbox insert when the app stopped, and
    /// is in the outbox, is not put back: that would offer it twice.
    @Test
    fun aStrandedSendFoundInTheOutboxIsNotPutBack() = runBlocking {
        val root = Files.createTempDirectory("unsent-").toFile()
        val first = unsentStore(root)
        val place = UnsentReplyStore.Place.Item("it_1")
        first.beginSend(place, "local-1", UnsentReply("queued already"), first.epoch)
        first.markQueuing(place, "local-1", first.epoch)
        first.beginSend(place, "local-2", UnsentReply("never queued"), first.epoch)
        first.markQueuing(place, "local-2", first.epoch)

        val items = FakeItemsStore().apply {
            storedOutbox = listOf(
                ItemOutboxEntity(localID = "local-1", itemID = "it_1", op = ItemOutboxEntity.OP_COMMENT,
                    payloadJson = "{}", createdAt = 0, attempts = 0, lastError = null),
            )
        }
        val again = unsentStore(root)
        val vm = ItemDetailViewModel("it_1", items, Api(), Sync(), this, again.stagingDirectory, unsentReplies = again)
        waitUntil { unsentStore(root).strandedSends(place).isEmpty() }
        assertEquals("never queued", vm.draft)
    }

    /// A queued stranded send that left the outbox counts as delivered only
    /// for a matching reply posted since it began: an older reply with the
    /// same words doesn't.
    @Test
    fun aStrandedSendIsDeliveredOnlyByAMatchingNewerComment() = runBlocking {
        val root = Files.createTempDirectory("unsent-").toFile()
        val first = unsentStore(root)
        val place = UnsentReplyStore.Place.Item("it_1")
        first.beginSend(place, "local-1", UnsentReply("ok"), first.epoch)
        first.markQueuing(place, "local-1", first.epoch)

        val old = TrackerComment(id = "cm_old", itemID = "it_1", author = ItemAuthor.USER, body = "ok",
            createdAt = java.time.Instant.now().minusSeconds(3_600))
        val again = unsentStore(root)
        val vm = ItemDetailViewModel("it_1", FakeItemsStore().apply { storedComments = listOf(old) }, Api(), Sync(),
            this, again.stagingDirectory, unsentReplies = again)
        waitUntil { unsentStore(root).strandedSends(place).isEmpty() }
        assertEquals("an older reply with the same words isn't this one", "ok", vm.draft)

        val third = unsentStore(root)
        third.save(place, UnsentReply(), third.epoch)
        third.beginSend(place, "local-2", UnsentReply("ok"), third.epoch)
        third.markQueuing(place, "local-2", third.epoch)
        val fresh = old.copy(id = "cm_new", createdAt = java.time.Instant.now())
        val fourth = unsentStore(root)
        val vm2 = ItemDetailViewModel("it_1", FakeItemsStore().apply { storedComments = listOf(fresh) }, Api(), Sync(),
            this, fourth.stagingDirectory, unsentReplies = fourth)
        waitUntil { unsentStore(root).strandedSends(place).isEmpty() }
        assertEquals("", vm2.draft)
    }

    /// A hand-over copy or a contributor's reply with the same words isn't
    /// this send; nor is one whose files differ in size.
    @Test
    fun aStrandedSendIgnoresOtherPeoplesAndMismatchedReplies() = runBlocking {
        val root = Files.createTempDirectory("unsent-").toFile()
        val first = unsentStore(root)
        val place = UnsentReplyStore.Place.Item("it_1")
        val note = chat.matron.android.models.StagedAttachment.stage(picked("voice-note.m4a", ByteArray(10)), first.stagingDirectory)
        first.beginSend(place, "local-1", UnsentReply("see note", listOf(note)), first.epoch)
        first.markQueuing(place, "local-1", first.epoch)

        val now = java.time.Instant.now()
        fun reply(id: String, size: Long, attribution: String? = null) = TrackerComment(
            id = id, itemID = "it_1", author = ItemAuthor.USER, body = "see note", createdAt = now,
            attribution = attribution,
            attachments = listOf(TrackerAttachment(blobRef = "b-$id", mime = "audio/mp4", name = "voice-note.m4a", size = size)),
        )
        val again = unsentStore(root)
        val items = FakeItemsStore().apply { storedComments = listOf(reply("c1", 10, attribution = "bob"), reply("c2", 99)) }
        val vm = ItemDetailViewModel("it_1", items, Api(), Sync(), this, again.stagingDirectory, unsentReplies = again)
        waitUntil { unsentStore(root).strandedSends(place).isEmpty() }
        assertEquals("see note", vm.draft)
        assertEquals(listOf("voice-note.m4a"), vm.stagedAttachments.value.map { it.filename })
    }
}
