package chat.matron.android.journal

import chat.matron.android.events.ItemMarkerEvent
import chat.matron.android.journal.db.ItemOutboxEntity
import chat.matron.android.models.ItemKind
import chat.matron.android.models.ItemState
import chat.matron.android.models.ItemsScope
import chat.matron.android.models.MatronDebug
import chat.matron.android.models.SyncConnectionState
import chat.matron.android.models.TrackerAttachment
import chat.matron.android.models.TrackerItem
import java.time.Instant
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/// What a [ItemsSync.refresh] pass actually did. The refresh swallows its own
/// failures — it drives a banner, not a `throws` — which is right for a
/// banner and wrong for anything that reads the store afterwards and draws a
/// conclusion from a miss, so the outcome is reported too.
sealed interface ItemsRefreshOutcome {
    /// The list was fetched (possibly truncated by the page cap) and the
    /// store is up to date as far as this pass got.
    data object Succeeded : ItemsRefreshOutcome

    /// The journal has no tracker routes (404). Not a transport fault: the
    /// server answered, and `isSupported` is now false.
    data object Unsupported : ItemsRefreshOutcome

    /// `stop()` landed mid-pass (sign-out / teardown), so the run was
    /// abandoned before writing.
    data object Stopped : ItemsRefreshOutcome

    /// The fetch (or a store write inside it) threw; [message] is what the
    /// user is shown.
    data class Failed(val message: String) : ItemsRefreshOutcome
}

/// The tracker sync surface the view models depend on, as an interface so
/// tests fake it. [ItemsSync] implements it.
interface ItemsSyncing {
    suspend fun refresh(scope: ItemsScope): ItemsRefreshOutcome
    suspend fun refreshItem(id: String)

    /// An item page for [id] came on screen. While it is open, a list read
    /// that brings a newer copy of the item refetches its thread at once:
    /// the read at the start of a catch-up, or on return to the front, then
    /// brings the page up to date before the replay reaches the item's
    /// marker. Pair with [itemPageClosed].
    fun itemPageOpened(id: String) {}

    /// The item page for [id] went away (see [itemPageOpened]).
    fun itemPageClosed(id: String) {}

    /// Writes an item the server has just handed back (a close, a reopen)
    /// straight into the local cache. [refreshItem] is the only other way in
    /// and it swallows every failure by design — so a mutation that succeeds
    /// on the journal and is then followed by a refetch that doesn't would
    /// leave the local copy stale, showing an item as open after it was
    /// closed. Landing the returned item first makes the local state honest
    /// whatever the refetch does.
    suspend fun applyItem(item: TrackerItem)

    /// Writes a tap the journal has just taken, posted directly rather than
    /// through the outbox (a signed step-up tap): the item, the tap's
    /// comment, and the asking comment's choice, in one write, as a drained
    /// outbox row lands. The refetch that follows can fail.
    /// [link] and [askId] are an invite ask's one-time link, shown as a
    /// drained tap's is.
    suspend fun applyTapResult(
        item: TrackerItem,
        comment: chat.matron.android.models.TrackerComment?,
        link: String? = null,
        askId: String? = null,
    ) = applyItem(item)
    /// [action] + [replyTo] make the comment a tap on one of the buttons the
    /// comment [replyTo] offers (see [ItemsProviding.commentItem]). Returns
    /// whether the outbox insert itself succeeded, like [enqueueCreate].
    ///
    /// A reply with more than [ATTACHMENTS_MAX] attachments is queued as
    /// several comments of at most that many each, in order, with [body] on
    /// the first only ([ItemsSync.commentParts]).
    suspend fun enqueueComment(
        itemID: String,
        localID: String,
        body: String,
        attachments: List<TrackerAttachment>,
        action: String? = null,
        replyTo: String? = null,
        /// The user's own cancelled reply this one is the edited version of:
        /// the journal records it, and every app shows the edit in its place.
        replaces: String? = null,
        /// An answer to a multi-select question: every label ticked, sent
        /// as `selected` (never with [action]), with [replyTo] as for a tap.
        selected: List<String>? = null,
    ): Boolean

    /// Sends one tap on an item's own button now, never through the outbox:
    /// the answer to a consent request, which must not wait on disk for a
    /// connection and be sent later. Throws what the journal call throws
    /// (a transport error with no connection); nothing is kept for a retry.
    suspend fun sendTapNow(itemID: String, localID: String, label: String) {
        throw UnsupportedOperationException("This answer can't be sent from here.")
    }

    /// Returns whether the outbox insert itself succeeded — `false` when the
    /// sync is stopped or the local write throws. `true` means only that the
    /// row is durably queued; delivery is a separate, unawaited background
    /// drain.
    suspend fun enqueueCreate(localID: String, new: NewItem): Boolean

    /// The user's Retry on a queued reply, normally one the journal refused:
    /// it goes back into the drain and is sent now. A refused reply carrying
    /// more than [ATTACHMENTS_MAX] attachments is re-split first.
    suspend fun retryComment(localID: String)

    /// The user's Discard on a queued reply the journal refused: it leaves
    /// the outbox and the thread. Only a refused reply: one that is queued to
    /// send (or being sent right now) is left alone, as is everything once
    /// the sync has stopped.
    suspend fun discardComment(localID: String)

    /// `false` once a `GET /items` has answered 404 (a journal predating the
    /// tracker); back to `true` on the next successful fetch. Starts `true`
    /// rather than flashing an "unsupported" state before the first probe.
    val isSupported: StateFlow<Boolean>
}

