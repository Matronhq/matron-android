package chat.matron.android.journal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import chat.matron.android.events.ItemMarkerEvent
import chat.matron.android.journal.db.ItemOutboxEntity
import chat.matron.android.journal.db.MatronDatabase
import chat.matron.android.models.ItemAuthor
import chat.matron.android.models.ItemAwaiting
import chat.matron.android.models.ItemKind
import chat.matron.android.models.ItemResolution
import chat.matron.android.models.ItemState
import chat.matron.android.models.ItemsScope
import chat.matron.android.models.SyncConnectionState
import chat.matron.android.models.TrackerAttachment
import chat.matron.android.models.TrackerComment
import chat.matron.android.models.TrackerItem
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/// Scriptable [ItemsProviding] for the sync tests. Ported from the Apple
/// suite's `FakeItems`: gates (`blockNext*`) hold one call open so a test can
/// prove coalescing / stop semantics against a genuinely in-flight request.
private class FakeItems : ItemsProviding {
    private val lock = Any()
    private val _listResponses = ArrayDeque<ItemsPage>()
    private val _listQueries = mutableListOf<ItemsListQuery>()
    private val _detail = mutableMapOf<String, ItemDetail>()
    private val _commentCalls = mutableListOf<Pair<String, String>>()
    private val _listErrorQueue = ArrayDeque<Throwable?>()
    private val _commentErrorForItemID = mutableMapOf<String, Throwable>()
    private val _listGates = ArrayDeque<CompletableDeferred<Unit>>()
    private var _itemGate: CompletableDeferred<Unit>? = null
    private var _commentGate: CompletableDeferred<Unit>? = null
    private var _createGate: CompletableDeferred<Unit>? = null
    private var _itemCalls = 0

    @Volatile var failComments = false
    /// What every create fails with, while set.
    @Volatile var createError: Throwable? = null
    private var _createCalls = 0
    val createCalls: Int get() = synchronized(lock) { _createCalls }
    /// Answer [tapItemNow] the way the journal answers a consent tap: the
    /// item, and no comment.
    @Volatile var tapWithoutComment = false
    override suspend fun tapItemNow(id: String, action: String, idempotencyKey: String): ItemTapResult {
        val result = commentItem(id, action, emptyList(), idempotencyKey, action = action, replyTo = null, replaces = null, selected = null)
        return ItemTapResult(result.item, if (tapWithoutComment) null else result.comment, result.link, result.askId)
    }
    @Volatile var listError: Throwable? = null
    @Volatile var blockNextList = false
    @Volatile var blockNextItem = false
    /// Like [blockNextItem], but the held call does NOT observe cancellation
    /// (the way a response already in hand doesn't): it resumes normally when
    /// released, so a test can prove the post-await `stopped` guard alone
    /// keeps the write out — and that `stop()` waited for it.
    @Volatile var blockNextItemUncancellable = false
    @Volatile var blockNextComment = false
    @Volatile var blockNextCreate = false

    var listResponses: List<ItemsPage>
        get() = synchronized(lock) { _listResponses.toList() }
        set(v) = synchronized(lock) { _listResponses.clear(); _listResponses.addAll(v) }
    var listErrorQueue: List<Throwable?>
        get() = synchronized(lock) { _listErrorQueue.toList() }
        set(v) = synchronized(lock) { _listErrorQueue.clear(); _listErrorQueue.addAll(v) }
    val listQueries: List<ItemsListQuery> get() = synchronized(lock) { _listQueries.toList() }
    val commentCalls: List<Pair<String, String>> get() = synchronized(lock) { _commentCalls.toList() }
    val itemCalls: Int get() = synchronized(lock) { _itemCalls }
    val isListGated: Boolean get() = synchronized(lock) { _listGates.isNotEmpty() }
    val isItemGated: Boolean get() = synchronized(lock) { _itemGate != null }
    val isCommentGated: Boolean get() = synchronized(lock) { _commentGate != null }
    val isCreateGated: Boolean get() = synchronized(lock) { _createGate != null }

    fun detail(id: String, item: TrackerItem, comments: List<TrackerComment>) = synchronized(lock) { _detail[id] = ItemDetail(item, comments) }
    fun commentError(id: String, error: Throwable) = synchronized(lock) { _commentErrorForItemID[id] = error }
    fun clearCommentError(id: String) = synchronized(lock) { _commentErrorForItemID.remove(id) }
    fun releaseListGate() = synchronized(lock) { _listGates.removeFirstOrNull() }?.complete(Unit)
    fun releaseItemGate() = synchronized(lock) { val g = _itemGate; _itemGate = null; g }?.complete(Unit)
    fun releaseCommentGate() = synchronized(lock) { val g = _commentGate; _commentGate = null; g }?.complete(Unit)
    fun releaseCreateGate() = synchronized(lock) { val g = _createGate; _createGate = null; g }?.complete(Unit)

    override suspend fun listItems(query: ItemsListQuery): ItemsPage {
        // A cancelled task must actually throw here, the way a cancelled
        // network call would in production.
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val gate = synchronized(lock) {
            _listQueries.add(query)
            if (blockNextList) { blockNextList = false; CompletableDeferred<Unit>().also { _listGates.addLast(it) } } else null
        }
        gate?.await()
        val queued = synchronized(lock) { if (_listErrorQueue.isEmpty()) null else (_listErrorQueue.removeFirst() ?: NoError) }
        when {
            queued == null -> listError?.let { throw it }
            queued === NoError -> Unit
            else -> throw queued
        }
        return synchronized(lock) { _listResponses.removeFirstOrNull() } ?: ItemsPage(emptyList(), null)
    }

    override suspend fun item(id: String): ItemDetail {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        var uncancellable = false
        val gate = synchronized(lock) {
            _itemCalls += 1
            when {
                blockNextItem -> { blockNextItem = false; CompletableDeferred<Unit>().also { _itemGate = it } }
                blockNextItemUncancellable -> { blockNextItemUncancellable = false; uncancellable = true; CompletableDeferred<Unit>().also { _itemGate = it } }
                else -> null
            }
        }
        if (gate != null) {
            if (uncancellable) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() } else gate.await()
        }
        return synchronized(lock) { _detail[id] } ?: throw JournalApiError.NotFound
    }

    override suspend fun createItem(new: NewItem, idempotencyKey: String?): TrackerItem {
        val gate = synchronized(lock) {
            if (blockNextCreate) { blockNextCreate = false; CompletableDeferred<Unit>().also { _createGate = it } } else null
        }
        gate?.await()
        createError?.let { throw it }
        synchronized(lock) { _createCalls += 1 }
        return TrackerItem(id = "it_new", num = 9, kind = new.kind, title = new.title, originConvoID = new.convoID)
    }

    override suspend fun updateItem(id: String, patch: ItemPatch): TrackerItem = error("unused")

    /// (idempotency key, body, attachment refs) of every comment call, in order.
    private val _commentSends = mutableListOf<Triple<String, String, List<String>>>()
    val commentSends: List<Triple<String, String, List<String>>> get() = synchronized(lock) { _commentSends.toList() }

    /// `selected` of every comment call, in order.
    private val _commentSelections = mutableListOf<List<String>?>()
    val commentSelections: List<List<String>?> get() = synchronized(lock) { _commentSelections.toList() }

    /// (action, replyTo) of every comment call, in order.
    private val _commentTaps = mutableListOf<Pair<String?, String?>>()
    val commentTaps: List<Pair<String?, String?>> get() = synchronized(lock) { _commentTaps.toList() }

    override suspend fun commentItem(
        id: String, body: String, attachments: List<TrackerAttachment>, idempotencyKey: String?, action: String?, replyTo: String?, replaces: String?,
        selected: List<String>?,
    ): ItemCommentResult {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        synchronized(lock) { _commentTaps.add(action to replyTo); _commentSelections.add(selected) }
        val gate = synchronized(lock) {
            if (blockNextComment) { blockNextComment = false; CompletableDeferred<Unit>().also { _commentGate = it } } else null
        }
        gate?.await()
        synchronized(lock) {
            _commentCalls.add(id to (idempotencyKey ?: ""))
            _commentSends.add(Triple(idempotencyKey ?: "", body, attachments.map { it.blobRef }))
        }
        synchronized(lock) { _commentErrorForItemID[id] }?.let { throw it }
        if (failComments) throw JournalApiError.Transport("offline")
        val item = TrackerItem(id = id, num = 1, kind = ItemKind.QUESTION, awaiting = ItemAwaiting.AGENT, title = "Q", originConvoID = "c1")
        val answer = inviteAnswer
        return ItemCommentResult(item, TrackerComment("ic_srv", id, ItemAuthor.USER, body = body), answer?.first, answer?.second)
    }

    /// (link, ask id) every comment call answers with, as an Approve tap on
    /// an invite ask's mirror does.
    @Volatile var inviteAnswer: Pair<String, String?>? = null

    override suspend fun closeItem(id: String, resolution: ItemResolution, comment: String?): TrackerItem = error("unused")
    override suspend fun reopenItem(id: String, comment: String?): TrackerItem = error("unused")
    override suspend fun rankItem(id: String, change: ItemRankChange): TrackerItem = error("unused")
    override suspend fun uploadMedia(data: ByteArray, contentType: String, progress: ((Double) -> Unit)?): String = "blob"

    private object NoError : Throwable()
}

/// Ported from matron-apple's `ItemsSyncTests`. The store is a real
/// in-memory Room database (under Robolectric); the sync runs on
/// `Dispatchers.Default` like production, and the tests poll.
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class ItemsSyncTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class Rig(
        val sync: ItemsSync,
        val store: JournalStore,
        val markers: MutableSharedFlow<Pair<String, ItemMarkerEvent>>,
        val states: MutableStateFlow<SyncConnectionState>,
    )

    private fun make(api: FakeItems, retryBaseMs: Long = 2_000): Rig {
        val store = JournalStore(MatronDatabase.inMemory(context), ownSender = "user:alice")
        val markers = MutableSharedFlow<Pair<String, ItemMarkerEvent>>(extraBufferCapacity = 64)
        val states = MutableStateFlow<SyncConnectionState>(SyncConnectionState.Connecting)
        val sync = ItemsSync(api, store, markers = { markers }, connectionStates = { states }, retryBaseMs = retryBaseMs)
        return Rig(sync, store, markers, states)
    }

    private fun item(id: String, num: Int, updatedMs: Long) =
        TrackerItem(id = id, num = num, kind = ItemKind.TASK, title = "T", originConvoID = "c1", updatedAt = Instant.ofEpochMilli(updatedMs))

    private fun outboxRow(localID: String, itemID: String, body: String, createdAt: Long = 0) =
        ItemOutboxEntity(localID, itemID, ItemOutboxEntity.OP_COMMENT, """{"body":"$body","attachments":[]}""", createdAt, 0, null)

    private suspend fun waitUntil(timeoutMs: Long = 10_000, cond: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < deadline) delay(10)
        assertTrue("condition not met before timeout", cond())
    }

    /// Per-scope persisted watermark: each scope's `since` comes from its OWN
    /// high-water mark, not a shared MAX(updated_at) over the whole table.
    @Test
    fun refreshPagesAndUsesWatermark() = runBlocking {
        val api = FakeItems()
        api.listResponses = listOf(ItemsPage(listOf(item("a", 1, 10_000)), "n"), ItemsPage(listOf(item("b", 2, 20_000)), null))
        val rig = make(api)
        assertEquals(ItemsRefreshOutcome.Succeeded, rig.sync.refresh(ItemsScope.Convo("c1")))
        assertEquals(2, rig.store.items(ItemsScope.All).size)
        assertEquals(2, api.listQueries.size); assertEquals("n", api.listQueries[1].cursor); assertEquals("c1", api.listQueries[0].convoID)
        assertEquals("updated", api.listQueries[0].sort.wire); assertEquals(500, api.listQueries[0].limit)
        assertNull("no persisted watermark yet for this scope → full fetch", api.listQueries[0].since)
        assertEquals(
            "watermark = newest updated_at seen across every page, persisted after the loop completes",
            Instant.ofEpochMilli(20_000), rig.store.itemsWatermark(ItemsScope.Convo("c1")),
        )

        api.listResponses = listOf(ItemsPage(emptyList(), null))
        rig.sync.refresh(ItemsScope.Convo("c1"))
        assertEquals("since = watermark − 1s", Instant.ofEpochMilli(19_000), api.listQueries[2].since)
        assertEquals("c1", api.listQueries[2].convoID)

        api.listResponses = listOf(ItemsPage(emptyList(), null))
        rig.sync.refresh(ItemsScope.All)
        assertNull("per-scope watermark: .all is independent of convo(c1)'s", api.listQueries[3].since)
        assertNull(api.listQueries[3].convoID)
        assertTrue(rig.sync.isSupported.value)
    }

    /// A throw partway through pagination must NOT persist a watermark for
    /// whatever pages happened to land first.
    @Test
    fun midPaginationFailureLeavesWatermarkUnset() = runBlocking {
        val api = FakeItems()
        api.listResponses = listOf(ItemsPage(listOf(item("a", 1, 10_000)), "n"))
        api.listErrorQueue = listOf(null, IllegalStateException("boom"))
        val rig = make(api)
        val outcome = rig.sync.refresh(ItemsScope.All)
        assertTrue(outcome is ItemsRefreshOutcome.Failed)
        assertNull("mid-pagination failure must not persist a partial watermark", rig.store.itemsWatermark(ItemsScope.All))
        assertEquals("page 1's item, upserted before the failure, is still cached", 1, rig.store.items(ItemsScope.All).size)

        api.listErrorQueue = emptyList()
        api.listResponses = listOf(ItemsPage(emptyList(), null))
        rig.sync.refresh(ItemsScope.All)
        assertNull("no persisted watermark → next refresh is a full fetch", api.listQueries.last().since)
    }

    @Test
    fun concurrentSameScopeRefreshesShareOneFetch() = runBlocking {
        val api = FakeItems()
        api.blockNextList = true
        val rig = make(api)
        val first = async(Dispatchers.Default) { rig.sync.refresh(ItemsScope.All) }
        waitUntil { api.isListGated }
        var secondFinished = false
        val second = async(Dispatchers.Default) { rig.sync.refresh(ItemsScope.All).also { secondFinished = true } }
        delay(150)
        assertFalse("the second caller must await the run already in flight", secondFinished)
        api.releaseListGate()
        first.await(); second.await()
        assertEquals("two concurrent .all refreshes hit the API once", 1, api.listQueries.size)
        // Coalescing is per-run, not a permanent latch.
        rig.sync.refresh(ItemsScope.All)
        assertEquals(2, api.listQueries.size)
    }

    @Test
    fun refreshReportsWhatItDid() = runBlocking {
        val api = FakeItems()
        api.listResponses = listOf(ItemsPage(listOf(item("a", 1, 10_000)), null))
        val rig = make(api)
        assertEquals(ItemsRefreshOutcome.Succeeded, rig.sync.refresh(ItemsScope.All))
        api.listError = JournalApiError.NotFound
        assertEquals(ItemsRefreshOutcome.Unsupported, rig.sync.refresh(ItemsScope.All))
        assertFalse(rig.sync.isSupported.value)
        api.listError = JournalApiError.Transport("offline")
        val failed = rig.sync.refresh(ItemsScope.All)
        assertEquals(ItemsRefreshOutcome.Failed(JournalApiError.Transport("offline").message!!), failed)
    }

    @Test
    fun coalescedRefreshJoinersShareTheFailure() = runBlocking {
        val api = FakeItems()
        api.listError = JournalApiError.Transport("offline")
        api.blockNextList = true
        val rig = make(api)
        val first = async(Dispatchers.Default) { rig.sync.refresh(ItemsScope.All) }
        waitUntil { api.isListGated }
        val second = async(Dispatchers.Default) { rig.sync.refresh(ItemsScope.All) }
        delay(100)
        api.releaseListGate()
        val outcomes = listOf(first.await(), second.await())
        assertEquals(1, api.listQueries.size)
        outcomes.forEach { assertTrue("$it", it is ItemsRefreshOutcome.Failed) }
    }

    @Test
    fun concurrentDifferentScopesStillFetchIndependently() = runBlocking {
        val api = FakeItems()
        api.blockNextList = true
        val rig = make(api)
        val first = async(Dispatchers.Default) { rig.sync.refresh(ItemsScope.All) }
        waitUntil { api.isListGated }
        rig.sync.refresh(ItemsScope.Convo("c1"))
        assertEquals(2, api.listQueries.size)
        api.releaseListGate()
        first.await()
        Unit
    }

    @Test
    fun stopCancelsAnInFlightRefreshSoItsDataNeverLands() = runBlocking {
        val api = FakeItems()
        api.listResponses = listOf(ItemsPage(listOf(item("a", 1, 10_000)), null))
        api.blockNextList = true
        val rig = make(api)
        rig.sync.start()
        val refresh = async(Dispatchers.Default) { rig.sync.refresh(ItemsScope.All) }
        waitUntil { api.isListGated }
        rig.sync.stop()
        api.releaseListGate()
        assertEquals(ItemsRefreshOutcome.Stopped, withTimeout(2_000) { refresh.await() })
        assertTrue("a stopped refresh writes nothing", rig.store.items(ItemsScope.All).isEmpty())
        assertNull(rig.store.itemsWatermark(ItemsScope.All))
    }

    @Test
    fun notFoundMarksUnsupported() = runBlocking {
        val api = FakeItems(); api.listError = JournalApiError.NotFound
        val rig = make(api)
        assertEquals(ItemsRefreshOutcome.Unsupported, rig.sync.refresh(ItemsScope.All))
        assertFalse(rig.sync.isSupported.value)
    }

    @Test
    fun markerRefetchesThatItem() = runBlocking {
        val api = FakeItems()
        api.detail("it_1", item("it_1", 1, 5_000), listOf(TrackerComment("ic_1", "it_1", ItemAuthor.USER, body = "x")))
        val rig = make(api)
        rig.sync.start()
        waitUntil { rig.markers.subscriptionCount.value > 0 }
        rig.markers.emit("c1" to ItemMarkerEvent("it_1", 1, ItemKind.TASK, "T", ItemMarkerEvent.Action.COMMENTED, ItemAuthor.USER))
        // The refetch lands as two writes (item, then comments); waiting on the
        // item alone can observe the gap between them under load.
        waitUntil { rig.store.comments("it_1").isNotEmpty() }
        assertNotNull(rig.store.item("it_1"))
        assertEquals(listOf("ic_1"), rig.store.comments("it_1").map { it.id })
        rig.sync.stop()
    }

    /// Markers a reconnect replays for one item share one refetch, and a
    /// refetch of another item does not wait behind them.
    @Test
    fun replayedMarkersForOneItemShareARefetch() = runBlocking {
        val api = FakeItems()
        api.detail("it_1", item("it_1", 1, 5_000), emptyList())
        api.detail("it_2", item("it_2", 2, 5_000), emptyList())
        val rig = make(api)
        api.blockNextItem = true
        rig.sync.start()
        waitUntil { rig.markers.subscriptionCount.value > 0 }
        fun marker(id: String) = "c1" to ItemMarkerEvent(id, 1, ItemKind.TASK, "T", ItemMarkerEvent.Action.COMMENTED, ItemAuthor.USER)
        rig.markers.emit(marker("it_1"))
        waitUntil { api.isItemGated }
        repeat(5) { rig.markers.emit(marker("it_1")) }
        for (n in 2..5) {
            api.detail("it_$n", item("it_$n", n, 5_000), emptyList())
            rig.markers.emit(marker("it_$n"))
        }
        // The others are fetched while it_1's first refetch is still held:
        // its repeated markers do not fill the pool waiting on it.
        waitUntil { (2..5).all { rig.store.item("it_$it") != null } }
        api.releaseItemGate()
        waitUntil { rig.store.item("it_1") != null }
        delay(150)
        assertTrue("six it_1 markers, at most two it_1 reads, plus one each for the others: ${api.itemCalls}", api.itemCalls <= 6)
        rig.sync.stop()
    }

    /// The tracker list is read as the socket starts its catch-up, ahead of
    /// the replay, and again when the app comes to the front.
    @Test
    fun theListIsReadAheadOfTheCatchUpAndOnForeground() = runBlocking {
        val api = FakeItems()
        val rig = make(api)
        rig.sync.start()
        waitUntil { rig.states.subscriptionCount.value > 0 }
        rig.states.value = SyncConnectionState.CatchingUp
        waitUntil { api.listQueries.isNotEmpty() }
        val afterCatchUp = api.listQueries.size
        rig.sync.refreshOnForeground()
        waitUntil { api.listQueries.size > afterCatchUp }
        rig.sync.stop()
        val stopped = api.listQueries.size
        rig.sync.refreshOnForeground()
        delay(100)
        assertEquals("a stopped sync reads nothing", stopped, api.listQueries.size)
    }

    /// An item page that is open refetches its thread when a list read brings
    /// a newer copy of the item: the read at the start of a catch-up brings
    /// the page up to date before the replay reaches the item's marker.
    @Test
    fun aListReadRefetchesTheThreadOfAnOpenItemItBroughtANewerCopyOf() = runBlocking {
        val api = FakeItems()
        val rig = make(api)
        rig.store.upsertItems(listOf(item("open", 1, 5_000), item("same", 2, 5_000), item("closed", 3, 5_000)))
        api.detail("open", item("open", 1, 9_000), emptyList())
        api.detail("same", item("same", 2, 5_000), emptyList())
        api.detail("closed", item("closed", 3, 9_000), emptyList())
        // The journal's copies of "open" and "closed" are newer; "same" is as stored.
        api.listResponses = listOf(
            ItemsPage(listOf(item("open", 1, 9_000), item("same", 2, 5_000), item("closed", 3, 9_000)), null),
        )
        rig.sync.itemPageOpened("open")
        rig.sync.itemPageOpened("same")
        rig.sync.start()
        waitUntil { rig.states.subscriptionCount.value > 0 }
        rig.states.value = SyncConnectionState.CatchingUp
        waitUntil { api.itemCalls == 1 }
        delay(100)
        assertEquals("only the open item with a newer copy", 1, api.itemCalls)
        // A page that closed is no longer refetched.
        rig.sync.itemPageClosed("open")
        api.listResponses = listOf(ItemsPage(listOf(item("open", 1, 12_000)), null))
        rig.sync.refresh(ItemsScope.All)
        delay(100)
        assertEquals(1, api.itemCalls)
        rig.sync.stop()
    }

    /// The list read that brought the newer copy stored it, so the next one
    /// sees nothing newer: a thread refetch that failed is still owed.
    @Test
    fun anOpenItemsThreadIsRefetchedAgainAfterARefetchThatFailed() = runBlocking {
        val api = FakeItems()
        val rig = make(api)
        rig.store.upsertItems(listOf(item("open", 1, 5_000)))
        // No detail yet: the first refetch fails.
        api.listResponses = listOf(ItemsPage(listOf(item("open", 1, 9_000)), null))
        rig.sync.itemPageOpened("open")
        rig.sync.start()
        waitUntil { rig.states.subscriptionCount.value > 0 }
        rig.states.value = SyncConnectionState.CatchingUp
        waitUntil { api.itemCalls == 1 }
        delay(100)
        api.detail("open", item("open", 1, 9_000), emptyList())
        api.listResponses = listOf(ItemsPage(listOf(item("open", 1, 9_000)), null))
        rig.sync.refresh(ItemsScope.All)
        waitUntil { api.itemCalls == 2 }
        delay(150)
        // It succeeded, so the read after that owes nothing.
        api.listResponses = listOf(ItemsPage(listOf(item("open", 1, 9_000)), null))
        rig.sync.refresh(ItemsScope.All)
        delay(150)
        assertEquals(2, api.itemCalls)
        rig.sync.stop()
    }

    /// A list read the catch-up started is cancelled and joined by stop():
    /// nothing it fetched lands after sign-out.
    @Test
    fun stopJoinsTheCatchUpListRead() = runBlocking {
        val api = FakeItems()
        api.listResponses = listOf(ItemsPage(listOf(item("a", 1, 10_000)), null))
        api.blockNextList = true
        val rig = make(api)
        rig.sync.start()
        waitUntil { rig.states.subscriptionCount.value > 0 }
        rig.states.value = SyncConnectionState.CatchingUp
        waitUntil { api.isListGated }
        rig.sync.stop()
        api.releaseListGate()
        delay(150)
        assertTrue("nothing lands after stop", rig.store.items(ItemsScope.All).isEmpty())
    }

    /// A `refreshItem` that lands while another refetch of the same id is in
    /// flight must not return until the store holds the server's thread — it
    /// waits for the in-flight run, which then runs once more.
    @Test
    fun coalescedRefreshItemAwaitsTheInFlightRun() = runBlocking {
        val api = FakeItems()
        api.detail("it_1", item("it_1", 1, 5_000), listOf(TrackerComment("ic_1", "it_1", ItemAuthor.USER, body = "x")))
        val rig = make(api)
        api.blockNextItem = true
        val first = launch(Dispatchers.Default) { rig.sync.refreshItem("it_1") }
        waitUntil { api.isItemGated }
        var secondReturned = false
        val second = launch(Dispatchers.Default) { rig.sync.refreshItem("it_1"); secondReturned = true }
        delay(150)
        assertFalse("the coalesced caller must wait for the in-flight refetch", secondReturned)
        api.releaseItemGate()
        first.join(); second.join()
        assertEquals("the in-flight run repeats once for the coalesced request", 2, api.itemCalls)
        assertEquals(listOf("ic_1"), rig.store.comments("it_1").map { it.id })
    }

    /// `applyItem` lands the item a close/reopen returned so the screen is
    /// honest even if the follow-up refetch fails. A refetch that was ALREADY
    /// in flight when that happened is carrying the pre-mutation snapshot, and
    /// must not put it back: the thread would read as open again right after a
    /// close, and the retry that invites hits a conflict.
    @Test
    fun aRefetchInFlightAcrossAnApplyItemDoesNotPutTheOldSnapshotBack() = runBlocking {
        val api = FakeItems()
        val open = item("it_1", 1, 5_000)
        api.detail("it_1", open, listOf(TrackerComment("ic_1", "it_1", ItemAuthor.USER, body = "x")))
        val rig = make(api)
        api.blockNextItem = true
        val refetch = launch(Dispatchers.Default) { rig.sync.refreshItem("it_1") }
        waitUntil { api.isItemGated }

        // The close's own result, while that GET is still open.
        val closed = open.copy(
            state = ItemState.CLOSED, resolution = ItemResolution.DONE, updatedAt = Instant.ofEpochMilli(9_000),
        )
        rig.sync.applyItem(closed)
        assertEquals(ItemState.CLOSED, rig.store.item("it_1")?.state)

        api.releaseItemGate()
        withTimeout(2_000) { refetch.join() }
        assertEquals(
            "a response produced before the mutation must not overwrite it",
            ItemState.CLOSED, rig.store.item("it_1")?.state,
        )
        assertEquals("and its thread is dropped with it", emptyList<String>(), rig.store.comments("it_1").map { it.id })

        // A refetch that STARTS after the local write is authoritative again.
        rig.sync.refreshItem("it_1")
        assertEquals(ItemState.OPEN, rig.store.item("it_1")?.state)
        assertEquals(listOf("ic_1"), rig.store.comments("it_1").map { it.id })
    }

    @Test
    fun queuedButtonTapIsSentWithItsActionAndTheCommentItAnswers() = runBlocking {
        val api = FakeItems(); api.failComments = true
        val rig = make(api)
        rig.sync.start()
        rig.sync.enqueueComment("it_1", "L1", "Merge", emptyList(), action = "Merge", replyTo = "ic_q")
        waitUntil { rig.store.itemOutboxRows("it_1").firstOrNull()?.attempts == 1 }
        val queued = MatronJson.decodeFromString(ItemsSync.CommentPayload.serializer(), rig.store.itemOutboxRows("it_1").first().payloadJson)
        assertEquals("the tap survives in the outbox row", "Merge" to "ic_q", queued.action to queued.replyTo)
        api.failComments = false
        rig.states.value = SyncConnectionState.Running
        waitUntil { rig.store.itemOutboxPending().isEmpty() }
        assertEquals("the retry carries the tap too", listOf("Merge" to "ic_q", "Merge" to "ic_q"), api.commentTaps)
        // A typed reply carries neither.
        rig.sync.enqueueComment("it_1", "L2", "hello", emptyList())
        waitUntil { api.commentTaps.size == 3 }
        assertEquals(null to null, api.commentTaps.last())
        rig.sync.stop()
    }

    private fun question(body: String = "Deploy the new build?", actions: List<String> = listOf("Go", "Stop")) = TrackerItem(
        id = "it_1", num = 1, kind = ItemKind.QUESTION, awaiting = ItemAwaiting.USER, title = "Deploy", body = body,
        originConvoID = "c1", actions = actions,
    )

    /// Queues an item-level tap on [asked] while offline (the first try
    /// fails), then lets the journal answer with [now] and reconnects.
    private suspend fun tapOfflineThenReconnect(api: FakeItems, rig: Rig, asked: TrackerItem, now: TrackerItem, label: String = "Go") {
        api.failComments = true
        rig.store.upsertItems(listOf(asked))
        rig.sync.start()
        assertTrue(rig.sync.enqueueComment("it_1", "L1", label, emptyList(), action = label))
        waitUntil { rig.store.itemOutboxRows("it_1").firstOrNull()?.attempts == 1 }
        api.detail("it_1", now, emptyList())
        api.failComments = false
        rig.states.value = SyncConnectionState.Running
    }

    @Test
    fun aTapThatWaitedIsSentWhenTheQuestionStillReadsTheSame() = runBlocking {
        val api = FakeItems(); val rig = make(api)
        tapOfflineThenReconnect(api, rig, question(), question())
        waitUntil { rig.store.itemOutboxRows("it_1").isEmpty() }
        assertEquals("the failed try, then the one that landed", 2, api.commentTaps.size)
        rig.sync.stop()
    }

    /// The drain stops at the first reply that does not get through, so the
    /// ones behind it are never tried. They are waiting all the same.
    @Test
    fun repliesBehindOneThatDidNotGetThroughAreWaitingToo() = runBlocking {
        val api = FakeItems(); val rig = make(api)
        api.failComments = true
        rig.store.upsertItems(listOf(question()))
        rig.sync.start()
        assertTrue(rig.sync.enqueueComment("it_1", "L1", "first", emptyList()))
        waitUntil { rig.store.itemOutboxRows("it_1").firstOrNull()?.attempts == 1 }
        assertTrue(rig.sync.enqueueComment("it_1", "L2", "second", emptyList()))
        waitUntil { rig.store.itemOutboxRows("it_1").all { it.lastError != null } }
        val second = rig.store.itemOutboxRows("it_1").single { it.localID == "L2" }
        assertEquals("nothing of it reached the journal", 0, second.attempts)
        rig.sync.stop()
    }

    @Test
    fun aTapThatWaitedIsNotSentWhenTheQuestionChanged() = runBlocking {
        val api = FakeItems(); val rig = make(api)
        tapOfflineThenReconnect(api, rig, question(), question(body = "Delete the old build?"))
        waitUntil { rig.store.itemOutboxRows("it_1").firstOrNull()?.isRejected == true }
        assertEquals(ItemsSync.TAP_CHANGED, rig.store.itemOutboxRows("it_1").single().rejectedReason)
        assertEquals("only the try made offline reached the journal call", 1, api.commentTaps.size)
        // Retry checks again: the old answer still does not go.
        rig.sync.retryComment("L1")
        assertEquals(ItemsSync.TAP_CHANGED, rig.store.itemOutboxRows("it_1").single().rejectedReason)
        assertEquals(1, api.commentTaps.size)
        rig.sync.stop()
    }

    @Test
    fun aTapThatWaitedIsNotSentWhenTheButtonsChanged() = runBlocking {
        val api = FakeItems(); val rig = make(api)
        tapOfflineThenReconnect(api, rig, question(), question(actions = listOf("Go", "Go and notify", "Stop")))
        waitUntil { rig.store.itemOutboxRows("it_1").firstOrNull()?.isRejected == true }
        assertEquals(ItemsSync.TAP_CHANGED, rig.store.itemOutboxRows("it_1").single().rejectedReason)
        assertEquals(1, api.commentTaps.size)
        rig.sync.stop()
    }

    @Test
    fun aTapThatWaitedIsNotSentWhenTheItemWasClosedOrAnswered() = runBlocking {
        val api = FakeItems(); val rig = make(api)
        tapOfflineThenReconnect(api, rig, question(), question().copy(state = ItemState.CLOSED, awaiting = null))
        waitUntil { rig.store.itemOutboxRows("it_1").firstOrNull()?.isRejected == true }
        assertEquals(ItemsSync.TAP_CLOSED, rig.store.itemOutboxRows("it_1").single().rejectedReason)
        assertEquals(1, api.commentTaps.size)
        rig.sync.stop()

        val api2 = FakeItems(); val rig2 = make(api2)
        tapOfflineThenReconnect(api2, rig2, question(), question().copy(awaiting = ItemAwaiting.AGENT))
        waitUntil { rig2.store.itemOutboxRows("it_1").firstOrNull()?.isRejected == true }
        assertEquals(ItemsSync.TAP_ANSWERED, rig2.store.itemOutboxRows("it_1").single().rejectedReason)
        assertEquals(1, api2.commentTaps.size)
        rig2.sync.stop()
    }

    @Test
    fun aSeenTapThatWaitedOnANoticeClosedElsewhereIsDroppedQuietly() = runBlocking {
        val api = FakeItems(); val rig = make(api)
        val notice = question(actions = listOf(TrackerItem.SEEN_ACTION)).copy(kind = ItemKind.NOTICE)
        tapOfflineThenReconnect(api, rig, notice, notice.copy(state = ItemState.CLOSED, awaiting = null), label = TrackerItem.SEEN_ACTION)
        waitUntil { rig.store.itemOutboxRows("it_1").isEmpty() }
        assertEquals(1, api.commentTaps.size)
        rig.sync.stop()
    }

    /// The notice was closed with Seen as its answer (read elsewhere, or by
    /// this tap's own first try): the waiting Seen is dropped, not posted again.
    @Test
    fun aSeenTapThatWaitedOnANoticeAlreadySeenIsNotPostedAgain() = runBlocking {
        val api = FakeItems(); val rig = make(api)
        val notice = question(actions = listOf(TrackerItem.SEEN_ACTION)).copy(kind = ItemKind.NOTICE)
        tapOfflineThenReconnect(
            api, rig, notice, notice.copy(state = ItemState.CLOSED, awaiting = null, chosenAction = TrackerItem.SEEN_ACTION),
            label = TrackerItem.SEEN_ACTION,
        )
        waitUntil { rig.store.itemOutboxRows("it_1").isEmpty() }
        assertEquals(1, api.commentTaps.size)
        rig.sync.stop()
    }

    /// A consent answer still on its way: a second tap is refused, the
    /// caller going away does not stop the first, and stopping the sync does.
    @Test
    fun oneConsentAnswerAtATimeAndStopEndsIt() = runBlocking {
        val api = FakeItems(); val rig = make(api)
        rig.store.upsertItems(listOf(question(actions = listOf("Approve", "Decline")).copy(labels = listOf(TrackerItem.CONSENT_LABEL))))
        rig.sync.start()
        api.blockNextComment = true
        val first = launch(Dispatchers.Default) { runCatching { rig.sync.sendTapNow("it_1", "L1", "Approve") } }
        waitUntil { api.isCommentGated }

        val second = runCatching { rig.sync.sendTapNow("it_1", "L2", "Decline") }.exceptionOrNull()
        assertTrue(second is ItemsSync.TapInFlight)
        assertEquals("Your answer is still being sent.", ItemsSync.consentTapFailure(second!!))

        // The screen that asked goes away: the request itself goes on.
        first.cancel(); first.join()
        assertTrue(api.isCommentGated)
        api.releaseCommentGate()
        waitUntil { api.commentCalls.size == 1 }
        assertEquals(listOf("L1"), api.commentCalls.map { it.second })

        // Signing out ends one that is still in flight before returning.
        api.blockNextComment = true
        val third = launch(Dispatchers.Default) { runCatching { rig.sync.sendTapNow("it_2", "L3", "Approve") } }
        waitUntil { api.isCommentGated }
        rig.sync.stop()
        third.join()
        assertEquals("the stopped request never completed", 1, api.commentCalls.size)
    }

    @Test
    fun aSeenTapThatWaitedOnANoticeThatChangedIsKeptAsFailed() = runBlocking {
        val api = FakeItems(); val rig = make(api)
        val notice = question(actions = listOf(TrackerItem.SEEN_ACTION)).copy(kind = ItemKind.NOTICE)
        tapOfflineThenReconnect(api, rig, notice, notice.copy(body = "Something else happened."), label = TrackerItem.SEEN_ACTION)
        waitUntil { rig.store.itemOutboxRows("it_1").firstOrNull()?.isRejected == true }
        assertEquals(ItemsSync.TAP_CHANGED, rig.store.itemOutboxRows("it_1").single().rejectedReason)
        rig.sync.stop()
    }

    /// The first try reached the journal but its answer was lost. The item
    /// now shows this very answer and no longer waits on the user: the tap
    /// is sent again with the same key, not refused as out of date.
    @Test
    fun aTapWhoseFirstTryLandedIsSentAgainWithTheSameKey() = runBlocking {
        val api = FakeItems(); val rig = make(api)
        tapOfflineThenReconnect(
            api, rig, question(),
            question().copy(state = ItemState.CLOSED, awaiting = null, chosenAction = "Go"),
        )
        waitUntil { rig.store.itemOutboxRows("it_1").isEmpty() }
        assertEquals(2, api.commentTaps.size)
        assertEquals("the same key both times", listOf("L1", "L1"), api.commentCalls.map { it.second })
        rig.sync.stop()
    }

    @Test
    fun aTapOnAFollowUpQuestionIsCheckedAgainstThatComment() = runBlocking {
        val api = FakeItems(); api.failComments = true
        val rig = make(api)
        val asking = TrackerComment("ic_q", "it_1", ItemAuthor.AGENT, body = "Merge now?", actions = listOf("Merge", "Wait"))
        rig.store.upsertItems(listOf(question()))
        rig.store.replaceComments("it_1", listOf(asking))
        rig.sync.start()
        rig.sync.enqueueComment("it_1", "L1", "Merge", emptyList(), action = "Merge", replyTo = "ic_q")
        waitUntil { rig.store.itemOutboxRows("it_1").firstOrNull()?.attempts == 1 }
        api.detail("it_1", question(), listOf(asking.copy(body = "Merge and deploy now?")))
        api.failComments = false
        rig.states.value = SyncConnectionState.Running
        waitUntil { rig.store.itemOutboxRows("it_1").firstOrNull()?.isRejected == true }
        assertEquals(ItemsSync.TAP_CHANGED, rig.store.itemOutboxRows("it_1").single().rejectedReason)
        assertEquals(1, api.commentTaps.size)
        rig.sync.stop()
    }

    @Test
    fun aTapThatWaitedKeepsWaitingWhileTheQuestionCannotBeRead() = runBlocking {
        val api = FakeItems(); api.failComments = true
        val rig = make(api, retryBaseMs = 20)
        rig.store.upsertItems(listOf(question()))
        rig.sync.start()
        rig.sync.enqueueComment("it_1", "L1", "Go", emptyList(), action = "Go")
        // No copy of the item can be fetched: every later pass stops at the check.
        waitUntil { (rig.store.itemOutboxRows("it_1").firstOrNull()?.attempts ?: 0) >= 3 }
        assertEquals("only the first try reached the send", 1, api.commentTaps.size)
        assertFalse(rig.store.itemOutboxRows("it_1").single().isRejected)
        rig.sync.stop()
    }

    @Test
    fun aConsentAnswerIsNeverQueuedAndGoesAtOnceOrNotAtAll() = runBlocking {
        val api = FakeItems(); api.failComments = true
        val rig = make(api)
        rig.store.upsertItems(listOf(question(actions = listOf("Approve", "Decline")).copy(labels = listOf(TrackerItem.CONSENT_LABEL))))
        rig.sync.start()
        assertFalse("the outbox refuses it", rig.sync.enqueueComment("it_1", "L1", "Approve", emptyList(), action = "Approve"))
        assertTrue(rig.store.itemOutboxRows("it_1").isEmpty())

        val offline = runCatching { rig.sync.sendTapNow("it_1", "L2", "Approve") }.exceptionOrNull()
        assertTrue("no connection: it fails now", offline is JournalApiError.Transport)
        assertEquals(ItemsSync.CONSENT_NEEDS_CONNECTION, ItemsSync.consentTapFailure(offline!!))
        assertTrue("and nothing waits to be sent later", rig.store.itemOutboxRows("it_1").isEmpty())

        api.failComments = false
        rig.sync.sendTapNow("it_1", "L3", "Approve")
        assertEquals("Approve" to null, api.commentTaps.last())

        // The journal's answer to a consent tap carries no comment: that is
        // an answer, not a failure.
        api.tapWithoutComment = true
        rig.sync.sendTapNow("it_1", "L4", "Approve")
        assertEquals("L4", api.commentCalls.last().second)
        api.tapWithoutComment = false
        rig.sync.sendTapNow("it_1", "L3", "Approve")
        assertEquals("L3", api.commentCalls.last().second)
        assertTrue(rig.store.itemOutboxRows("it_1").isEmpty())
        rig.sync.stop()
    }

    @Test
    fun queuedMultiSelectAnswerSurvivesTheOutboxAndIsSentAsSelected() = runBlocking {
        val api = FakeItems(); api.failComments = true
        val rig = make(api)
        rig.sync.start()
        rig.sync.enqueueComment("it_1", "L1", "Docs, Search", emptyList(), replyTo = "ic_q", selected = listOf("Docs", "Search"))
        waitUntil { rig.store.itemOutboxRows("it_1").firstOrNull()?.attempts == 1 }
        val queued = MatronJson.decodeFromString(ItemsSync.CommentPayload.serializer(), rig.store.itemOutboxRows("it_1").first().payloadJson)
        assertEquals(listOf("Docs", "Search"), queued.selected)
        assertEquals("ic_q", queued.replyTo); assertNull(queued.action)
        api.failComments = false
        rig.states.value = SyncConnectionState.Running
        waitUntil { rig.store.itemOutboxPending().isEmpty() }
        assertEquals("the retry carries the answer too", listOf(listOf("Docs", "Search"), listOf("Docs", "Search")), api.commentSelections)
        assertEquals(null to "ic_q", api.commentTaps.last())
        // A row queued before multi-select existed decodes with none.
        val old = MatronJson.decodeFromString(ItemsSync.CommentPayload.serializer(), """{"body":"Merge","action":"Merge","replyTo":"ic_q"}""")
        assertNull(old.selected)
        rig.sync.stop()
    }

    @Test
    fun anInviteAskApproveHandsOverTheLinkAndTheAskItAnswered() = runBlocking {
        val api = FakeItems(); api.inviteAnswer = "matron://contact?v=1" to "ia_1"
        val rig = make(api)
        val received = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String?>>()
        rig.sync.onInviteLink = { link, askId -> received.add(link to askId) }
        rig.sync.start()
        rig.sync.enqueueComment("it_1", "L1", "Approve", emptyList(), action = "Approve")
        waitUntil { received.isNotEmpty() }
        assertEquals(listOf("matron://contact?v=1" to "ia_1"), received.toList())
        rig.sync.stop()
    }

    @Test
    fun outboxDrainsOnRunningAndDeletesOnSuccess() = runBlocking {
        val api = FakeItems(); api.failComments = true
        val rig = make(api)
        rig.sync.start()
        rig.sync.enqueueComment("it_1", "L1", "hello", emptyList())
        waitUntil { rig.store.itemOutboxRows("it_1").firstOrNull()?.attempts == 1 }
        api.failComments = false
        rig.states.value = SyncConnectionState.Running
        waitUntil { rig.store.itemOutboxPending().isEmpty() }
        assertEquals("idempotency key = local id on every attempt", listOf("L1", "L1"), api.commentCalls.map { it.second })
        assertEquals(ItemAwaiting.AGENT, rig.store.item("it_1")?.awaiting)
        assertEquals("the posted comment is kept locally", listOf("ic_srv"), rig.store.comments("it_1").map { it.id })
        rig.sync.stop()
    }

    /// A failed drain schedules exactly one delayed retry; `Running` is never
    /// yielded here, so the outbox draining is proof the retry timer did it.
    /// The exact count guards against a self-cancelling retry storm.
    @Test
    fun failedDrainSchedulesBackoffRetry() = runBlocking {
        val api = FakeItems(); api.failComments = true
        val rig = make(api, retryBaseMs = 50)
        rig.sync.start()
        rig.sync.enqueueComment("it_1", "L1", "hello", emptyList())
        waitUntil { rig.store.itemOutboxRows("it_1").firstOrNull()?.attempts == 1 }
        api.failComments = false
        waitUntil { rig.store.itemOutboxPending().isEmpty() }
        assertEquals("exactly one original attempt + one retry-delivered attempt", 2, api.commentCalls.size)
        assertEquals(ItemAwaiting.AGENT, rig.store.item("it_1")?.awaiting)
        rig.sync.stop()
    }

    @Test
    fun repeatedCursorTruncatesPaginationAndLeavesWatermarkUnset() = runBlocking {
        val api = FakeItems()
        val looping = ItemsPage(listOf(item("a", 1, 10_000)), "loop")
        api.listResponses = listOf(looping, looping, looping)
        val rig = make(api)
        rig.sync.refresh(ItemsScope.All)
        assertNull("a truncated pagination run must not persist a watermark", rig.store.itemsWatermark(ItemsScope.All))
        assertEquals("stops as soon as the SAME cursor repeats", 2, api.listQueries.size)
    }

    @Test
    fun drainWaitsForSupportBeforeAttemptingRows() = runBlocking {
        val api = FakeItems(); api.listError = JournalApiError.NotFound
        val rig = make(api)
        rig.sync.refresh(ItemsScope.All)
        assertFalse(rig.sync.isSupported.value)
        rig.store.itemOutboxInsert(outboxRow("L1", "it_1", "x"))
        rig.sync.drainOutbox()
        assertEquals("no attempt is made while unsupported", 0, rig.store.itemOutboxRows("it_1").first().attempts)
        assertEquals(0, api.commentCalls.size)
        assertEquals(1, rig.store.itemOutboxPending().size)
    }

    /// A successful refresh — the thing that flips `isSupported` true — must
    /// itself resume a paused drain, not just publish the flag.
    @Test
    fun refreshDrainsOutboxOnceSupportIsProven() = runBlocking {
        val api = FakeItems(); api.listError = JournalApiError.NotFound
        val rig = make(api)
        rig.sync.refresh(ItemsScope.All)
        rig.sync.enqueueComment("it_1", "L1", "hello", emptyList())
        assertEquals(listOf("L1"), rig.store.itemOutboxPending().map { it.localID })
        assertEquals("the drain never attempted the row while unsupported", 0, api.commentCalls.size)
        api.listError = null
        rig.sync.refresh(ItemsScope.All)
        waitUntil { rig.store.itemOutboxPending().isEmpty() }
        assertEquals(1, api.commentCalls.size)
        assertEquals(ItemAwaiting.AGENT, rig.store.item("it_1")?.awaiting)
    }

    @Test
    fun notFoundOnOutboxWriteIsRetryableNotPoison() = runBlocking {
        val api = FakeItems()
        api.commentError("it_1", JournalApiError.NotFound)
        val rig = make(api)
        rig.store.itemOutboxInsert(outboxRow("L1", "it_1", "x"))
        rig.sync.drainOutbox()
        assertEquals("404 is retryable: the row survives with a bumped attempt count", 1, rig.store.itemOutboxRows("it_1").first().attempts)
        assertEquals(1, api.commentCalls.size)
        rig.sync.stop()
    }

    @Test
    fun authRejectionPausesWithoutDeletingCountingOrRetrying() = runBlocking {
        val api = FakeItems()
        api.commentError("it_1", JournalApiError.Unauthenticated)
        val rig = make(api, retryBaseMs = 50)
        rig.store.itemOutboxInsert(outboxRow("L1", "it_1", "x"))
        rig.sync.drainOutbox()
        assertEquals("an auth rejection must not count as an attempt", 0, rig.store.itemOutboxRows("it_1").first().attempts)
        assertEquals(1, api.commentCalls.size)
        delay(300)
        assertEquals("no backoff retry is scheduled on a pause", 1, api.commentCalls.size)
        assertEquals("the row is left queued, not deleted", 1, rig.store.itemOutboxPending().size)
    }

    /// A reply the journal refuses does not block the queue, and is not
    /// dropped either: it stays in the outbox, marked refused with the
    /// reason, out of every later drain.
    @Test
    fun poisonRowIsSkippedNotBlockingQueue() = runBlocking {
        val api = FakeItems()
        api.commentError("it_bad", JournalApiError.Http(400, "bad_request"))
        val rig = make(api)
        rig.store.itemOutboxInsert(outboxRow("L1", "it_bad", "bad", 0))
        rig.store.itemOutboxInsert(outboxRow("L2", "it_good", "ok", 1))
        rig.sync.drainOutbox()
        waitUntil { rig.store.itemOutboxPending().isEmpty() }
        assertEquals(listOf("it_bad", "it_good"), api.commentCalls.map { it.first })
        assertEquals(1, api.commentCalls.count { it.first == "it_bad" })
        val kept = rig.store.itemOutboxRows("it_bad").single()
        assertEquals("L1", kept.localID)
        assertEquals("no message or reason: the bare status", "The server refused it (HTTP 400).", kept.rejectedReason)
        assertEquals("the reply's words are still there", "bad", MatronJson.decodeFromString(ItemsSync.CommentPayload.serializer(), kept.payloadJson).body)
        rig.sync.drainOutbox()
        rig.sync.drainOutbox()
        assertEquals("a refused row is never sent again on its own", 1, api.commentCalls.count { it.first == "it_bad" })
    }

    /// A new item the journal refuses is kept as failed, with the reason,
    /// for the user to retry or discard: never deleted behind their back.
    @Test
    fun aRefusedNewItemIsKeptAsFailedUntilRetriedOrDiscarded() = runBlocking {
        val api = FakeItems()
        api.createError = JournalApiError.Http(400, "bad_request")
        val rig = make(api)
        val new = NewItem(kind = ItemKind.TASK, title = "Do X", body = "", attachments = emptyList(), convoID = "c1")
        assertTrue(rig.sync.enqueueCreate("L1", new))
        waitUntil { rig.store.itemOutboxRow("L1")?.isRejected == true }
        val kept = rig.store.itemOutboxRow("L1")!!
        assertEquals("The server refused it (HTTP 400).", kept.rejectedReason)
        assertEquals("Do X", MatronJson.decodeFromString(ItemsSync.CreatePayload.serializer(), kept.payloadJson).title)
        assertFalse("it waits on the user, not on a connection", rig.sync.hasPendingOutbox())

        // Retry sends it again; this time the journal takes it.
        api.createError = null
        rig.sync.retryComment("L1")
        waitUntil { rig.store.itemOutboxRow("L1") == null }
        assertEquals(1, api.createCalls)

        // Discard removes a refused one for good.
        api.createError = JournalApiError.Http(400, "bad_request")
        assertTrue(rig.sync.enqueueCreate("L2", new))
        waitUntil { rig.store.itemOutboxRow("L2")?.isRejected == true }
        rig.sync.discardComment("L2")
        assertNull(rig.store.itemOutboxRow("L2"))
        rig.sync.stop()
    }

    /// What a background wake asks before draining: queued rows count,
    /// and the drain it then runs empties them.
    @Test
    fun theItemOutboxReportsWhatIsStillToSendAndADrainEmptiesIt() = runBlocking {
        val api = FakeItems(); api.failComments = true
        val rig = make(api)
        assertFalse(rig.sync.hasPendingOutbox())
        rig.sync.enqueueComment("it_1", "L1", "written offline", emptyList())
        assertTrue(rig.sync.hasPendingOutbox())
        api.failComments = false
        rig.sync.drainOutbox()
        assertFalse(rig.sync.hasPendingOutbox())
        assertEquals("L1", api.commentCalls.last().second)
        rig.sync.stop()
    }

    /// A 409 on a reply (a closed item, say) is a refusal like any other 4xx:
    /// kept, not dropped.
    @Test
    fun conflictOnAReplyKeepsItAsRefused() = runBlocking {
        val api = FakeItems()
        api.commentError("it_1", JournalApiError.Conflict)
        val rig = make(api)
        rig.sync.enqueueComment("it_1", "L1", "hello", emptyList())
        assertEquals("The server refused it (HTTP 409).", rig.store.itemOutboxRows("it_1").single().rejectedReason)
        assertTrue(rig.store.itemOutboxPending().isEmpty())
        rig.sync.stop()
    }

    /// A tap the journal will not take unsigned (it became step-up after it
    /// was queued) is refused with the reason, never left pausing the whole
    /// outbox: a later reply still goes.
    @Test
    fun anUnsignedStepUpTapIsRefusedAndTheQueueGoesOn() = runBlocking {
        val api = FakeItems()
        api.commentError("it_1", JournalApiError.ApprovalRequired)
        val rig = make(api)
        rig.sync.enqueueComment("it_1", "L1", "Go", emptyList(), action = "Go")
        assertEquals(
            "This answer needs a signature from your approval key. Tap the button again to approve it.",
            rig.store.itemOutboxRows("it_1").single().rejectedReason,
        )
        rig.sync.enqueueComment("it_2", "L2", "hello", emptyList())
        waitUntil { api.commentCalls.any { it.first == "it_2" } }
        assertEquals(
            "The approval signature was refused.",
            ItemsSync.rejectionReason(JournalApiError.ApprovalInvalid("signature")),
        )
        rig.sync.stop()
    }

    /// The refusal's own words win: the response's `message`; else the
    /// too-many-attachments code in words; else its `reason`.
    @Test
    fun rejectionReasonPrefersTheResponsesMessageThenItsReason() {
        assertEquals(
            "Comments carry at most 20 attachments.",
            ItemsSync.rejectionReason(
                JournalApiError.Http(400, "x", code = "too_many_attachments", bodyMessage = "Comments carry at most 20 attachments.", max = 20),
            ),
        )
        assertEquals(
            "Too many attachments on one comment — the server takes at most 12.",
            ItemsSync.rejectionReason(JournalApiError.Http(400, "too_many_attachments", code = "too_many_attachments", max = 12)),
        )
        assertEquals(
            "Too many attachments on one comment — the server takes at most 20.",
            ItemsSync.rejectionReason(JournalApiError.Http(400, "too_many_attachments", code = "too_many_attachments")),
        )
        assertEquals(
            "a bare error code is not words: the generic path",
            "The server refused it (HTTP 400).",
            ItemsSync.rejectionReason(JournalApiError.Http(400, "invalid_actions", code = "invalid_actions")),
        )
        assertEquals("invalid_attachment_ref", ItemsSync.rejectionReason(JournalApiError.Http(400, "bad_request", reason = "invalid_attachment_ref")))
        assertEquals("The server refused it (HTTP 422).", ItemsSync.rejectionReason(JournalApiError.Http(422, "bad_request", bodyMessage = "  ")))
    }

    private fun attachments(count: Int) = (1..count).map { TrackerAttachment(blobRef = "b$it", mime = "image/png", name = "f$it.png", size = 1) }

    /// More attachments than the journal takes on one comment go out as
    /// several comments of at most [ATTACHMENTS_MAX] each, in order, with the
    /// typed text on the first only and a key of their own each.
    @Test
    fun aReplyPastTheAttachmentLimitIsSentAsSeveralCommentsInOrder() = runBlocking {
        val api = FakeItems()
        val rig = make(api)
        assertTrue(rig.sync.enqueueComment("it_1", "L1", "here they are", attachments(42)))
        waitUntil { api.commentSends.size == 3 && rig.store.itemOutboxRows("it_1").isEmpty() }
        val sends = api.commentSends
        assertEquals(listOf("L1", "L1-002", "L1-003"), sends.map { it.first })
        assertEquals(listOf("here they are", "", ""), sends.map { it.second })
        assertEquals(listOf(20, 20, 2), sends.map { it.third.size })
        assertEquals("every attachment, once, in the order picked", attachments(42).map { it.blobRef }, sends.flatMap { it.third })
        rig.sync.stop()
    }

    /// Exactly the limit is one comment; so is a reply with no attachments.
    @Test
    fun commentPartsSplitOnlyPastTheLimit() {
        assertEquals(1, ItemsSync.commentParts("x", attachments(ATTACHMENTS_MAX)).size)
        assertEquals(listOf(ItemsSync.CommentPayload("x")), ItemsSync.commentParts("x", emptyList()))
        val parts = ItemsSync.commentParts("x", attachments(ATTACHMENTS_MAX + 1))
        assertEquals(listOf(ATTACHMENTS_MAX, 1), parts.map { it.attachments.size })
        assertEquals(listOf("x", ""), parts.map { it.body })
        // Ten or more parts still sort in order (zero-padded suffixes).
        val ids = (0 until 12).map { ItemsSync.partLocalID("L", it) }
        assertEquals(ids, ids.sorted())
    }

    /// The parts are queued together, in order, before the drain sends any:
    /// offline, both wait in the outbox.
    @Test
    fun theQueuedPartsOfAReplyKeepTheirOrderWhileOffline() = runBlocking {
        val api = FakeItems(); api.failComments = true
        val rig = make(api)
        rig.sync.start()
        rig.sync.enqueueComment("it_1", "L1", "hi", attachments(25))
        val rows = rig.store.itemOutboxRows("it_1")
        assertEquals(listOf("L1", "L1-002"), rows.map { it.localID })
        assertEquals(listOf(20, 5), rows.map { MatronJson.decodeFromString(ItemsSync.CommentPayload.serializer(), it.payloadJson).attachments.size })
        rig.sync.stop()
    }

    /// Retry puts a refused reply back in the drain and sends it now; Discard
    /// takes it away. Neither touches anything else in the outbox.
    @Test
    fun retrySendsARefusedReplyAgainAndDiscardRemovesIt() = runBlocking {
        val api = FakeItems()
        api.commentError("it_1", JournalApiError.Http(400, "bad_request"))
        val rig = make(api)
        rig.sync.enqueueComment("it_1", "L1", "first", emptyList())
        rig.sync.enqueueComment("it_1", "L2", "second", emptyList())
        assertEquals(listOf("L1", "L2"), rig.store.itemOutboxRows("it_1").filter { it.isRejected }.map { it.localID })

        api.clearCommentError("it_1")
        rig.sync.retryComment("L1")
        waitUntil { rig.store.itemOutboxRows("it_1").map { it.localID } == listOf("L2") }
        assertEquals("L1 went again, once; L2 stayed put", listOf("L1", "L2", "L1"), api.commentSends.map { it.first })
        assertTrue("still refused until the user says otherwise", rig.store.itemOutboxRows("it_1").single().isRejected)

        rig.sync.discardComment("L2")
        assertTrue(rig.store.itemOutboxRows("it_1").isEmpty())
        assertEquals(3, api.commentSends.size)
        rig.sync.stop()
    }

    /// Discard acts only on a refused reply: not on one queued to send, not on
    /// one being posted right now (it still lands), and not after stop.
    @Test
    fun discardOnlyRemovesARefusedReply() = runBlocking {
        val api = FakeItems()
        val rig = make(api)
        // Queued, not refused (offline): Discard leaves it.
        api.failComments = true
        rig.sync.enqueueComment("it_1", "L1", "queued", emptyList())
        rig.sync.discardComment("L1")
        assertEquals(listOf("L1"), rig.store.itemOutboxRows("it_1").map { it.localID })

        // Being posted right now (a Retry in flight): Discard leaves it, and the send lands.
        api.failComments = false
        api.blockNextComment = true
        val retry = launch(Dispatchers.Default) { rig.sync.retryComment("L1") }
        waitUntil { api.isCommentGated }
        rig.sync.discardComment("L1")
        assertEquals(listOf("L1"), rig.store.itemOutboxRows("it_1").map { it.localID })
        api.releaseCommentGate()
        retry.join()
        waitUntil { rig.store.itemOutboxRows("it_1").isEmpty() }
        assertEquals("ic_srv", rig.store.comments("it_1").single().id)

        // Refused, but the sync has stopped (signing out): left for the wipe.
        api.commentError("it_2", JournalApiError.Http(400, "bad_request"))
        rig.sync.enqueueComment("it_2", "L2", "refused", emptyList())
        assertTrue(rig.store.itemOutboxRows("it_2").single().isRejected)
        rig.sync.stop()
        rig.sync.discardComment("L2")
        assertEquals(listOf("L2"), rig.store.itemOutboxRows("it_2").map { it.localID })
    }

    /// A refused row carrying more than the limit (queued before replies were
    /// split) is re-split on Retry rather than sent as it stands again.
    @Test
    fun retryReSplitsARefusedReplyCarryingTooManyAttachments() = runBlocking {
        val api = FakeItems()
        val rig = make(api)
        val payload = MatronJson.encodeToString(ItemsSync.CommentPayload.serializer(), ItemsSync.CommentPayload("lots", attachments(30)))
        rig.store.itemOutboxInsert(
            ItemOutboxEntity("L1", "it_1", ItemOutboxEntity.OP_COMMENT, payload, 5, 1, null, rejectedReason = "The server refused it (HTTP 400)."),
        )
        rig.sync.drainOutbox()
        assertTrue("a refused row is not drained", api.commentSends.isEmpty())
        rig.sync.retryComment("L1")
        waitUntil { rig.store.itemOutboxRows("it_1").isEmpty() }
        assertEquals(listOf("L1", "L1-002"), api.commentSends.map { it.first })
        assertEquals(listOf("lots", ""), api.commentSends.map { it.second })
        assertEquals(listOf(20, 10), api.commentSends.map { it.third.size })
        rig.sync.stop()
    }

    @Test
    fun commentSurvivesEvenWhenFollowUpRefreshItemFails() = runBlocking {
        val api = FakeItems() // no `detail` entry ⇒ the follow-up GET /items/:id 404s
        val rig = make(api)
        rig.store.itemOutboxInsert(outboxRow("L1", "it_1", "x"))
        rig.sync.drainOutbox()
        assertTrue(rig.store.itemOutboxPending().isEmpty())
        assertEquals("the server's comment stays visible despite the failed refetch", listOf("ic_srv"), rig.store.comments("it_1").map { it.id })
    }

    @Test
    fun stopAbortsInFlightDrainWithoutWriting() = runBlocking {
        val api = FakeItems()
        api.blockNextComment = true
        val rig = make(api)
        rig.sync.start()
        rig.store.itemOutboxInsert(outboxRow("L1", "it_1", "x"))
        val drain = launch(Dispatchers.Default) { rig.sync.drainOutbox() }
        waitUntil { api.isCommentGated }
        rig.sync.stop()
        api.releaseCommentGate()
        withTimeout(2_000) { drain.join() }
        assertEquals("the row is left exactly as it was", listOf("L1"), rig.store.itemOutboxPending().map { it.localID })
        assertEquals(0, rig.store.itemOutboxRows("it_1").first().attempts)
        assertTrue("nothing lands after stop()", rig.store.comments("it_1").isEmpty())
    }

    /// A per-item refetch in flight at `stop()` never writes after `stop()`
    /// returns (Bugbot, #71): the job is cancelled and joined like a refresh.
    @Test
    fun stopCancelsAnInFlightRefetchSoItsDataNeverLands() = runBlocking {
        val api = FakeItems()
        api.detail("it_1", item("it_1", 1, 5_000), listOf(TrackerComment("ic_1", "it_1", ItemAuthor.USER, body = "x")))
        api.blockNextItem = true
        val rig = make(api)
        rig.sync.start()
        val refetch = launch(Dispatchers.Default) { rig.sync.refreshItem("it_1") }
        waitUntil { api.isItemGated }
        withTimeout(2_000) { rig.sync.stop() }
        api.releaseItemGate()
        withTimeout(2_000) { refetch.join() }
        assertNull("nothing lands after stop()", rig.store.item("it_1"))
        assertTrue(rig.store.comments("it_1").isEmpty())
    }

    /// The harder shape: the refetch's network call has already returned by
    /// the time `stop()` runs (it can't observe cancellation any more).
    /// `stop()` must WAIT for it, and the resumed refetch must not write.
    @Test
    fun stopWaitsForARefetchPastItsNetworkCallAndItStillWritesNothing() = runBlocking {
        val api = FakeItems()
        api.detail("it_1", item("it_1", 1, 5_000), emptyList())
        api.blockNextItemUncancellable = true
        val rig = make(api)
        rig.sync.start()
        val refetch = launch(Dispatchers.Default) { rig.sync.refreshItem("it_1") }
        waitUntil { api.isItemGated }
        var stopped = false
        val stop = launch(Dispatchers.Default) { rig.sync.stop(); stopped = true }
        delay(200)
        assertFalse("stop() must not return while a refetch can still write", stopped)
        api.releaseItemGate()
        withTimeout(2_000) { stop.join(); refetch.join() }
        assertNull("the resumed refetch saw `stopped` and wrote nothing", rig.store.item("it_1"))
    }

    /// The background drain `enqueueCreate` kicks (and never awaits) is
    /// cancelled and joined by `stop()` too.
    @Test
    fun stopCancelsTheBackgroundDrainAnEnqueueCreateStarted() = runBlocking {
        val api = FakeItems()
        api.blockNextCreate = true
        val rig = make(api)
        rig.sync.refresh(ItemsScope.All) // proves support so the drain attempts the row
        assertTrue(rig.sync.enqueueCreate("L1", NewItem(kind = ItemKind.TASK, title = "T", convoID = "c1")))
        waitUntil { api.isCreateGated }
        withTimeout(2_000) { rig.sync.stop() }
        api.releaseCreateGate()
        delay(100)
        assertEquals("the row is left queued, untouched", listOf("L1"), rig.store.itemOutboxPending().map { it.localID })
        assertNull("the create's result never lands after stop()", rig.store.item("it_new"))
    }

    @Test
    fun enqueueAfterStopDoesNotInsertIntoOutbox() = runBlocking {
        val api = FakeItems()
        val rig = make(api)
        rig.sync.start()
        rig.sync.stop()
        rig.sync.enqueueComment("it_1", "L1", "hello", emptyList())
        assertFalse(rig.sync.enqueueCreate("L2", NewItem(kind = ItemKind.TASK, title = "T", convoID = "c1")))
        assertTrue(rig.store.itemOutboxPending().isEmpty())
    }

    @Test
    fun enqueueCreateReturnsBeforeTheBackgroundDrainCompletes() = runBlocking {
        val api = FakeItems()
        api.blockNextCreate = true
        val rig = make(api)
        rig.sync.refresh(ItemsScope.All) // proves support so the drain attempts the row
        val queued = withTimeout(2_000) { rig.sync.enqueueCreate("L1", NewItem(kind = ItemKind.TASK, title = "Do X", body = "why", convoID = "c1")) }
        assertTrue(queued)
        assertEquals("durably queued before the network round-trip finishes", listOf("L1"), rig.store.itemOutboxPending().map { it.localID })
        waitUntil { api.isCreateGated }
        api.releaseCreateGate()
        waitUntil { rig.store.itemOutboxPending().isEmpty() }
        assertEquals("Do X", rig.store.item("it_new")?.title)
    }
}