/// Keeps the local tracker cache fresh (spec: Apps → ItemsSync). Three
/// triggers refetch: a marker event for an item (refetch that item), a
/// panel open / explicit refresh (since-watermark list), and a reconnect
/// (same). An item outbox holds comments and creates written offline and
/// drains whenever the connection is running. Ported from matron-apple's
/// `ItemsSync` actor.
///
/// The Swift original is an actor; here the bookkeeping (in-flight maps,
/// drain flags, the retry job) is confined by one monitor [lock] whose
/// critical sections never suspend — the same shape as `JournalSyncEngine`.
class ItemsSync(
    private val api: ItemsProviding,
    private val store: JournalStore,
    private val markers: () -> Flow<Pair<String, ItemMarkerEvent>>,
    private val connectionStates: () -> Flow<SyncConnectionState>,
    /// Base delay for the outbox retry backoff (`min(60s, retryBase × 2^attempts)`).
    /// Overridable so tests can bound the wait.
    private val retryBaseMs: Long = 2_000,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ItemsSyncing {
    private val scope = CoroutineScope(dispatcher + SupervisorJob())
    private val lock = Any()

    // Guarded by `lock`.
    private var markerJob: Job? = null
    private var stateJob: Job? = null
    /// Scheduled after a retryable drain failure; cancelled by [stop] and by
    /// any fresh drain trigger, since a fresh trigger supersedes whatever
    /// backoff was pending.
    private var retryJob: Job? = null
    /// Drain re-entrancy: a loop rather than a plain guard so an enqueue that
    /// lands mid-drain is never lost — it sets [drainRequested] and the
    /// running drain loops once more before releasing [draining]. Only
    /// honored when the just-finished pass was clean: a re-request during a
    /// FAILED pass does not immediately retry (that would hammer a dead
    /// network); the scheduled backoff handles that instead.
    private var draining = false
    private var drainRequested = false
    /// Per-item refetch coalescing: a marker event and the drain's own inline
    /// `refreshItem` after a successful comment can race for the same item
    /// id. Rather than let two concurrent GETs land their `replaceComments`
    /// out of order, a refetch already in flight for an id just notes that
    /// another pass is wanted and then AWAITS that run (callers such as the
    /// detail view model take "refreshItem returned" to mean "the store now
    /// holds the server's thread"); the in-flight run repeats once more.
    private val inFlightRefetches = mutableMapOf<String, Job>()
    private val refetchAgain = mutableSetOf<String>()
    /// Counts the local writes [applyItem] has made per item id — an item the
    /// server handed straight back after a mutation, which is newer than
    /// anything a GET issued before it can report. A refetch reads this
    /// counter before its request and again when the response lands, and
    /// drops the response if it moved: that response was produced before the
    /// mutation, so writing it would put the pre-mutation snapshot back over
    /// the newer local truth — the thread would read as open again right
    /// after a close, and the retry that invites hits a conflict. Dropping is
    /// safe because the mutation's own `refreshItem` is what set
    /// [refetchAgain], so the run loops once more and fetches the real
    /// post-mutation state.
    private val localItemWrites = mutableMapOf<String, Int>()
    /// Per-SCOPE list-refresh coalescing: a reconnect and a panel open landing
    /// together must not each run their own full paginated GET over the same
    /// rows. Concurrent callers await the run already in flight for that
    /// scope. Deliberately no `refetchAgain`-style repeat: a joiner wants
    /// "the list, freshly fetched", not "a fetch that started after I asked".
    private val inFlightRefreshes = mutableMapOf<ItemsScope, Deferred<ItemsRefreshOutcome>>()
    /// Every drain pass runs as its own job here (callers join it), so
    /// [stop] can cancel and await a drain the same way it does a refresh —
    /// including the background one `enqueueCreate` kicks and never awaits.
    private val drainJobs = mutableSetOf<Job>()
    /// Items named by markers and not yet refetched, oldest first. Markers
    /// waiting for the same item share one refetch: a reconnect replays each
    /// marker the device missed, often several for one item.
    private val pendingRefetches = LinkedHashSet<String>()
    /// Item pages on screen, by item id, counted: two screens can show one item.
    private val openItemPages = mutableMapOf<String, Int>()
    /// Open items a list read brought a newer copy of, until a refetch of
    /// the thread has succeeded: one that failed is tried again by the next
    /// list read, which no longer sees a newer copy.
    private val threadsOwed = mutableSetOf<String>()
    /// Counts the list reads that brought a newer copy of an item, by id. A
    /// thread refetch that began before the latest of them may hold the
    /// older thread, so only one that began after it settles what is owed.
    /// Kept when the page closes: a refetch still out must not see the
    /// count return to the value it started from.
    private val newerCopies = mutableMapOf<String, Int>()
    /// The workers taking [pendingRefetches], at most [REFETCH_WIDTH] at once,
    /// so a new item's refetch does not wait behind every other one.
    private val refetchWorkers = mutableSetOf<Job>()
    /// List reads started by [launchRefresh], joined by [stop].
    private val launchedRefreshes = mutableSetOf<Job>()

    /// Set by [stop], cleared by [start]. Every write site in refresh /
    /// refetch / drain re-checks this immediately after its await, before
    /// touching the store — a suspended network call that resumes after a
    /// sign-out must not write into the wiped database.
    @Volatile
    private var stopped = false

    /// Receives the invite link an Approve tap on an agent's invite ask
    /// mirror brings back, to show once, with the id of the ask it answered
    /// (when the journal names it). Never stored here.
    @Volatile
    var onInviteLink: ((link: String, askId: String?) -> Unit)? = null

    private val _isSupported = MutableStateFlow(true)
    override val isSupported: StateFlow<Boolean> = _isSupported.asStateFlow()

    fun start() {
        synchronized(lock) {
            stopped = false
            if (markerJob != null) return
            markerJob = scope.launch {
                markers().collect { (_, marker) -> queueRefetch(marker.itemID) }
            }
            stateJob = scope.launch {
                connectionStates().collect { state ->
                    // Ahead of the replay: the list read needs the network,
                    // not the socket, and For you is current without waiting
                    // for the whole backlog. A read already running is joined.
                    if (state is SyncConnectionState.CatchingUp) {
                        launchRefresh()
                    }
                    if (state is SyncConnectionState.Running) {
                        // No `isSupported = true` here: publishing "supported"
                        // before the probe would flash true→false for an old
                        // journal that 404s on GET /items. `refresh` publishes
                        // the real result once it knows it.
                        refresh(ItemsScope.All)
                        drainOutbox()
                    }
                }
            }
        }
        // No eager drain here: the connection state flow replays `Running`
        // once caught up, even on a cold start, and that already drains.
    }

    override fun itemPageOpened(id: String) {
        synchronized(lock) { openItemPages[id] = (openItemPages[id] ?: 0) + 1 }
    }

    override fun itemPageClosed(id: String) {
        synchronized(lock) {
            val left = (openItemPages[id] ?: return) - 1
            if (left > 0) openItemPages[id] = left else {
                openItemPages.remove(id)
                threadsOwed.remove(id)
            }
        }
    }

    /// The app came to the front: read what changed since the last list read
    /// at once, without waiting for the socket's reconnect and replay.
    fun refreshOnForeground() {
        if (stopped) return
        launchRefresh()
    }

    /// A list read nobody awaits (catch-up start, foreground). Tracked like
    /// the marker workers, so [stop] cancels and joins it too.
    private fun launchRefresh() {
        synchronized(lock) {
            if (stopped) return
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    refresh(ItemsScope.All)
                } finally {
                    synchronized(lock) { launchedRefreshes.remove(job) }
                }
            }
            launchedRefreshes += job
            job.start()
        }
    }

    private fun queueRefetch(id: String) {
        synchronized(lock) {
            if (stopped) return
            // Already being fetched: that run goes once more rather than a
            // worker waiting on it, so the pool keeps fetching other items.
            if (id in inFlightRefetches) {
                refetchAgain.add(id)
                return
            }
            if (!pendingRefetches.add(id)) return
            if (refetchWorkers.size >= REFETCH_WIDTH) return
            lateinit var worker: Job
            worker = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    while (true) {
                        // Retiring in the same critical section that finds the
                        // queue empty: an id queued after it starts a worker.
                        val next = synchronized(lock) {
                            var taken: String? = null
                            while (taken == null) {
                                val id = pendingRefetches.firstOrNull() ?: break
                                pendingRefetches.remove(id)
                                // Started since it was queued: ask that run
                                // to go once more instead of joining it.
                                if (id in inFlightRefetches) refetchAgain.add(id) else taken = id
                            }
                            taken ?: run { refetchWorkers.remove(worker); null }
                        } ?: break
                        refreshItem(next)
                    }
                } finally {
                    synchronized(lock) { refetchWorkers.remove(worker) }
                }
            }
            refetchWorkers += worker
            worker.start()
        }
    }

    /// Suspends until nothing more will happen: cancels the marker/state/retry
    /// jobs AND every in-flight refresh, per-item refetch and drain pass, and
    /// joins them all, so a caller's sign-out wipe can never race a resuming
    /// network call's store write — and a `start()` for a new session can
    /// never run until the old tasks have actually exited. Every piece of
    /// work that can write to the store runs as a job on this sync's own
    /// scope precisely so it is reachable from here (Bugbot, #71).
    suspend fun stop() {
        val toJoin: List<Job>
        synchronized(lock) {
            stopped = true
            toJoin = listOfNotNull(markerJob, stateJob, retryJob) +
                inFlightRefreshes.values + inFlightRefetches.values + drainJobs + refetchWorkers + launchedRefreshes +
                tapsInFlight.values
            pendingRefetches.clear()
            markerJob = null; stateJob = null; retryJob = null
            // Sign-out wipes the store, so no local write survives to defend.
            localItemWrites.clear()
        }
        toJoin.forEach { it.cancel() }
        toJoin.forEach { it.join() }
        // No blanket clear of `inFlightRefreshes`: every refresh task
        // deregisters ITSELF (identity-checked), and a `start()` + `refresh()`
        // racing this method's suspension may legitimately have registered a
        // brand-new task for some scope that must survive.
    }

    override suspend fun refresh(scope: ItemsScope): ItemsRefreshOutcome {
        // Registration is one critical section: check for a run in flight,
        // else create (lazily — nothing runs under the lock) and register.
        val run: Deferred<ItemsRefreshOutcome> = synchronized(lock) {
            inFlightRefreshes[scope] ?: run {
                lateinit var self: Deferred<ItemsRefreshOutcome>
                self = this.scope.async(start = CoroutineStart.LAZY) {
                    try {
                        refreshOnce(scope)
                    } finally {
                        // Only clear the slot if it still holds THIS task; if
                        // it now holds a different (newer) task, leave it alone.
                        synchronized(lock) { if (inFlightRefreshes[scope] === self) inFlightRefreshes.remove(scope) }
                    }
                }
                inFlightRefreshes[scope] = self
                self
            }
        }
        run.start() // a no-op for an already-running joinee
        return awaitRefresh(run)
    }

    /// Joiners and the owner get the SAME outcome out of the one shared task,
    /// so two callers racing a single fetch can't disagree about whether it
    /// worked. A task `stop()` cancelled reads as [ItemsRefreshOutcome.Stopped]
    /// to a caller that is itself still running.
    private suspend fun awaitRefresh(run: Deferred<ItemsRefreshOutcome>): ItemsRefreshOutcome =
        try {
            run.await()
        } catch (cancel: CancellationException) {
            currentCoroutineContext().ensureActive()
            ItemsRefreshOutcome.Stopped
        }

    private suspend fun refreshOnce(scope: ItemsScope): ItemsRefreshOutcome {
        val watermark = runCatching { store.itemsWatermark(scope) }.getOrNull()
        var query = ItemsListQuery(
            convoID = (scope as? ItemsScope.Convo)?.id,
            sort = ItemsListQuery.Sort.UPDATED,
            since = watermark?.minusSeconds(1),
            limit = 500,
        )
        // Newest `updated_at` across every page actually fetched this run.
        // Persisted as the new watermark ONLY if the whole loop completes
        // without throwing AND without truncating — advancing it on a partial
        // run would let a later refresh believe it already has data it never
        // actually fetched, permanently skipping the gap.
        var newestSeen: Instant? = null
        val seenCursors = mutableSetOf<String>()
        var pageCount = 0
        var truncated = false
        try {
            do {
                val page = api.listItems(query)
                if (stopped || !currentCoroutineContext().isActive) return ItemsRefreshOutcome.Stopped
                // A list read brings item rows, not their threads. An item
                // page that is open refetches its thread now, rather than
                // when the replay reaches the item's marker.
                val open = synchronized(lock) { openItemPages.keys.toSet() }
                val newerOpen = page.items.filter { it.id in open }.filter { fetched ->
                    val stored = runCatching { store.item(fetched.id) }.getOrNull()
                    stored == null || stored.updatedAt.isBefore(fetched.updatedAt)
                }.map { it.id }
                store.upsertItems(page.items)
                val owed = synchronized(lock) {
                    threadsOwed += newerOpen
                    for (id in newerOpen) newerCopies[id] = (newerCopies[id] ?: 0) + 1
                    threadsOwed.retainAll(openItemPages.keys)
                    threadsOwed.toList()
                }
                owed.forEach(::queueRefetch)
                for (i in page.items) if (newestSeen == null || i.updatedAt.isAfter(newestSeen)) newestSeen = i.updatedAt
                pageCount += 1
                val next = page.nextCursor
                query = when {
                    next != null && next in seenCursors -> {
                        MatronDebug.breadcrumb("ItemsSync.refresh($scope): nextCursor repeated ($next) — stopping pagination")
                        truncated = true
                        query.copy(cursor = null)
                    }
                    pageCount >= MAX_PAGES -> {
                        if (next != null) {
                            MatronDebug.breadcrumb("ItemsSync.refresh($scope): hit $MAX_PAGES-page cap — stopping pagination")
                            truncated = true
                        }
                        query.copy(cursor = null)
                    }
                    else -> {
                        next?.let { seenCursors.add(it) }
                        query.copy(cursor = next)
                    }
                }
            } while (query.cursor != null)
            val newest = newestSeen
            if (newest != null && !truncated) {
                runCatching { store.setItemsWatermark(newest, scope) }
                    .onFailure { MatronDebug.breadcrumb("ItemsSync: setItemsWatermark failed for $scope: $it") }
            }
            _isSupported.value = true
            // A successful refresh is also what proves the tracker routes
            // exist, which is what unblocks a paused drain: `drainOnce` gates
            // on `isSupported`, and nothing else re-kicks the drain after the
            // flag flips outside of `Running` or a fresh enqueue.
            if (runCatching { store.itemOutboxPending() }.getOrDefault(emptyList()).isNotEmpty()) drainOutbox()
            return ItemsRefreshOutcome.Succeeded
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (notFound: JournalApiError.NotFound) {
            _isSupported.value = false
            return ItemsRefreshOutcome.Unsupported
        } catch (error: Throwable) {
            MatronDebug.breadcrumb("ItemsSync: refresh failed: $error")
            return ItemsRefreshOutcome.Failed(error.message ?: error.toString())
        }
    }

    override suspend fun refreshItem(id: String) {
        val run: Job
        synchronized(lock) {
            inFlightRefetches[id]?.let { existing ->
                refetchAgain.add(id)
                run = existing
                return@synchronized
            } ?: run {
                lateinit var self: Job
                self = scope.launch(start = CoroutineStart.LAZY) {
                    var deregistered = false
                    try {
                        while (true) {
                            refreshItemOnce(id)
                            // The final "again?" check and the deregistration
                            // are one critical section, so a joiner can never
                            // flag `refetchAgain` against a task that has
                            // already finished and left its flag unconsumed.
                            val again = synchronized(lock) {
                                if (refetchAgain.remove(id)) {
                                    true
                                } else {
                                    if (inFlightRefetches[id] === self) inFlightRefetches.remove(id)
                                    deregistered = true
                                    false
                                }
                            }
                            if (!again) break
                        }
                    } finally {
                        if (!deregistered) synchronized(lock) { if (inFlightRefetches[id] === self) inFlightRefetches.remove(id) }
                    }
                }
                inFlightRefetches[id] = self
                run = self
            }
        }
        run.start()
        run.join()
    }

    override suspend fun applyTapResult(
        item: TrackerItem,
        comment: chat.matron.android.models.TrackerComment?,
        link: String?,
        askId: String?,
    ) {
        if (stopped) return
        link?.let { onInviteLink?.invoke(it, askId) }
        synchronized(lock) { localItemWrites[item.id] = (localItemWrites[item.id] ?: 0) + 1 }
        try {
            // No outbox row to remove: the tap never went through it.
            store.commitOutboxResult(item, comment, deletingLocalID = "")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            MatronDebug.breadcrumb("ItemsSync: applying a signed tap on ${item.id} failed: $error")
        }
    }

    override suspend fun applyItem(item: TrackerItem) {
        if (stopped) return
        // Claimed BEFORE the write, so a refetch response that lands in
        // between is already disqualified by the time it looks.
        synchronized(lock) { localItemWrites[item.id] = (localItemWrites[item.id] ?: 0) + 1 }
        try {
            store.upsertItems(listOf(item))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            MatronDebug.breadcrumb("ItemsSync: applying returned item ${item.id} failed: $error")
        }
    }

    private suspend fun refreshItemOnce(id: String) {
        try {
            val writesBefore = synchronized(lock) { localItemWrites[id] ?: 0 }
            val copiesBefore = synchronized(lock) { newerCopies[id] ?: 0 }
            val detail = api.item(id)
            if (stopped) return
            // The server answered, so the tracker is there whatever we do with
            // the body — but if a mutation's own result landed while this
            // request was open, the body predates it and neither the item nor
            // its thread may overwrite what we already know.
            _isSupported.value = true
            if (synchronized(lock) { localItemWrites[id] ?: 0 } != writesBefore) return
            store.upsertItems(listOf(detail.item))
            store.replaceComments(id, detail.comments)
            synchronized(lock) { if ((newerCopies[id] ?: 0) == copiesBefore) threadsOwed.remove(id) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            MatronDebug.breadcrumb("ItemsSync: item refetch $id failed: $error")
        }
    }

    @Serializable
    internal data class CommentPayload(
        val body: String,
        val attachments: List<TrackerAttachment> = emptyList(),
        /// A queued tap on a comment's button: the label, and the comment it
        /// answers. Both null for a typed reply (and in rows queued before
        /// taps existed).
        val action: String? = null,
        val replyTo: String? = null,
        /// The cancelled reply this one is the edited version of (`replaces`
        /// on the comment POST). On the first part of a reply only.
        val replaces: String? = null,
        /// A queued multi-select answer: every label ticked (with [replyTo]
        /// when it answers a comment). Null on everything else.
        val selected: List<String>? = null,
        /// For a queued tap or multi-select answer: [questionDigest] of the
        /// question as it read when the user answered. Checked against the
        /// journal's copy before a tap that had to wait is sent. Null on a
        /// typed reply, and when the question was not on this device.
        val question: String? = null,
        /// Whether the item was waiting on the user when they answered.
        val wasAwaitingUser: Boolean = false,
    )

    /// Only the fields the apps-side create flow currently needs.
    /// `labels`/`links`/`awaiting`/`position`/`supersedes` are deliberately
    /// not round-tripped through the outbox — `enqueueCreate` never receives
    /// them from callers yet. `ItemsPanelViewModel.pendingCreates` decodes
    /// this same shape.
    @Serializable
    internal data class CreatePayload(
        val kind: String,
        val title: String,
        val body: String,
        val convoID: String,
        val attachments: List<TrackerAttachment> = emptyList(),
    )

    override suspend fun enqueueComment(
        itemID: String,
        localID: String,
        body: String,
        attachments: List<TrackerAttachment>,
        action: String?,
        replyTo: String?,
        replaces: String?,
        selected: List<String>?,
    ): Boolean {
        // An enqueue racing sign-out must not insert after the outbox wipe has
        // already run — `stop()` is called before the wipe, so this flag being
        // set means the outbox is either already cleared or about to be.
        if (stopped) return false
        val createdAt = System.currentTimeMillis()
        // What the user was answering, for a tap or a multi-select answer.
        var question: String? = null
        var wasAwaitingUser = false
        if (action != null || selected != null) {
            val item = runCatching { store.item(itemID) }.getOrNull()
            // The answer to a consent request is never queued: it is sent at
            // once or not at all ([sendTapNow]).
            if (item != null && item.isConsentRequest && replyTo == null) return false
            val asking = replyTo?.let { id -> runCatching { store.comments(itemID) }.getOrNull()?.firstOrNull { it.id == id } }
            if (item != null && (replyTo == null || asking != null)) {
                question = if (asking != null) questionDigest(asking.body, asking.actions) else questionDigest(item.title + "\n" + item.body, item.actions)
                wasAwaitingUser = item.needsUser
            }
        }
        val rows = commentParts(body, attachments, action, replyTo, replaces, selected).mapIndexed { index, part ->
            val stamped = if (index == 0 && question != null) part.copy(question = question, wasAwaitingUser = wasAwaitingUser) else part
            ItemOutboxEntity(
                localID = partLocalID(localID, index), itemID = itemID, op = ItemOutboxEntity.OP_COMMENT,
                payloadJson = MatronJson.encodeToString(CommentPayload.serializer(), stamped),
                createdAt = createdAt, attempts = 0, lastError = null,
            )
        }
        val inserted = runCatching { store.itemOutboxInsertAll(rows) }
            .onFailure { MatronDebug.breadcrumb("ItemsSync: enqueueComment insert failed for $localID: $it") }.isSuccess
        drainOutbox()
        return inserted
    }

    override suspend fun sendTapNow(itemID: String, localID: String, label: String) {
        if (stopped) throw CancellationException("The tracker sync has stopped.")
        // On this sync's own scope: a caller that goes away (the screen
        // closing) stops waiting, but a request already on its way is not
        // cut off with its outcome unknown and unrecorded. One answer per
        // item at a time: a second tap while the first is still on its way
        // is refused here, never sent beside it. [stop] cancels and waits
        // for it like any other request of this sync.
        lateinit var work: Deferred<Unit>
        synchronized(lock) {
            if (stopped) throw CancellationException("The tracker sync has stopped.")
            if (tapsInFlight[itemID]?.isActive == true) throw TapInFlight()
            work = scope.async(start = CoroutineStart.LAZY) {
                try {
                    val result = api.tapItemNow(itemID, label, localID)
                    if (stopped) return@async
                    applyTapResult(result.item, result.comment, result.link, result.askId)
                    refreshItem(itemID)
                } finally {
                    synchronized(lock) { if (tapsInFlight[itemID] === work) tapsInFlight.remove(itemID) }
                }
            }
            tapsInFlight[itemID] = work
        }
        work.start()
        work.await()
    }

    /// Consent answers on their way ([sendTapNow]), by item. Guarded by `lock`.
    private val tapsInFlight = mutableMapOf<String, Deferred<Unit>>()

    /// A second answer was tapped while the first is still being sent.
    class TapInFlight : Exception("Your answer is still being sent.")

    override suspend fun retryComment(localID: String) {
        if (stopped) return
        val row = store.itemOutboxRow(localID) ?: return
        val payload = runCatching { MatronJson.decodeFromString(CommentPayload.serializer(), row.payloadJson) }.getOrNull()
        if (row.op == ItemOutboxEntity.OP_COMMENT && payload != null && payload.attachments.size > ATTACHMENTS_MAX) {
            // Queued before replies were split (or refused for its size): it
            // can only ever be refused again as it stands.
            val parts = commentParts(payload.body, payload.attachments, payload.action, payload.replyTo, payload.replaces, payload.selected).mapIndexed { index, part ->
                row.copy(
                    localID = partLocalID(localID, index),
                    payloadJson = MatronJson.encodeToString(CommentPayload.serializer(), part),
                    attempts = 0, lastError = null, rejectedReason = null,
                )
            }
            store.itemOutboxReplace(localID, parts)
        } else {
            // A retried tap is checked against the question again, however
            // recently it was made.
            if (row.isRejected) recheckOnRetry.add(localID)
            store.itemOutboxClearRejection(localID)
        }
        drainOutbox()
    }

    override suspend fun discardComment(localID: String) {
        if (stopped) return
        // A refused row is never in a drain (`itemOutboxPending` skips it),
        // and Retry clears the refusal before draining it, so a delete that
        // is conditional on the refusal in the same statement can never race
        // a send.
        if (!store.itemOutboxDeleteRejected(localID)) {
            MatronDebug.breadcrumb("ItemsSync: discard of $localID ignored — not a refused row")
        }
    }

    /// Whether anything in the item outbox is still to be sent (refused rows
    /// wait on the user, not on a connection, and do not count).
    suspend fun hasPendingOutbox(): Boolean =
        !stopped && runCatching { store.itemOutboxPending().isNotEmpty() }.getOrDefault(false)

    /// Whether a drain pass is sending right now. [drainOutbox] returns at
    /// once when one is already running, so a caller that must wait for the
    /// outbox to be sent (a background wake) watches this.
    fun isDraining(): Boolean = synchronized(lock) { draining }

    /// The drain itself is kicked in the background, NOT awaited: the write
    /// is already durable once the outbox row lands, and the drain's own
    /// retry/backoff loop owns delivery from here.
    override suspend fun enqueueCreate(localID: String, new: NewItem): Boolean {
        if (stopped) return false
        val payload = MatronJson.encodeToString(
            CreatePayload.serializer(),
            CreatePayload(new.kind.wire, new.title, new.body, new.convoID, new.attachments),
        )
        val inserted = runCatching {
            store.itemOutboxInsert(
                ItemOutboxEntity(
                    localID = localID, itemID = null, op = ItemOutboxEntity.OP_CREATE, payloadJson = payload,
                    createdAt = System.currentTimeMillis(), attempts = 0, lastError = null,
                ),
            )
        }.onFailure { MatronDebug.breadcrumb("ItemsSync: enqueueCreate insert failed for $localID: $it") }
        if (inserted.isFailure) return false
        startDrain()
        return true
    }

    /// Runs one drain pass to completion. The pass itself is a job on this
    /// sync's scope (see [startDrain]) so [stop] can cancel and await it; a
    /// caller cancelled while waiting leaves the pass running for `stop()`
    /// to own.
    suspend fun drainOutbox() = startDrain().join()

    private fun startDrain(): Job {
        lateinit var self: Job
        synchronized(lock) {
            self = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    drainPass()
                } finally {
                    synchronized(lock) { drainJobs.remove(self) }
                }
            }
            drainJobs.add(self)
        }
        self.start()
        return self
    }

    private suspend fun drainPass() {
        val supersededRetry: Job?
        val alreadyDraining: Boolean
        synchronized(lock) {
            // A fresh trigger (an enqueue, a reconnect, `start()`) supersedes
            // any pending backoff retry.
            supersededRetry = retryJob; retryJob = null
            alreadyDraining = draining
            if (draining) drainRequested = true else draining = true
        }
        supersededRetry?.cancel()
        if (alreadyDraining) return
        var released = false
        try {
            while (true) {
                synchronized(lock) { drainRequested = false }
                when (val outcome = drainOnce()) {
                    DrainOutcome.Clean -> {
                        // The re-request check and the release are one critical
                        // section, so an enqueue can't slip between them.
                        val again = synchronized(lock) {
                            if (drainRequested) true else { draining = false; released = true; false }
                        }
                        if (!again) return
                    }
                    is DrainOutcome.Retry -> {
                        // Stopped early on a retryable failure: schedule the
                        // backoff retry and stop, even if another caller kicked
                        // the drain mid-attempt — retrying instantly would just
                        // fail the same way again.
                        scheduleRetry(outcome.attempts)
                        return
                    }
                    DrainOutcome.Paused -> {
                        // Auth lost, or the routes aren't proven to exist yet:
                        // stop entirely. No backoff timer — a successful
                        // `refresh` (proving support) or a fresh sign-in is
                        // what unblocks this, not a clock.
                        return
                    }
                }
            }
        } finally {
            if (!released) synchronized(lock) { draining = false }
        }
    }

    private fun scheduleRetry(afterAttempts: Int) {
        val delayMs = min(60_000.0, retryBaseMs * 2.0.pow(afterAttempts.toDouble())).toLong()
        synchronized(lock) {
            if (stopped) return
            retryJob = scope.launch {
                delay(delayMs)
                if (!isActive || stopped) return@launch
                // Clear the slot BEFORE draining: `drainOutbox()` cancels
                // whatever `retryJob` holds, and this IS that job — draining
                // from inside it without this would cancel its own network
                // call, classify that as retryable, and reschedule forever.
                val self = coroutineContext[Job]
                synchronized(lock) { if (retryJob === self) retryJob = null }
                drainOutbox()
            }
        }
    }

    /// How a failed outbox request should be handled: auth/support loss
    /// needs a third behaviour beyond retry/poison — leave the row alone and
    /// stop, rather than deleting it or bumping its attempt count. POISON is
    /// the journal refusing the request itself: a reply is then kept, marked
    /// refused, for the user to retry or discard; a new item likewise.
    private enum class FailureDisposition { RETRYABLE, POISON, PAUSE }

    private fun disposition(error: Throwable): FailureDisposition = when (error) {
        // A lost or rejected session, not a permanently-bad request.
        JournalApiError.Unauthenticated, JournalApiError.BadCredentials, JournalApiError.Forbidden -> FailureDisposition.PAUSE
        JournalApiError.Conflict -> FailureDisposition.POISON
        // A tap the journal will not take unsigned (the item became step-up,
        // or the account got a key, after it was queued): refused for good,
        // with the reason shown, so the person can tap again and sign. Never
        // a pause: the rest of the outbox must not wait behind it.
        JournalApiError.ApprovalRequired, is JournalApiError.ApprovalInvalid -> FailureDisposition.POISON
        // The whole account is locked: nothing is wrong with the row. Left
        // queued until the lock is cleared.
        is JournalApiError.AccountLocked -> FailureDisposition.PAUSE
        // The journal never deletes items server-side — a 404 on a write is
        // far likelier "this journal doesn't have the tracker routes yet" than
        // "the item was deleted out from under us". `refresh` catching its own
        // 404 is what flips `isSupported` false and pauses the queue.
        JournalApiError.NotFound -> FailureDisposition.RETRYABLE
        is JournalApiError.Http ->
            if (error.status == 408 || error.status == 429) FailureDisposition.RETRYABLE
            else if (error.status in 400..499) FailureDisposition.POISON
            else FailureDisposition.RETRYABLE
        // Anything unrecognised: the safe default is to neither drop nor
        // freeze a user's data.
        else -> FailureDisposition.RETRYABLE
    }

    private sealed interface DrainOutcome {
        /// Every pending row was either applied, or refused and set aside.
        data object Clean : DrainOutcome

        /// Stopped early on a retryable failure; carries the failed row's
        /// post-mark attempt count for the backoff calculation.
        data class Retry(val attempts: Int) : DrainOutcome

        /// Stopped early because the routes aren't proven to exist yet or a
        /// request was rejected on auth grounds.
        data object Paused : DrainOutcome
    }

    private suspend fun drainOnce(): DrainOutcome {
        // Rows wait until a `refresh` proves the tracker routes exist on this
        // journal — draining against an unproven journal risks exactly the
        // poison-row misclassification the 404 rule above guards against.
        if (!_isSupported.value) return DrainOutcome.Paused
        if (stopped) return DrainOutcome.Clean
        val rows = runCatching { store.itemOutboxPending() }.getOrNull() ?: return DrainOutcome.Clean
        for (row in rows) {
            if (stopped) return DrainOutcome.Clean
            try {
                when (row.op) {
                    ItemOutboxEntity.OP_COMMENT -> {
                        val itemID = row.itemID
                        val payload = runCatching { MatronJson.decodeFromString(CommentPayload.serializer(), row.payloadJson) }.getOrNull()
                        if (itemID == null || payload == null) { store.itemOutboxDelete(row.localID); continue }
                        // A tap that had to wait is checked against the
                        // question as it reads now. If the journal cannot be
                        // asked, this throws and the tap goes on waiting.
                        if (payload.question != null && hadToWait(row)) {
                            val detail = api.item(itemID)
                            if (stopped) return DrainOutcome.Clean
                            // The check has its answer: a retry's marker is
                            // spent only now, not while the read could still
                            // fail and leave the row to be sent unchecked.
                            recheckOnRetry.remove(row.localID)
                            // An earlier try may have landed with its answer
                            // lost on the way back. The journal then already
                            // shows this very answer (and may have closed the
                            // item for it): send again with the same key,
                            // which the journal answers without applying twice.
                            val seen = payload.action == TrackerItem.SEEN_ACTION && payload.replyTo == null
                            // A closed notice has been read, here or elsewhere:
                            // a Seen for it has nothing left to do.
                            val landed = !seen && row.attempts > 0 && isAlreadyTheAnswer(payload, detail)
                            val stale = if (landed) null else staleTapReason(payload, detail)
                            if (stale != null) {
                                if (seen && stale == TAP_CLOSED) {
                                    // Already read elsewhere: nothing to tell.
                                    store.itemOutboxDelete(row.localID)
                                } else {
                                    MatronDebug.breadcrumb("ItemsSync: queued tap ${row.localID} not sent — $stale")
                                    store.itemOutboxMarkRejected(row.localID, stale)
                                }
                                refreshItem(itemID)
                                continue
                            }
                        }
                        val result = api.commentItem(
                            itemID, payload.body, payload.attachments, idempotencyKey = row.localID,
                            action = payload.action, replyTo = payload.replyTo, replaces = payload.replaces,
                            selected = payload.selected,
                        )
                        if (stopped) return DrainOutcome.Clean
                        // Keep the posted comment locally BEFORE the coalesced
                        // `refreshItem` below: that GET can itself fail (an
                        // offline blip), and the row is already gone from the
                        // outbox — without this the reply would be invisible
                        // until the detail screen is reopened.
                        store.commitOutboxResult(result.item, result.comment, deletingLocalID = row.localID)
                        result.link?.let { link -> onInviteLink?.invoke(link, result.askId) }
                        refreshItem(itemID)
                    }
                    ItemOutboxEntity.OP_CREATE -> {
                        val payload = runCatching { MatronJson.decodeFromString(CreatePayload.serializer(), row.payloadJson) }.getOrNull()
                        val kind = ItemKind.fromWire(payload?.kind)
                        if (payload == null || kind == null) { store.itemOutboxDelete(row.localID); continue }
                        val item = api.createItem(
                            NewItem(kind = kind, title = payload.title, body = payload.body, attachments = payload.attachments, convoID = payload.convoID),
                            idempotencyKey = row.localID,
                        )
                        if (stopped) return DrainOutcome.Clean
                        store.commitOutboxResult(item, deletingLocalID = row.localID)
                    }
                    else -> store.itemOutboxDelete(row.localID)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                // A throw can land after `stop()` flipped `stopped` mid-await:
                // a stale failure must neither mark an attempt nor delete a
                // row, and `Retry` would make the outer loop schedule a fresh
                // retry after `stop()` already tore the old one down.
                if (stopped) return DrainOutcome.Clean
                when (disposition(error)) {
                    FailureDisposition.RETRYABLE -> {
                        runCatching {
                            val reason = error.message ?: "The journal could not be reached."
                            store.itemOutboxMarkAttempt(row.localID, reason)
                            store.itemOutboxMarkUntriedWaiting(reason)
                        }
                            .onFailure { MatronDebug.breadcrumb("ItemsSync: itemOutboxMarkAttempt failed for ${row.localID}: $it") }
                        // Stop at the first retryable failure: the rest will
                        // fail the same way (offline) and order matters for
                        // comments on one item.
                        return DrainOutcome.Retry(row.attempts + 1)
                    }
                    FailureDisposition.POISON -> {
                        // Never dropped: the user's words and files stay, as
                        // a failed reply in the thread or a failed new item in
                        // the list, out of the drain until they retry or
                        // discard it.
                        val reason = rejectionReason(error)
                        MatronDebug.breadcrumb("ItemsSync: outbox row ${row.localID} refused ($error) — kept as failed")
                        runCatching { store.itemOutboxMarkRejected(row.localID, reason) }
                            .onFailure { MatronDebug.breadcrumb("ItemsSync: itemOutboxMarkRejected failed for ${row.localID}: $it") }
                    }
                    FailureDisposition.PAUSE -> {
                        MatronDebug.breadcrumb("ItemsSync: outbox row ${row.localID} paused (auth/session rejected): $error — left queued")
                        return DrainOutcome.Paused
                    }
                }
            }
        }
        return DrainOutcome.Clean
    }

    /// Whether [row] was held back before this send: an earlier try failed,
    /// or it has sat in the outbox longer than a tap made online would.
    private fun hadToWait(row: ItemOutboxEntity): Boolean =
        row.localID in recheckOnRetry || row.attempts > 0 || System.currentTimeMillis() - row.createdAt > FRESH_TAP_MS

    /// Refused rows the user asked to send again ([retryComment]).
    private val recheckOnRetry: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    internal companion object {
        /// A tap sent within this long of being made, on its first try,
        /// went out while the user was looking at the question.
        const val FRESH_TAP_MS = 10_000L

        /// Shown when the answer to a consent request cannot be sent now.
        const val CONSENT_NEEDS_CONNECTION = "You're offline. This request can't be answered until you're back online."

        /// The words for a consent answer that did not go ([sendTapNow]).
        fun consentTapFailure(error: Throwable): String =
            when (error) {
                is JournalApiError.Transport -> CONSENT_NEEDS_CONNECTION
                is TapInFlight -> error.message ?: "Your answer is still being sent."
                else -> rejectionReason(error)
            }

        const val TAP_CLOSED = "Not sent: this was closed before your answer could go."
        const val TAP_ANSWERED = "Not sent: this was already answered."
        const val TAP_CHANGED = "Not sent: the question changed after you answered. Read it again."

        /// What a tap answers, as one value: the question's words and its
        /// button labels. Two questions with the same digest read the same.
        fun questionDigest(text: String, labels: List<String>): String {
            val joined = (listOf(text) + labels).joinToString("\u001f")
            return java.security.MessageDigest.getInstance("SHA-256").digest(joined.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }

        /// Whether the journal's copy [now] already shows exactly this
        /// tap's answer on the question it answered.
        fun isAlreadyTheAnswer(payload: CommentPayload, now: ItemDetail): Boolean {
            val answered = if (payload.replyTo != null) {
                now.comments.firstOrNull { it.id == payload.replyTo }?.answeredLabels ?: return false
            } else {
                now.item.answeredLabels
            }
            val mine = payload.selected ?: listOfNotNull(payload.action)
            return mine.isNotEmpty() && answered.toSet() == mine.toSet()
        }

        /// Why a queued tap must not be sent against the journal's current
        /// copy [now], in the words shown on the item; null when the
        /// question is still the one the user answered.
        fun staleTapReason(payload: CommentPayload, now: ItemDetail): String? {
            val item = now.item
            if (item.state != ItemState.OPEN) return TAP_CLOSED
            val asking = payload.replyTo?.let { id -> now.comments.firstOrNull { it.id == id } ?: return TAP_CHANGED }
            val digest = if (asking != null) questionDigest(asking.body, asking.actions) else questionDigest(item.title + "\n" + item.body, item.actions)
            if (digest != payload.question) return TAP_CHANGED
            if (payload.wasAwaitingUser && !item.needsUser) return TAP_ANSWERED
            return null
        }

        /// Pagination safety valve: a runaway or looping server pagination
        /// must not spin this forever.
        private const val MAX_PAGES = 50

        /// The journal's `error` code for a write carrying more than
        /// [ATTACHMENTS_MAX] attachments (`{"error":"too_many_attachments",
        /// "max":20}`).
        const val TOO_MANY_ATTACHMENTS = "too_many_attachments"

        /// One reply as the comments the journal will take: [attachments] in
        /// order, at most [ATTACHMENTS_MAX] to a comment, with [body] (and a
        /// tap's [action] / [replyTo], or a multi-select answer's [selected])
        /// on the first only. A reply within the
        /// limit is one comment, unchanged.
        fun commentParts(
            body: String,
            attachments: List<TrackerAttachment>,
            action: String? = null,
            replyTo: String? = null,
            replaces: String? = null,
            selected: List<String>? = null,
        ): List<CommentPayload> =
            attachments.chunked(ATTACHMENTS_MAX).ifEmpty { listOf(emptyList()) }.mapIndexed { index, chunk ->
                if (index == 0) CommentPayload(body, chunk, action, replyTo, replaces, selected) else CommentPayload("", chunk)
            }

        /// The outbox id (and Idempotency-Key) of part [index] of the reply
        /// queued as [localID]: the first part keeps it, later parts add a
        /// zero-padded number. The parts share `created_at`, so the outbox's
        /// `created_at, local_id` order sends them in order — an id sorts
        /// before its own extensions, and padding keeps "-010" after "-009".
        fun partLocalID(localID: String, index: Int): String =
            if (index == 0) localID else "$localID-${(index + 1).toString().padStart(3, '0')}"

        /// The words shown under a reply the journal refused: the response's
        /// own `message`; else, for too many attachments, that in words; else
        /// its `reason`; else the bare status.
        fun rejectionReason(error: Throwable): String {
            if (error === JournalApiError.ApprovalRequired) {
                return "This answer needs a signature from your approval key. Tap the button again to approve it."
            }
            if (error is JournalApiError.ApprovalInvalid) return error.message ?: "The approval was refused."
            val http = error as? JournalApiError.Http
            http?.bodyMessage?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            if (http?.code == TOO_MANY_ATTACHMENTS) {
                return "Too many attachments on one comment — the server takes at most ${http.max ?: ATTACHMENTS_MAX}."
            }
            http?.reason?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            val status = http?.status ?: if (error === JournalApiError.Conflict) 409 else null
            return if (status != null) "The server refused it (HTTP $status)." else "The server refused it."
        }
    }
}

/// How many marker refetches run at once.
private const val REFETCH_WIDTH = 4
