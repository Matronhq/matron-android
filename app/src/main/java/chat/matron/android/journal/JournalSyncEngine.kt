package chat.matron.android.journal

import chat.matron.android.events.CoordinatorMarkerEvent
import chat.matron.android.journal.db.MediaOutboxEntity
import chat.matron.android.journal.db.OutboxEntity
import chat.matron.android.models.AttachmentBatchTag
import chat.matron.android.models.MatronDebug
import chat.matron.android.models.SessionStatusUpdate
import chat.matron.android.events.ItemMarkerEvent
import chat.matron.android.events.MilestoneMarkerEvent
import chat.matron.android.events.MemoryMarkerEvent
import chat.matron.android.events.RoutineMarkerEvent
import chat.matron.android.events.MissionMarker
import chat.matron.android.events.MissionMarkerEvent
import chat.matron.android.models.SyncConnectionState
import chat.matron.android.sync.SyncService
import chat.matron.android.viewmodels.BoxStatus
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement

/// How many reconnect-replay journal frames land per store transaction. The
/// value matron-apple #85 settled on: big enough that a 10k-frame backlog is
/// ~40 commits instead of 10k, small enough that the first screenful paints
/// without waiting for the whole backlog.
private const val REPLAY_BATCH_SIZE = 250

/// One fetch of an opened conversation ([SyncScope.FOR_YOU]) reads at most
/// this many pages of this size. A gap longer than that is not filled: the
/// stored events before it are dropped, and scrolling back fetches them again.
internal const val CONVERSATION_PAGE_SIZE = 200
internal const val CONVERSATION_MAX_PAGES = 3

/// A replay shorter than this many events is over before a fetch of the open
/// chat would answer, so none is sent.
internal const val OPEN_SCREEN_FETCH_MIN_GAP = 500L

/// The fetch ahead of the replay reads at most this many pages. If they do
/// not reach back to the stored events, nothing is stored.
internal const val OPEN_SCREEN_MAX_PAGES = 5

/// Fetch attempts per open while the socket stays up. A reconnect's `cursor`
/// frame starts afresh for whatever is still on screen.
private const val CONVERSATION_CATCH_UP_ATTEMPTS = 4

/// The second read after an opened conversation's fetch takes one page this size.
private const val SETTLE_PAGE_SIZE = 50

/// How many of a conversation's newest events are read to see whether a
/// queued prompt answer is already there.
private const val PROMPT_REPLY_CHECK_PAGE = 100
private val PROMPT_REPLY_RECHECK = 15.seconds

/// On [SyncScope.FOR_YOU] the chat list re-reads the snapshot at most this often.
private const val LIST_REFRESH_INTERVAL_MS = 60_000L

/// Lifecycle-level errors surfaced by the engine. The messages surface
/// verbatim in UI banners — without them, an offline send rendered as the
/// class's toString gibberish (seen on iOS).
sealed class JournalSyncError(message: String) : Exception(message) {
    data object Offline : JournalSyncError("No connection to the server.")
    data object AuthRevoked : JournalSyncError("This device was signed out by the server.")
}

/// An agent's answer to `agentRequest` — either the method's result (raw JSON,
/// caller decodes) or the bridge/server error code.
sealed interface RPCReply {
    data class Ok(val result: JsonElement) : RPCReply
    data class Failure(val code: String, val detail: String?) : RPCReply
}

sealed class RPCRequestError(message: String) : Exception(message) {
    /// No answer within the deadline. At-most-once: the caller re-asks.
    data object Timeout : RPCRequestError("The agent didn't answer in time.")
    /// No live journal connection to send on (or it died mid-request).
    data object Offline : RPCRequestError("No connection to the server.")
}

/// Sink for full-text search indexing of applied journal events. Optional
/// (`null` when the local search DB failed to open — [chat.matron.android.AppDependencies]
/// degrades to "search disabled" rather than failing to launch); when present,
/// [chat.matron.android.search.SearchServiceLive] indexes every applied event on the fly.
interface SearchIndexer {
    suspend fun index(roomID: String, eventID: String, sender: String, timestamp: Instant, body: String)

    /// Clears all backfill bookkeeping while keeping the indexed messages.
    /// Called when the local journal mirror re-bootstraps from a snapshot
    /// (`coldStartIfNeeded`): the unbridgeable replay gap means "complete"
    /// flags may now hide head-side holes, so the backfill sweep must re-walk
    /// every room from its newest page (cheap — already-indexed rows are
    /// re-indexed idempotently). Ported from matron-apple's
    /// `SearchService.resetBackfill`. Default no-op so indexing-only fakes
    /// stay small; [chat.matron.android.search.SearchServiceLive] overrides.
    suspend fun resetBackfill() {}

    /// Monotonic count of [resetBackfill] calls in this process. The backfill
    /// walk snapshots it per room and refuses to write progress once it moved:
    /// the walk's bookkeeping (resume point, complete flag) predates the reset,
    /// and re-asserting it would resurrect exactly the head-side-hole-hiding
    /// rows the reset just deleted (bugbot "Backfill races cold-start reset").
    /// In-memory only — the race is in-process; a restart starts fresh walks.
    /// Deviation from matron-apple, which has the same race unguarded (its
    /// coordinator is an actor, but the engine's cold-start reset goes
    /// straight to the SearchService, not through the coordinator). Default 0
    /// pairs with the no-op [resetBackfill]: a fake that never resets never
    /// moves the generation.
    suspend fun backfillGeneration(): Long = 0

    /// Drops indexed events the store no longer holds (a
    /// [SyncScope.FOR_YOU] fetch that cut off a conversation's older
    /// events): a hit on one would open a timeline without it. Default no-op.
    suspend fun removeIndexed(eventIDs: List<String>) {}
}

/// What [JournalSyncEngine.coordinatorUpdates] carries (Coordinator
/// redesign §3a). [Snapshot] is the journal's whole answer (the `hello_ok`
/// or `GET /snapshot` field); [Assigned] / [Released] are live
/// `coordinator` events, keyed by the conversation they were appended to.
/// Ported from matron-apple's `CoordinatorUpdate`.
sealed interface CoordinatorUpdate {
    data class Snapshot(val convoID: String?) : CoordinatorUpdate
    data class Assigned(val convoID: String) : CoordinatorUpdate
    data class Released(val convoID: String) : CoordinatorUpdate
}

/// The single writer of the [JournalStore] and owner of the reconnect loop.
/// Any failure converges to "reconnect and resume from the store cursor" —
/// there is no other recovery path, so there is nothing to wedge.
///
/// The Apple original is a Swift `actor`. Here state is confined by a single
/// monitor [lock]; every critical section is synchronous (never suspends while
/// holding the lock), so serialization matches an actor's without reentrancy
/// hazards. Socket sends and store writes happen outside the lock.
///
/// Network-path monitoring (the Apple `NWPathMonitor` reconnect-on-path-change)
/// is intentionally not wired to a system callback here — the Android layer can
/// call [onNetworkAvailable] from a `ConnectivityManager` callback. The
/// `pathChangeReconnect` fast-path in the run loop is preserved.
class JournalSyncEngine(
    private val api: SnapshotSource,
    private val store: JournalStore,
    private val connector: WebSocketConnecting,
    token: String,
    private val ownSender: String,
    private val search: SearchIndexer? = null,
    private val backoffBaseSeconds: Double = 1.0,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val watchdogInterval: Duration = 20.seconds,
    /// The user's archived conversations, kept in step with the journal
    /// (`hello_ok.archive`, `archive` frames, `POST /archive`). `null` in
    /// hosts that do not sync the archive: the hello then never asks.
    val archive: ArchiveSync? = null,
    /// Told what each handshake says about this device's token: accepted
    /// (`hello_ok`) or refused (`auth`). Feeds the app's
    /// [CredentialRevocationMonitor].
    private val credentialSignals: ((CredentialSignal) -> Unit)? = null,
    /// Reads an opened conversation's newest pages on the
    /// [SyncScope.FOR_YOU] scope. `null` in hosts that never fetch: such an
    /// engine connects with the scope but leaves opened chats as they are.
    private val pages: ConversationPageSource? = null,
    /// This device's sync scope at launch (Settings › Sync on this device);
    /// [setSyncScope] changes it.
    syncScope: SyncScope = SyncScope.EVERYTHING,
    /// How long after an opened conversation's fetch a second, one-page read
    /// runs. The journal's HTTP reads and its socket are not ordered against
    /// each other, so an event written while the `viewing` op was on its way
    /// could be in neither; the second read picks it up.
    private val conversationSettleDelay: Duration = 1500.milliseconds,
    /// Answers to prompts, kept until the journal confirms them.
    val promptReplies: PromptReplyQueue = PromptReplyQueue(),
    /// Per-day counts of sync work, shown in Settings. `null` counts nothing.
    val stats: SyncStatsRecorder? = null,
    /// Whether the app's window is in front. On [SyncScope.FOR_YOU] a
    /// connect made in the background (a background catch-up) skips the
    /// chat list's snapshot: nobody is looking at it.
    private val isAppInFront: () -> Boolean = { true },
    /// Wall clock (ms) for the chat list's refresh pacing; tests move it.
    private val clock: () -> Long = System::currentTimeMillis,
    /// Uploads a queued attachment's bytes and returns its blob id. `null`
    /// in hosts that queue no media: queued rows then wait.
    private val mediaUploader: (suspend (file: File, contentType: String) -> String)? = null,
    /// The first wait before queued uploads are tried again after one did
    /// not get through; doubled per failure in a row, at most a minute.
    private val mediaUploadRetryBase: Duration = 5.seconds,
) : SyncService {
    private val scope = CoroutineScope(dispatcher + SupervisorJob())
    private val lock = Any()

    private val _state = MutableStateFlow<SyncConnectionState>(SyncConnectionState.Connecting)

    // Guarded by `lock`.
    private var runJob: Job? = null
    private var liveConnection: JournalConnection? = null
    private var viewingConvoID: String? = null
    private var backoffJob: Job? = null
    private var refreshJob: Job? = null
    private var attempt = 0
    private var pathChangeReconnect = false
    private var storeEpoch = 0
    /// Background store housekeeping for this session. Attached after
    /// construction (it is built from the same store) and poked when a
    /// replay reaches the live cursor — the "whichever comes first" half of
    /// the first-run rule, with `JournalMaintenance.start()`'s delay as the
    /// other half (apple #212).
    private var maintenance: JournalMaintenance? = null
    /// App-layer hook for the launch timeline: fired exactly once, on the
    /// first replay that reaches the live cursor, and cleared right after so
    /// a later reconnect's Running transition never re-fires it. The engine
    /// itself never touches `LaunchTimeline` (Apple's R7).
    private var catchUpCompleteHandler: (() -> Unit)? = null
    private val readyWaiters = mutableListOf<CancellableContinuation<Unit>>()
    private val lastSessionStatus = mutableMapOf<String, SessionStatusUpdate>()

    // MARK: Sync scope state (guarded by `lock`)

    /// This device's sync scope (protocol "Sync scope"), named in every
    /// hello. On [SyncScope.FOR_YOU] the socket carries the tracker,
    /// missions, the Coordinator conversation and conversation metadata,
    /// plus the conversation on screen; any other conversation is fetched
    /// when it is opened ([catchUpConversation]).
    private val _syncScope = MutableStateFlow(syncScope)
    /// The scope the live socket's `hello_ok` said it got; `null` from a
    /// journal that predates the field (it sends everything).
    private var liveHelloSync: SyncScope? = null
    /// Whether the live [SyncScope.FOR_YOU] socket's replay is over (its
    /// `cursor` frame arrived). Until then the journal holds back the
    /// socket's live frames, so a conversation fetched then could miss what
    /// lands between the fetch and the end of the replay.
    private var scopedReplayDone = false
    /// Conversations on screen fetched since the live socket came up: only
    /// these are known to be complete up to the cursor.
    private val caughtUpViewed = mutableSetOf<String>()
    /// Fetched on this socket, waiting for their settle read, with the
    /// viewing generation they were fetched in: not fetched again while that
    /// viewing lasts. A chat reopened since is fetched afresh.
    private val settlingViewed = mutableMapOf<String, Int>()
    /// Conversation → the socket its running fetch belongs to. A fetch from
    /// a socket since replaced must not hold back the new socket's.
    private val catchUpsInFlight = mutableMapOf<String, JournalConnection>()
    /// The head the current socket's replay is heading for: how far behind a
    /// chat opened mid-replay still is.
    private var replayHead: Pair<JournalConnection, Long>? = null
    /// Conversation → the socket whose replay its open-screen fetch is
    /// running ahead of. One at a time per conversation and socket.
    private val openScreenFetches = mutableMapOf<String, JournalConnection>()
    /// Bumped whenever the conversation on screen changes. A fetch that
    /// sees it move while it runs may predate events the socket never
    /// carried, so it does not mark the conversation complete.
    private var viewingGeneration = 0
    private val _fetchingConversations = MutableStateFlow<Set<String>>(emptySet())
    private val historyResetListeners = mutableMapOf<UUID, Pair<String, () -> Unit>>()
    /// When the current catch-up began (ms since boot), for [stats].
    private var catchUpStartedAt: Long? = null
    /// How many chat lists are on screen now.
    private var chatListsOnScreen = 0
    /// Serialises viewing changes (the local owner, the departure mark and
    /// the socket op) and a fetched chat's late settle write against them.
    private val viewingMutex = Mutex()
    /// Serialises sync scope changes.
    private val scopeMutex = Mutex()
    /// When the chat list last asked for a [SyncScope.FOR_YOU] refresh.
    private var lastListRefreshAt: Long? = null

    // Fan-out registries: id -> (convoID filter, delivery callback). Guarded by `lock`.
    private val ephemeralListeners = mutableMapOf<UUID, Pair<String, (EphemeralUpdate) -> Unit>>()
    private val activityListeners = mutableMapOf<UUID, Pair<String, (ActivityUpdate) -> Unit>>()
    private val toolStreamListeners = mutableMapOf<UUID, Pair<String, (ToolStreamUpdate) -> Unit>>()
    private val sessionStatusListeners = mutableMapOf<UUID, Pair<String, (SessionStatusUpdate) -> Unit>>()
    private val newConvoListeners = mutableMapOf<UUID, (String) -> Unit>()
    /// Tracker markers (`item` events) as they are applied — the invalidation
    /// feed for `ItemsSync`. Keyed like the other listener maps.
    private val itemMarkerListeners = mutableMapOf<UUID, (Pair<String, ItemMarkerEvent>) -> Unit>()
    /// The user's journal-held settings as `hello_ok` and `settings` frames
    /// carry them — the settings screen's live feed.
    private val settingsListeners = mutableMapOf<UUID, (UserSettings) -> Unit>()
    private val defaultsListeners = mutableMapOf<UUID, (NewChatDefaults) -> Unit>()
    private val notifyListeners = mutableMapOf<UUID, (NotifySettings) -> Unit>()
    /// Live `box_status` frames as `(deviceID, report)` — New Chat's feed.
    private val boxStatusListeners = mutableMapOf<UUID, (Pair<Long, BoxStatus>) -> Unit>()
    private val boxDefaultsListeners = mutableMapOf<UUID, (BoxDefaultsUpdate) -> Unit>()
    /// Mission markers (`mission` and `milestone` events) — the invalidation
    /// feed for `MissionsSync`. One map for both types.
    private val missionMarkerListeners = mutableMapOf<UUID, (Pair<String, MissionMarker>) -> Unit>()
    /// Memory markers (`memory` events) — the invalidation feed for
    /// `MemoriesSync`. Keyed like the other listener maps.
    private val memoryMarkerListeners = mutableMapOf<UUID, (Pair<String, MemoryMarkerEvent>) -> Unit>()
    private val routineMarkerListeners = mutableMapOf<UUID, (RoutineMarkerEvent) -> Unit>()
    /// Routine markers (`routine` events: a create, edit, delete or fire)
    /// as they are applied, live AND from a reconnect replay. The Routines
    /// screen refetches its list on each. Mirrors [memoryMarkers].
    fun routineMarkers(): Flow<RoutineMarkerEvent> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { routineMarkerListeners[id] = { m -> trySend(m) } }
        awaitClose { synchronized(lock) { routineMarkerListeners.remove(id) } }
    }

    /// The Coordinator setting's live feed — `CoordinatorSync` subscribes.
    private val coordinatorListeners = mutableMapOf<UUID, (CoordinatorUpdate) -> Unit>()
    /// The latest journal answer about the Coordinator, replayed to a new
    /// [coordinatorUpdates] subscriber (matron-apple's
    /// `lastCoordinatorSnapshot`). Null until the journal has said.
    private var lastCoordinatorSnapshot: CoordinatorUpdate.Snapshot? = null
    /// The newest `hello_ok`'s head seq: a `coordinator` event at or below
    /// it is already reflected in that hello's snapshot (a reconnect's
    /// backlog replays after the hello) and is dropped rather than
    /// reapplied over fresh truth.
    private var lastHelloHeadSeq: Long? = null
    /// The user's pinned desk chats, from `hello_ok`, the snapshot and live
    /// `pins` frames. [pinsHeard] separates "not heard yet" from a heard
    /// null ("this journal has no pins").
    private val pinsListeners = mutableMapOf<UUID, (List<ConvoPin>?) -> Unit>()
    private var pinsHeard = false
    private var lastPins: List<ConvoPin>? = null
    /// Bumped by every live answer about pins or the Coordinator (a hello,
    /// a `pins` frame, a `coordinator` event). A snapshot fetched across a
    /// bump is older than what already landed, so its copy of those two
    /// settings is dropped (its conversations still apply).
    private var settingsEpoch = 0
    /// Live-born top-level convos whose auto-open verdict is still waiting
    /// on their title: the first frame was neither the `convo_meta` that
    /// carries it nor a message (see [considerAutoOpen]). Guarded by `lock`.
    /// Scoped to ONE live connection: cleared on connect, on [endSync] and on
    /// a `snapshot_required` wipe. A convo parked when the socket drops
    /// already has its store row, so after the reconnect it is "not new" and
    /// — with the set cleared — its next live message cannot publish it; it
    /// simply does not auto-open, like any convo born in a reconnect backlog
    /// (Bugbot, PR #67: a room parked across a drop was opened by its next
    /// live message).
    private val pendingAutoOpen = mutableSetOf<String>()

    // MARK: Offline outbox state (guarded by `lock`)

    /// Rows already written to the CURRENT socket. A row stays in the outbox
    /// until its journal frame confirms delivery, so without this set every
    /// extra flush pass on the same connection would resend it. Cleared on
    /// each new connection: the server's idem key (folded from `local_id`)
    /// dedups the once-per-connection resend of anything that actually landed
    /// but wasn't confirmed before the socket died.
    private val sentOnThisConnection = mutableSetOf<String>()

    /// FIFO of the same localIDs, in write order. A server rejection frame
    /// (`op:'error', ref:'send'`) names only the op, not the row — but the
    /// socket is processed in order on both ends, so the rejection belongs to
    /// the oldest write that hasn't been confirmed or failed yet.
    private val sendOrderThisConnection = mutableListOf<String>()

    /// LocalID → blobRef of media sends ([ClientOp.SendMedia]) on the current
    /// socket. Media goes over the wire as `op:"send"` too, so it must occupy
    /// its slot in [sendOrderThisConnection]: a rejection that pops a media
    /// entry is consumed there (media has no durable row to mark) instead of
    /// falling through and failing an unrelated queued text row (bugbot "Media
    /// send errors fail outbox text"). A slot is retired when the own media
    /// journal frame echoes its blobRef back — delivery confirmed — so a stale
    /// entry can't swallow a later text rejection (bugbot "Stale media slots
    /// swallow send errors").
    private val mediaSendsThisConnection = mutableMapOf<String, String>()

    /// Single-flight latch for [flushOutbox].
    private var flushingOutbox = false

    /// Set when a flush is requested while one is running: the running flush
    /// re-drains before releasing the latch, so a row enqueued after the
    /// in-flight flush's last outbox read can't strand until the next
    /// reconnect (bugbot "Concurrent flush task dropped").
    private var flushRequestedWhileBusy = false

    private class PendingRPC(
        val op: ClientOp,
        val notReadyBackoff: Duration,
        var resendsRemaining: Int,
        val continuation: CancellableContinuation<RPCReply>,
    )
    private val rpcPending = mutableMapOf<String, PendingRPC>()

    /// Signals the run loop's frame collection to exit on `snapshot_required`
    /// after the mirror has been wiped, falling through to reconnect.
    private class SnapshotRequiredExit : Exception()

    fun attachMaintenance(sweeper: JournalMaintenance) {
        synchronized(lock) {
            if (maintenance == null) maintenance = sweeper
        }
    }

    /// The composition root installs this from a coroutine that races the
    /// UI's `start()` — if the engine is already Running by the time it
    /// lands, storing it would leave it waiting for a transition that
    /// already happened and, absent a reconnect, never happens again. Fire
    /// immediately in that case instead of storing it.
    fun setCatchUpCompleteHandler(handler: () -> Unit) {
        val fireNow = synchronized(lock) {
            if (_state.value is SyncConnectionState.Running) {
                true
            } else {
                catchUpCompleteHandler = handler
                false
            }
        }
        if (fireNow) handler()
    }

    // MARK: Lifecycle
    //
    // [SyncService] conformance. The engine keeps its own `beginSync`/`endSync`
    // names (called directly by engine tests and the composition root);
    // `start`/`stop` delegate so the service protocol layers on cleanly.

    override suspend fun start() = beginSync()

    override suspend fun stop() = endSync()

    fun beginSync() {
        synchronized(lock) {
            if (runJob != null) return
            stoppedForAuth = false
            attempt = 0
            runJob = scope.launch { runLoop() }
        }
    }

    suspend fun endSync() {
        val job: Job?
        val backoff: Job?
        val refresh: Job?
        val conn: JournalConnection?
        val waiters: List<CancellableContinuation<Unit>>
        val rpc: List<PendingRPC>
        synchronized(lock) {
            job = runJob; runJob = null
            backoff = backoffJob; backoffJob = null
            refresh = refreshJob; refreshJob = null
            conn = liveConnection; liveConnection = null
            pathChangeReconnect = false
            // Drop the status replay cache with the connection: values here are
            // only as fresh as the live stream, and a future beginSync()'s
            // `viewing` replay repopulates it.
            lastSessionStatus.clear()
            pendingAutoOpen.clear()
            caughtUpViewed.clear()
            settlingViewed.clear()
            catchUpsInFlight.clear()
            scopedReplayDone = false
            waiters = readyWaiters.toList(); readyWaiters.clear()
            rpc = rpcPending.values.toList(); rpcPending.clear()
        }
        backoff?.cancel()
        refresh?.cancel()
        conn?.close()
        waiters.forEach { it.resumeWith(Result.failure(JournalSyncError.Offline)) }
        rpc.forEach { it.continuation.resumeWith(Result.failure(RPCRequestError.Offline)) }
        // Kill the run loop FIRST and wait for it to fully die. Everything that
        // spawns into the engine scope (indexForSearch, refreshJob, RPC resends)
        // originates from the run loop, so once it's gone nothing new can appear.
        // A one-shot children snapshot (the earlier approach) raced the loop's
        // cancellation unwind: between cancel() and the next suspension it could
        // run one more handleFrame/reconnect step and launch a fresh detached
        // writer AFTER the snapshot — a straggler that could still land a write
        // after signOut()'s wipe(). Joining the run loop closes that spawn source,
        // then we drain any remaining detached children, looping until the scope
        // is quiescent so a child spawned during another's unwind can't slip
        // through. Waiters/RPCs are already failed above, so this join can't
        // reintroduce the hang `endSyncFailsReadyWaitersInsteadOfHanging` guards;
        // `self` is excluded so endSync is deadlock-free from within engine work.
        val self = coroutineContext[Job]
        if (job !== self) job?.cancelAndJoin()
        while (true) {
            val remaining = scope.coroutineContext[Job]?.children
                ?.filter { it !== self }?.toList().orEmpty()
            if (remaining.isEmpty()) break
            remaining.forEach { it.cancelAndJoin() }
        }
        // Don't clobber a terminal offline reason (e.g. auth revocation) set
        // before endSync() was called.
        if (_state.value !is SyncConnectionState.Offline) {
            setState(SyncConnectionState.Offline(null))
        }
    }

    override fun isRunning(): Boolean = synchronized(lock) { runJob != null }

    override suspend fun waitUntilReady() {
        suspendCancellableCoroutine<Unit> { cont ->
            synchronized(lock) {
                when {
                    _state.value is SyncConnectionState.Running -> cont.resumeWith(Result.success(Unit))
                    runJob == null -> cont.resumeWith(Result.failure(JournalSyncError.Offline))
                    else -> {
                        readyWaiters.add(cont)
                        cont.invokeOnCancellation { synchronized(lock) { readyWaiters.remove(cont) } }
                    }
                }
            }
        }
    }

    /// Cancels an in-flight backoff sleep so a reconnect is attempted now.
    fun nudge() {
        synchronized(lock) { backoffJob }?.cancel()
    }

    /// Android network-availability seam (analogue of the Apple path monitor).
    /// Mid-backoff, retry now on the fresh path; otherwise close the live
    /// socket and route the run loop straight back to `.connecting`.
    /// The device token the next hello sends. Replaced when unlocking the
    /// account gives this device a new one ([replaceToken]).
    @Volatile
    private var token: String = token

    /// Told what the socket says about the account lock (a `panic` frame, a
    /// refused or accepted hello). Null in hosts that do not watch for it.
    @Volatile
    var accountLock: AccountLockListening? = null

    /// The token the current connect attempt's hello carries.
    @Volatile
    private var attemptToken: String = token

    /// Starts using [newToken]: the socket opened with the old one is closed
    /// and the next hello carries the new one.
    fun replaceToken(newToken: String) {
        // A hello sent with the old token just before the swap may have been
        // refused as a sign-out and stopped the loop: the new token restarts
        // it. Swapped and checked under the lock the refusal handlers take.
        val restart = synchronized(lock) {
            token = newToken
            stoppedForAuth.also { stoppedForAuth = false }
        }
        if (restart) beginSync() else onNetworkAvailable()
    }

    /// The loop stopped because the server refused this device's token.
    private var stoppedForAuth = false

    /// The network came back, or the app came to the front: forget the
    /// backoff and connect now. A live socket is left alone unless
    /// [networkChanged] (it was opened over a network that is no longer the
    /// default one, so it is dead or about to be).
    fun reconnectNow(networkChanged: Boolean) {
        var shake: Job? = null
        val conn = synchronized(lock) {
            attempt = 0
            if (!networkChanged) return@synchronized null
            // Counted even with nothing to close: a connection being set up
            // right now is checked against this before it is used.
            networkEpoch += 1
            if (liveConnection != null) {
                pathChangeReconnect = true
                liveConnection
            } else {
                // Still connecting, over the network that just went away:
                // give that attempt up instead of waiting out its timeout.
                shake = handshake?.also { pathChangeReconnect = true }
                null
            }
        }
        when {
            conn != null -> conn.close()
            shake != null -> shake?.cancel()
            else -> nudge()
        }
    }

    /// The connect-and-hello in progress, if any. Guarded by `lock`.
    private var handshake: Job? = null

    /// Goes up at every network change ([reconnectNow]). A connection is
    /// only used if it was set up entirely within one value. Guarded by `lock`.
    private var networkEpoch = 0

    /// The network changed under a handshake ([reconnectNow]); the loop
    /// connects again at once.
    private class HandshakeAbandoned : Exception("The network changed while connecting.")

    /// Runs the connect-and-hello so that [reconnectNow] can give it up.
    /// [startedAt] is [networkEpoch] as the attempt began; [discard] closes
    /// a result that was produced but will never be handed to the caller.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun <T> abandonableHandshake(startedAt: Int, discard: (T) -> Unit, block: suspend () -> T): T = supervisorScope {
        val work = async { block() }
        // The network may have changed between the caller reading the epoch
        // and this registration, with nothing yet for [reconnectNow] to cancel.
        val alreadyChanged = synchronized(lock) {
            handshake = work
            // Whatever way this attempt now ends (cancelled here, or failed
            // by itself first), the next one follows at once, not after a
            // backoff.
            (networkEpoch != startedAt).also { if (it) pathChangeReconnect = true }
        }
        if (alreadyChanged) work.cancel()
        try {
            work.await()
        } catch (e: CancellationException) {
            // The attempt may have finished just as this wait was called
            // off: its socket is then nobody's, and must not stay open.
            if (work.isCompleted && !work.isCancelled) runCatching { discard(work.getCompleted()) }
            // Cancelled from [reconnectNow], not with the loop itself.
            if (work.isCancelled && currentCoroutineContext().isActive) {
                synchronized(lock) { pathChangeReconnect = true }
                throw HandshakeAbandoned()
            }
            throw e
        } finally {
            synchronized(lock) { if (handshake === work) handshake = null }
        }
    }

    fun onNetworkAvailable() {
        val conn = synchronized(lock) {
            if (liveConnection == null) return@synchronized null
            pathChangeReconnect = true
            liveConnection
        }
        if (conn == null) nudge() else conn.close()
    }

    // MARK: Public surface

    suspend fun sendOp(op: ClientOp) {
        val connection = synchronized(lock) { liveConnection } ?: throw JournalSyncError.Offline
        // An answer sent directly (a queued message's Edit, Save or Cancel)
        // shares the `prompt_reply` refusal namespace with queued answers:
        // it takes its place in the order, so a refusal of it is not
        // charged to a queued answer written before or after. The place is
        // taken BEFORE the write (a refusal can come back at once) and
        // given up if the write fails.
        if (op is ClientOp.PromptReply) {
            // Taking the place and writing are one step ([promptWriteMutex]),
            // shared with the queued answers' writes: the order of places is
            // then the order on the wire.
            promptWriteMutex.withLock {
                val directID = synchronized(lock) {
                    val id = "direct:" + java.util.UUID.randomUUID()
                    directPromptReplies[id] = DirectPromptReply(op.convoID, op.targetSeq, op.choice, op.text)
                    promptRepliesThisConnection.add(id)
                    id
                }
                try {
                    // A direct answer is written once; it still carries an
                    // id of its own, like every prompt answer.
                    connection.send(if (op.localID == null) op.copy(localID = java.util.UUID.randomUUID().toString()) else op)
                } catch (e: Throwable) {
                    synchronized(lock) { promptRepliesThisConnection.remove(directID); directPromptReplies.remove(directID) }
                    throw e
                }
            }
        } else {
            connection.send(op)
        }
        // Media shares the `op:"send"` wire namespace with outbox flushes, so
        // it must take its slot in the rejection-attribution FIFO.
        if (op is ClientOp.SendMedia) {
            synchronized(lock) {
                mediaSendsThisConnection[op.localID] = op.blobRef
                sendOrderThisConnection.add(op.localID)
            }
        }
    }

    // MARK: Prompt answers

    /// Answers written to the CURRENT socket, in write order: a refusal
    /// frame (`op:'error', ref:'prompt_reply'`) names only the op, so it
    /// belongs to the oldest write not yet confirmed. Guarded by `lock`.
    private val promptRepliesThisConnection = mutableListOf<String>()

    /// Answers written directly with [sendOp], by their place-holder id in
    /// [promptRepliesThisConnection]. Guarded by `lock`.
    private val directPromptReplies = mutableMapOf<String, DirectPromptReply>()
    private data class DirectPromptReply(val convoID: String, val targetSeq: Long, val choice: String?, val text: String?)
    private val promptFlushMutex = Mutex()

    /// Held across "take a place in [promptRepliesThisConnection]" and the
    /// socket write, for queued and directly sent answers alike.
    private val promptWriteMutex = Mutex()

    /// Answers a prompt, durably: the answer is stored first and stays
    /// queued until the journal's own `prompt_reply` row for it is seen, so
    /// one given offline, or written to a connection that had quietly died,
    /// still arrives. Never throws for being offline.
    ///
    /// The journal cannot recognise a repeated answer (a `prompt_reply`
    /// carries no id it dedupes on), so an answer already written to an
    /// earlier connection is only sent again after checking, locally and
    /// then with the journal, that it is not already there
    /// ([promptReplyAlreadyJournaled]).
    suspend fun sendPromptReply(convoID: String, targetSeq: Long, choice: String?, text: String?): String {
        val entry = promptReplies.add(convoID, targetSeq, choice, text, clock())
        if (synchronized(lock) { liveConnection } != null) scope.launch { flushPromptReplies() }
        return entry.id
    }

    /// Whether any prompt answer is still waiting for the journal (the
    /// background catch-up gives them a moment to leave).
    fun hasPendingPromptReplies(): Boolean = promptReplies.pending().isNotEmpty()

    /// The user's retry of an answer the journal refused.
    suspend fun retryPromptReply(id: String) {
        promptReplies.entry(id) ?: return
        // The same answer, so the same id: it goes back in the queue as it is.
        promptReplies.clearRefusal(id)
        if (synchronized(lock) { liveConnection } != null) scope.launch { flushPromptReplies() }
    }

    fun discardPromptReply(id: String) {
        promptReplies.remove(id)
        synchronized(lock) { promptRepliesThisConnection.remove(id) }
    }

    /// Writes every waiting answer not yet written to this connection,
    /// oldest first. One that an earlier connection already carried is
    /// checked first, and dropped when the journal has it.
    ///
    /// [replayDone] false (the socket is up, its replay may still be
    /// running) holds back an already-written answer when there is no way
    /// to ask the journal: the replay may be about to bring its row.
    private suspend fun flushPromptReplies(replayDone: Boolean = true) = promptFlushMutex.withLock {
        var unknown = false
        for (entry in promptReplies.pending()) {
            val connection = synchronized(lock) { liveConnection } ?: return@withLock
            if (synchronized(lock) { entry.id in promptRepliesThisConnection }) continue
            if (entry.attempts > 0) {
                if (!replayDone && pages == null) continue
                when (promptReplyAlreadyJournaled(entry)) {
                    true -> { promptReplies.remove(entry.id); continue }
                    // Could not find out: sending now might answer twice.
                    null -> { unknown = true; continue }
                    false -> Unit
                }
            }
            // The check above waits on the journal. The replay may have
            // brought this answer's row meanwhile and taken it off the queue
            // (or the user discarded it): then there is nothing to send.
            if (promptReplies.entry(entry.id)?.isRefused != false) continue
            // Marked before the write: only a written answer is confirmed
            // by its journal row.
            promptReplies.markAttempt(entry.id)
            try {
                promptWriteMutex.withLock {
                    // The place before the write: a refusal can come straight back.
                    synchronized(lock) { promptRepliesThisConnection.add(entry.id) }
                    try {
                        // The queued row's id, the same on every attempt.
                        connection.send(ClientOp.PromptReply(entry.convoID, entry.targetSeq, entry.choice, entry.text, localID = entry.id))
                    } catch (e: Throwable) {
                        synchronized(lock) { promptRepliesThisConnection.remove(entry.id) }
                        throw e
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                MatronDebug.breadcrumb("prompt answer flush stopped — socket write failed: $e")
                // Still only on this device: the card goes on saying so.
                promptReplies.markWriteFailed(entry.id)
                return@withLock
            }
        }
        if (unknown) schedulePromptReplyRecheck()
    }

    private var promptReplyRecheck: Job? = null

    /// The journal could not be asked about an answer: ask again shortly,
    /// while the connection lasts.
    private fun schedulePromptReplyRecheck() {
        synchronized(lock) {
            if (promptReplyRecheck?.isActive == true) return
            promptReplyRecheck = scope.launch {
                delay(PROMPT_REPLY_RECHECK)
                synchronized(lock) { promptReplyRecheck = null }
                flushPromptReplies()
            }
        }
    }

    /// Whether the journal already holds [entry]: in the local mirror, or
    /// in the conversation's newest page. `null` when the journal could not
    /// be asked.
    private suspend fun promptReplyAlreadyJournaled(entry: PendingPromptReply): Boolean? {
        fun JournalEvent.isThisAnswer() = sender == ownSender && type == JournalEventType.PROMPT_REPLY &&
            payload.longOrNull("target_seq") == entry.targetSeq &&
            payload.stringOrNull("choice") == entry.choice && payload.stringOrNull("text") == entry.text
        val stored = runCatching { store.promptRepliesAfter(entry.convoID, entry.targetSeq) }.getOrDefault(emptyList())
        if (stored.any { it.isThisAnswer() }) return true
        val pages = pages ?: return false
        return try {
            pages.messages(entry.convoID, null, PROMPT_REPLY_CHECK_PAGE).any { it.isThisAnswer() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
    }

    /// An own `prompt_reply` row: the queued answer it carries is delivered.
    private fun confirmPromptReply(event: JournalEvent) {
        if (event.sender != ownSender || event.type != JournalEventType.PROMPT_REPLY) return
        val target = event.payload.longOrNull("target_seq") ?: return
        val choice = event.payload.stringOrNull("choice")
        val text = event.payload.stringOrNull("text")
        val id = promptReplies.confirm(event.convoID, target, choice, text)
        synchronized(lock) {
            if (id != null) {
                promptRepliesThisConnection.remove(id)
            } else {
                // A directly sent answer's row: its place-holder has done its job.
                val direct = DirectPromptReply(event.convoID, target, choice, text)
                val held = promptRepliesThisConnection.firstOrNull { directPromptReplies[it] == direct } ?: return
                promptRepliesThisConnection.remove(held)
                directPromptReplies.remove(held)
            }
        }
    }

    /// The journal refused an answer (a read-only chat, say): sending it
    /// again unchanged cannot work, so it stops and says so.
    private fun handlePromptReplyRejected(code: String, detail: String?) {
        while (true) {
            val id = synchronized(lock) {
                if (promptRepliesThisConnection.isEmpty()) null else promptRepliesThisConnection.removeAt(0)
            } ?: return
            // The refusal is a directly sent answer's: nothing queued to mark.
            if (synchronized(lock) { directPromptReplies.remove(id) } != null) return
            if (promptReplies.entry(id) == null) continue // confirmed or discarded
            MatronDebug.breadcrumb("server rejected prompt answer $id: $code")
            promptReplies.markRefused(id, detail ?: code)
            return
        }
    }

    // MARK: Offline outbox

    /// Queue-and-flush text send — the offline-tolerant replacement for
    /// `sendOp(ClientOp.Send(...))`. The message is durably enqueued first (it
    /// survives relaunch and renders as a queued/sending echo via
    /// [JournalStore.outboxFlow]), then flushed immediately when a connection
    /// is live. Never throws for being offline; only a store write failure
    /// (disk) escapes, so the composer can keep the text.
    suspend fun sendMessage(convoID: String, body: String, localID: String) {
        store.outboxInsert(localID = localID, convoID = convoID, body = body)
        if (synchronized(lock) { liveConnection } != null) {
            scope.launch { flushOutbox() }
        } else {
            onQueuedWithoutConnection?.invoke()
        }
    }

    /// Tap-to-retry for a failed (or stuck-queued) outbox row: requeues it,
    /// clears its sent-marker so it's eligible on this connection again, and
    /// kicks a flush — or, when offline, cancels any backoff sleep so the
    /// reconnect (and its connect-flush) happens now.
    suspend fun retryOutboxItem(localID: String) {
        if (runCatching { store.mediaOutboxRow(localID) }.getOrNull() != null) {
            retryMediaOutboxItem(localID)
            return
        }
        runCatching { store.outboxRequeue(localID) }
        val live = synchronized(lock) {
            sentOnThisConnection.remove(localID)
            liveConnection != null
        }
        if (live) scope.launch { flushOutbox() } else nudge()
    }

    /// Removes an unsent message the user chose to discard.
    suspend fun discardOutboxItem(localID: String) {
        runCatching { store.outboxDelete(localID) }
        // A queued attachment's row, and its file, when that is what it is.
        runCatching { store.mediaOutboxDelete(localID) }
        synchronized(lock) { sentOnThisConnection.remove(localID) }
        // What waited behind it in its conversation can go now.
        if (synchronized(lock) { liveConnection } != null) scope.launch { flushOutbox() }
    }

    /// Whether any queued sends are still awaiting delivery confirmation. The
    /// background catch-up worker polls this so a send-then-pocket flush can
    /// finish before it returns.
    suspend fun hasPendingOutbox(): Boolean =
        runCatching { store.outboxPending().isNotEmpty() || store.mediaOutboxPending().isNotEmpty() }
            .getOrDefault(false)

    /// Whether any queued text message is still waiting. The share screen
    /// waits on this alone before it closes: its own attachments are sent
    /// directly, and an attachment queued earlier keeps its place in the
    /// queue and uploads on the next run rather than holding the screen.
    suspend fun hasPendingTextOutbox(): Boolean =
        runCatching { store.outboxPending().isNotEmpty() }.getOrDefault(false)

    /// Whether any queued attachment is still waiting (uploads take longer
    /// than text, so the background catch-up gives them more time).
    suspend fun hasPendingMediaOutbox(): Boolean =
        runCatching { store.mediaOutboxPending().isNotEmpty() }.getOrDefault(false)

    /// A post-hello `{op:'error', ref:'send'}` frame: the server REJECTED a
    /// send op (validation), so retrying it unchanged can never succeed — flip
    /// the row to failed (surfacing "Not delivered — tap to retry") instead of
    /// leaving it silently re-flushing on every reconnect forever (bugbot
    /// "Send rejections never mark rows failed"). The frame carries no row id;
    /// FIFO ordering picks the victim (see [sendOrderThisConnection]) — one
    /// slot per WRITE, so a retried row legitimately holds two slots. Each
    /// popped slot is dispatched on its row's state: confirmed-deleted rows
    /// are skipped (in-order delivery means their op succeeded before this
    /// error was emitted), already-failed rows ABSORB the rejection (it's the
    /// duplicate write of the same rejected content — falling through would
    /// misattribute it to the next in-flight send; bugbot "Retry duplicates
    /// send rejection FIFO"), and queued rows are flipped to failed.
    private suspend fun handleSendRejected(code: String, detail: String?) {
        while (true) {
            val localID = synchronized(lock) {
                if (sendOrderThisConnection.isEmpty()) null else sendOrderThisConnection.removeAt(0)
            } ?: return
            val wasMedia = synchronized(lock) { mediaSendsThisConnection.remove(localID) != null }
            // A queued attachment has a row to fail, like a text send. A row
            // that has already failed is the rejection of a second write of
            // it (a retry on this connection): absorbed, as for text.
            val media = runCatching { store.mediaOutboxRow(localID) }.getOrNull()
            if (media != null) {
                MatronDebug.breadcrumb("server rejected queued media send $localID: $code ${detail ?: ""}")
                if (media.state == OutboxEntity.STATE_QUEUED) {
                    runCatching { store.mediaOutboxMarkFailed(localID, detail ?: code) }
                    synchronized(lock) { sentOnThisConnection.remove(localID) }
                    scope.launch { flushOutbox() }
                }
                return
            }
            if (wasMedia) {
                // The rejected op was a direct media send: consume the rejection here.
                // There's no durable row to flip — the upload path surfaced any
                // synchronous error, and an async rejection is lost (as on iOS).
                MatronDebug.breadcrumb("server rejected media send $localID: $code ${detail ?: ""}")
                return
            }
            val row = runCatching { store.outboxRow(localID) }.getOrNull()
            when {
                row == null -> continue // confirmed-deleted (or discarded): its op succeeded
                row.state == OutboxEntity.STATE_FAILED -> {
                    MatronDebug.breadcrumb("server rejected duplicate write of failed send $localID: $code")
                    return
                }
                else -> {
                    MatronDebug.breadcrumb("server rejected send $localID: $code ${detail ?: ""}")
                    runCatching { store.outboxMarkFailed(localID, detail ?: code) }
                    synchronized(lock) { sentOnThisConnection.remove(localID) }
                    return
                }
            }
        }
    }

    /// Retires the rejection-FIFO slot of a delivered media send, matched by
    /// the `blob_ref` its journal payload echoes (oldest first when the same
    /// blob was sent twice).
    private fun confirmMediaSend(blobRef: String) {
        synchronized(lock) {
            val localID = sendOrderThisConnection.firstOrNull { mediaSendsThisConnection[it] == blobRef }
                ?: return
            sendOrderThisConnection.remove(localID)
            mediaSendsThisConnection.remove(localID)
        }
    }

    /// Sends every queued outbox row not yet written to the current
    /// connection, oldest first, coalescing concurrent callers behind a
    /// single-flight latch that re-drains when a request landed mid-flush.
    private suspend fun flushOutbox() {
        synchronized(lock) {
            if (flushingOutbox) {
                // A flush is mid-flight and may already have taken its last
                // outbox read; flag it to re-drain so the row that prompted
                // this call can't be skipped until the next reconnect.
                flushRequestedWhileBusy = true
                return
            }
            flushingOutbox = true
            flushRequestedWhileBusy = false
            flushRetryJob?.cancel()
            flushRetryJob = null
        }
        var released = false
        try {
            while (!released) {
                drainOutbox()
                flushOwedReadMarkers()
                // Asked and let go in one step: a request that comes between
                // the two would be noted for a flush that is already over.
                synchronized(lock) {
                    if (flushRequestedWhileBusy) {
                        flushRequestedWhileBusy = false
                    } else {
                        flushingOutbox = false
                        released = true
                    }
                }
            }
        } finally {
            if (!released) synchronized(lock) { flushingOutbox = false }
        }
    }

    /// `null` when the queue could not be read. A cancelled read is not one
    /// of those: the pass it belongs to is over.
    private suspend fun <T> readQueue(read: suspend () -> List<T>): List<T>? = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        MatronDebug.breadcrumb("send queue could not be read: ${e.javaClass.simpleName}")
        null
    }

    private var flushRetryJob: Job? = null

    /// One more flush, shortly: the queue could not be read, and nothing else
    /// is coming to ask for it.
    private fun scheduleFlushRetry() {
        synchronized(lock) {
            if (flushRetryJob != null) return
            flushRetryJob = scope.launch {
                delay(mediaUploadRetryBase)
                // Not this job any more once it runs: the flush cancels the
                // pending retry, and must not cancel itself.
                synchronized(lock) { flushRetryJob = null }
                flushOutbox()
            }
        }
    }

    /// Tells the journal [convoID] is read up to [upToSeq]. With no
    /// connection the marker is remembered and sent at the next connect,
    /// so a chat read offline does not come back as unread on other devices
    /// (or here, when the journal's own count is next taken).
    suspend fun markRead(convoID: String, upToSeq: Long) {
        try {
            sendOp(ClientOp.ReadMarker(convoID, upToSeq))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            // No connection, or one that died under the write: either way
            // the journal has not heard, so the marker is owed.
            store.oweReadMarker(convoID, upToSeq)
        }
    }

    /// Sends the read markers remembered while offline. One that cannot be
    /// written stays owed for the next connection.
    private suspend fun flushOwedReadMarkers() {
        val owed = runCatching { store.owedReadMarkers() }.getOrDefault(emptyMap())
        for ((convoID, seq) in owed) {
            val connection = synchronized(lock) { liveConnection } ?: return
            try {
                connection.send(ClientOp.ReadMarker(convoID, seq))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                return
            }
            runCatching { store.clearOwedReadMarker(convoID, seq) }
        }
    }

    /// One drain pass: sends every eligible queued row FIFO, stopping on the
    /// first transport failure (rows stay queued for the next connection's
    /// flush). [JournalStore.outboxMarkAttempt] runs BEFORE the write:
    /// delivery-confirmation deletes only attempted rows, and marking after a
    /// successful write would race the journal frame (a frame applied before
    /// the mark would skip the delete, and the dedup'd resend gets no fresh
    /// frame, so the row would never clear).
    private suspend fun drainOutbox() {
        while (true) {
            val connection = synchronized(lock) { liveConnection } ?: return
            when (val next = nextQueuedSend() ?: return) {
                is QueuedSend.Text -> {
                    val row = next.row
                    // If the mark can't be persisted, don't send: confirmation-delete
                    // and echo suppression only match rows with attempts > 0, so a
                    // send that goes out unmarked leaves a permanent ghost "queued"
                    // echo beside the delivered message. The row stays queued for a
                    // later flush instead (bugbot "Silent markAttempt breaks
                    // confirmation").
                    if (runCatching { store.outboxMarkAttempt(row.localID) }.isFailure) {
                        MatronDebug.breadcrumb("outbox flush stopped — markAttempt write failed for ${row.localID}")
                        return
                    }
                    try {
                        connection.send(ClientOp.Send(row.convoID, row.body, row.localID))
                        synchronized(lock) {
                            sentOnThisConnection.add(row.localID)
                            sendOrderThisConnection.add(row.localID)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        MatronDebug.breadcrumb("outbox flush stopped — socket write failed: $e")
                        return
                    }
                }
                is QueuedSend.Media -> {
                    val row = next.row
                    // Marked before the write, for the same reason as text:
                    // only an attempted row is confirmed by its journal frame.
                    if (runCatching { store.mediaOutboxMarkAttempt(row.localID) }.isFailure) {
                        MatronDebug.breadcrumb("outbox flush stopped — markAttempt write failed for media ${row.localID}")
                        return
                    }
                    try {
                        connection.send(
                            ClientOp.SendMedia(
                                convoID = row.convoID,
                                type = if (row.isImage) MediaKind.IMAGE else MediaKind.FILE,
                                blobRef = next.blobRef, name = row.name, contentType = row.contentType,
                                size = row.size.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                                caption = row.caption, batch = row.batch(), localID = row.localID,
                            )
                        )
                        synchronized(lock) {
                            sentOnThisConnection.add(row.localID)
                            // Its rejection-FIFO slot, as for any media send.
                            mediaSendsThisConnection[row.localID] = next.blobRef
                            sendOrderThisConnection.add(row.localID)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        MatronDebug.breadcrumb("outbox flush stopped — socket write of media failed: $e")
                        return
                    }
                }
            }
        }
    }

    // MARK: Offline media outbox

    private sealed interface QueuedSend {
        data class Text(val row: OutboxEntity) : QueuedSend
        data class Media(val row: MediaOutboxEntity, val blobRef: String) : QueuedSend
    }

    private fun MediaOutboxEntity.batch(): AttachmentBatchTag? =
        if (batchID != null && batchIndex != null && batchTotal != null) {
            AttachmentBatchTag(id = batchID, index = batchIndex, total = batchTotal)
        } else {
            null
        }

    /// The oldest queued row, text or attachment, not yet written to this
    /// connection. An attachment still waiting for its upload holds back
    /// everything queued after it in the same conversation, so a message
    /// typed after a voice note never arrives ahead of it; other
    /// conversations are not held. A failed row holds nothing.
    private suspend fun nextQueuedSend(): QueuedSend? {
        // A queue that cannot be read is not an empty one: with only half
        // the picture a later message could go out ahead of an earlier one.
        // Nothing is sent this pass; a flush soon after reads again.
        val texts = readQueue { store.outboxPending() }
        val media = readQueue { store.mediaOutboxPending() }
        if (texts == null || media == null) {
            scheduleFlushRetry()
            return null
        }
        val sent = synchronized(lock) { sentOnThisConnection.toSet() }
        var t = 0
        var m = 0
        val held = mutableSetOf<String>()
        while (true) {
            val nextText = texts.getOrNull(t)
            val nextMedia = media.getOrNull(m)
            val takesMedia = when {
                nextMedia != null && nextText != null -> nextMedia.createdAt <= nextText.createdAt
                nextMedia != null -> true
                nextText != null -> false
                else -> return null
            }
            if (takesMedia) {
                val row = nextMedia!!
                m += 1
                if (row.localID in sent || row.convoID in held) continue
                val blobRef = row.blobRef
                if (blobRef == null) {
                    held += row.convoID
                    continue
                }
                return QueuedSend.Media(row, blobRef)
            } else {
                val row = nextText!!
                t += 1
                if (row.localID in sent || row.convoID in held) continue
                return QueuedSend.Text(row)
            }
        }
    }

    /// Single-flight latch for [uploadQueuedMedia], and its re-run flag, as
    /// for [flushOutbox]. Guarded by `lock`.
    private var uploadingMedia = false
    private var mediaUploadRequestedWhileBusy = false
    private var mediaUploadRetryJob: Job? = null
    /// Passes in a row that left an upload waiting: what the retry backs off
    /// by. Starts over once nothing is waiting, or when the user retries.
    private var mediaUploadFailures = 0
    /// Conversations the last pass left waiting. The next one tries the
    /// others first, so a big file on a poor link doesn't delay them again.
    private var stalledUploadConvos: Set<String> = emptySet()

    /// Told when a send was queued with no connection to carry it, so the
    /// app can ask the system to wake it once there is a network.
    @Volatile
    var onQueuedWithoutConnection: (() -> Unit)? = null

    /// Serialises queueing a message's files against [sweepMediaOutboxFiles],
    /// which would otherwise see a file copied in before its row is written.
    private val mediaQueueMutex = Mutex()

    /// Queue-and-send for attachments: the media twin of [sendMessage]. The
    /// files go into the queue's folder and one row each is written
    /// before anything touches the network, so the message is kept across
    /// relaunches, draws as a waiting bubble, and goes out when there is a
    /// connection, in order, once (each row's id is its idempotency key on
    /// every attempt).
    ///
    /// [caption] rides on the first attachment. Several attachments are
    /// tagged as one batch unless they carry a tag already.
    ///
    /// Never throws for being offline. A file that can't be copied or a store
    /// write that fails throws, with the files the caller passed still
    /// where they were, so the caller can keep the message. Returns the
    /// rows' ids, in order.
    suspend fun sendMedia(
        convoID: String,
        attachments: List<QueuedMediaAttachment>,
        caption: String?,
        now: Long = clock(),
    ): List<String> {
        if (attachments.isEmpty()) return emptyList()
        val files = store.mediaOutboxFiles ?: throw IllegalStateException("This store keeps no queued media.")
        val untagged = attachments.count { it.batch == null }
        val freshBatchID = if (untagged > 1) UUID.randomUUID().toString() else null
        var freshIndex = 0
        val rows = mutableListOf<MediaOutboxEntity>()
        val copied = mutableListOf<String>()
        // Copying the files in and writing their rows is one step that a
        // cancelled caller cannot split: either every file is still the
        // caller's, or the rows are stored and name the copies. If the app is
        // stopped in the middle, [sweepMediaOutboxFiles] settles it.
        // (Two contexts: leaving a dispatcher from a cancelled caller throws.)
        mediaQueueMutex.withLock { withContext(NonCancellable) { withContext(Dispatchers.IO) {
            var stored = false
            try {
                attachments.forEachIndexed { position, attachment ->
                    val localID = UUID.randomUUID().toString()
                    val name = files.copyIn(attachment.file, localID)
                    copied += name
                    var batch = attachment.batch
                    if (batch == null && freshBatchID != null) {
                        freshIndex += 1
                        batch = AttachmentBatchTag(id = freshBatchID, index = freshIndex, total = untagged)
                    }
                    rows += MediaOutboxEntity(
                        localID = localID, convoID = convoID, createdAt = now, position = position,
                        file = name, type = if (attachment.isImage) MediaKind.IMAGE.wire else MediaKind.FILE.wire,
                        name = attachment.name, contentType = attachment.contentType,
                        size = files.file(name).length(),
                        caption = if (position == 0) caption?.takeIf { it.isNotEmpty() } else null,
                        batchID = batch?.id, batchIndex = batch?.index, batchTotal = batch?.total,
                        blobRef = null, state = OutboxEntity.STATE_QUEUED, attempts = 0, lastError = null,
                    )
                }
                store.mediaOutboxInsert(rows)
                stored = true
                files.handedOver(copied)
            } catch (e: Throwable) {
                // Never once the rows are stored: they name these files.
                if (!stored) copied.forEach { files.remove(it) }
                throw e
            }
        } } }
        if (synchronized(lock) { liveConnection } != null) {
            scope.launch { uploadQueuedMedia() }
        } else {
            onQueuedWithoutConnection?.invoke()
        }
        return rows.map { it.localID }
    }

    /// Settles what a crash left in the queue's folder: a file no row names
    /// is deleted, and so is the original of one whose row was written just
    /// before (its reply is queued). Safe at any time.
    suspend fun sweepMediaOutboxFiles() {
        val files = store.mediaOutboxFiles ?: return
        mediaQueueMutex.withLock {
            val kept = runCatching { store.mediaOutboxFileNames() }.getOrNull() ?: return
            files.settle(kept)
        }
    }

    /// Uploads every queued attachment that has no upload yet, oldest first,
    /// then lets the flush send them. One that the server refuses (too
    /// large, over quota) fails with Retry; anything else (no route, a
    /// timeout, a server error) leaves it queued and tries again later.
    private suspend fun uploadQueuedMedia() {
        synchronized(lock) {
            if (uploadingMedia) {
                mediaUploadRequestedWhileBusy = true
                return
            }
            uploadingMedia = true
            mediaUploadRequestedWhileBusy = false
            mediaUploadRetryJob?.cancel()
            mediaUploadRetryJob = null
        }
        var released = false
        try {
            while (!released) {
                uploadQueuedMediaPass()
                // In one step, as in [flushOutbox].
                synchronized(lock) {
                    if (mediaUploadRequestedWhileBusy) {
                        mediaUploadRequestedWhileBusy = false
                    } else {
                        uploadingMedia = false
                        released = true
                    }
                }
            }
        } finally {
            if (!released) synchronized(lock) { uploadingMedia = false }
        }
    }

    /// One upload at a time. One that doesn't get through holds back only its
    /// own conversation: the pass goes on to the others, and comes back to it
    /// after a wait.
    private suspend fun uploadQueuedMediaPass() {
        val upload = mediaUploader ?: return
        val files = store.mediaOutboxFiles ?: return
        val waiting = mutableSetOf<String>()
        val stalled = synchronized(lock) { stalledUploadConvos }
        while (synchronized(lock) { liveConnection } != null) {
            val rows = readQueue { store.mediaOutboxPending() }
            if (rows == null) {
                // The queue could not be read: not the same as empty.
                scheduleMediaUploadRetry()
                return
            }
            val left = rows.filter { it.blobRef == null && it.convoID !in waiting }
            val next = left.firstOrNull { it.convoID !in stalled } ?: left.firstOrNull() ?: break
            val file = files.file(next.file)
            try {
                val blobRef = upload(file, next.contentType)
                // Discarded, or signed out, while it uploaded: nothing to record.
                val row = runCatching { store.mediaOutboxRow(next.localID) }.getOrNull()
                if (row == null || row.state != OutboxEntity.STATE_QUEUED) continue
                store.mediaOutboxSetBlobRef(next.localID, blobRef)
                scope.launch { flushOutbox() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val fileGone = !file.exists()
                if (fileGone || isRefusedUpload(e)) {
                    val reason = if (fileGone) "The file is no longer on this device" else (e.message ?: e.toString())
                    MatronDebug.breadcrumb("queued media ${next.localID} failed: ${e.javaClass.simpleName}")
                    if (runCatching { store.mediaOutboxMarkFailed(next.localID, reason) }.isFailure) {
                        // Still queued: come back to it rather than spin on it.
                        scheduleMediaUploadRetry()
                        return
                    }
                    // It no longer holds back what was queued after it.
                    scope.launch { flushOutbox() }
                    continue
                }
                MatronDebug.breadcrumb("queued media ${next.localID} upload didn't get through, will retry: ${e.javaClass.simpleName}")
                waiting += next.convoID
            }
        }
        synchronized(lock) {
            stalledUploadConvos = waiting
            if (waiting.isEmpty()) mediaUploadFailures = 0
        }
        if (waiting.isNotEmpty()) scheduleMediaUploadRetry()
    }

    private fun scheduleMediaUploadRetry() {
        synchronized(lock) {
            mediaUploadFailures += 1
            val doublings = min(mediaUploadFailures - 1, 4)
            val wait = minOf(mediaUploadRetryBase * (1 shl doublings), 60.seconds)
            mediaUploadRetryJob?.cancel()
            mediaUploadRetryJob = scope.launch {
                delay(wait)
                // Not this job any more once it runs: the upload pass cancels
                // the pending retry, and must not cancel itself.
                synchronized(lock) { mediaUploadRetryJob = null }
                uploadQueuedMedia()
            }
        }
    }

    /// The user's retry of a failed (or waiting) queued attachment.
    private suspend fun retryMediaOutboxItem(localID: String) {
        runCatching { store.mediaOutboxRequeue(localID) }
        val live = synchronized(lock) {
            sentOnThisConnection.remove(localID)
            mediaUploadFailures = 0
            liveConnection != null
        }
        if (live) {
            scope.launch {
                uploadQueuedMedia()
                flushOutbox()
            }
        } else {
            onQueuedWithoutConnection?.invoke()
            nudge()
        }
    }

    /// The conversations open on screen right now: maintenance leaves their
    /// stored history alone.
    fun viewedConversationIDs(): Set<String> = synchronized(lock) { setOfNotNull(viewingConvoID) }

    suspend fun setViewing(convoID: String?): Unit = viewingMutex.withLock {
        val left = synchronized(lock) {
            val previous = viewingConvoID
            viewingConvoID = convoID
            if (previous != convoID) viewingGeneration += 1
            previous?.takeIf { it != convoID }
        }
        left?.let { noteConversationLeft(it) }
        val connection = synchronized(lock) { liveConnection }
        runCatching { connection?.send(ClientOp.Viewing(convoID)) }
        convoID?.let {
            startConversationCatchUp(it)
            startOpenScreenFetch(it)
        }
    }

    /// The timeline showing [convoID] went away. Clears the viewing set only
    /// if it still names [convoID]: a chat opened since must stay viewed
    /// (its timeline can register before the old one's teardown runs).
    suspend fun clearViewing(convoID: String): Unit = viewingMutex.withLock {
        if (synchronized(lock) { viewingConvoID } != convoID) return@withLock
        val stillViewed = synchronized(lock) {
            if (viewingConvoID != convoID) true else { viewingConvoID = null; viewingGeneration += 1; false }
        }
        if (stillViewed) return@withLock
        noteConversationLeft(convoID)
        val connection = synchronized(lock) { liveConnection }
        runCatching { connection?.send(ClientOp.Viewing(null)) }
    }

    // MARK: Sync scope

    /// This device's sync scope, for Settings.
    val syncScope: StateFlow<SyncScope> get() = _syncScope.asStateFlow()

    /// The conversations whose newest events are being fetched because they
    /// were opened ([SyncScope.FOR_YOU]): the chat shows that it is loading.
    val fetchingConversations: StateFlow<Set<String>> get() = _fetchingConversations.asStateFlow()

    /// Fires when a [SyncScope.FOR_YOU] fetch dropped [convoID]'s older
    /// stored events (they were cut off from the present by a gap): an open
    /// timeline forgets the older rows it had revealed.
    fun historyResets(convoID: String): Flow<Unit> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { historyResetListeners[id] = convoID to { trySend(Unit) } }
        awaitClose { synchronized(lock) { historyResetListeners.remove(id) } }
    }

    /// Switches this device's sync scope and reconnects under it.
    ///
    /// To [SyncScope.FOR_YOU]: the mirror stays as it is, and the switch
    /// point is recorded, since every conversation is complete up to it.
    /// Back to [SyncScope.EVERYTHING]: the mirror is missing whatever the
    /// scoped socket never carried, and nothing can tell which events those
    /// were, so the next connect rebuilds it from the snapshot, as after
    /// `snapshot_required`.
    suspend fun setSyncScope(scope: SyncScope): Unit = scopeMutex.withLock {
        // Serialised, so each change reads the scope the previous one stored.
        if (_syncScope.value == scope) return@withLock
        if (scope == SyncScope.FOR_YOU) runCatching { store.markForYouStart() }
        val connection = synchronized(lock) {
            _syncScope.value = scope
            liveConnection?.also { pathChangeReconnect = true }
        }
        // A deliberate reconnect: straight back to Connecting, no offline
        // banner (the same path as a network change). A connect still in its
        // handshake sees the change when it installs its socket.
        connection?.close()
    }

    /// Whether this device's stored session state for [convoID] follows the
    /// journal as it changes. On [SyncScope.EVERYTHING] the socket carries
    /// every conversation's `session_status`. On [SyncScope.FOR_YOU] it
    /// carries only the Coordinator conversation's; any other conversation's
    /// state is whatever the last snapshot said, which may be long out of
    /// date.
    fun followsSessionStateLive(convoID: String): Boolean = synchronized(lock) {
        _syncScope.value != SyncScope.FOR_YOU || lastCoordinatorSnapshot?.convoID == convoID
    }

    /// The chat list came on screen. On [SyncScope.FOR_YOU] most messages
    /// never reach this device, so the list's snippets, states and unread
    /// counts come from the snapshot: read it again, at most once a minute.
    fun chatListDidAppear() {
        synchronized(lock) { chatListsOnScreen += 1 }
        refreshListIfShown()
    }

    /// The app came to the front: a chat list already on screen reads the
    /// snapshot again, paced like [chatListDidAppear].
    fun appCameToFront() = refreshListIfShown()

    private fun refreshListIfShown() {
        val now = clock()
        val due = synchronized(lock) {
            if (_syncScope.value != SyncScope.FOR_YOU || liveConnection == null || chatListsOnScreen == 0) return
            val last = lastListRefreshAt
            (last == null || now - last >= LIST_REFRESH_INTERVAL_MS).also { if (it) lastListRefreshAt = now }
        }
        // The same single job a connect uses: a newer read replaces an
        // older one rather than racing it to the store.
        if (due) startRefreshSummaries()
    }

    /// The chat list went off screen (see [chatListDidAppear]).
    fun chatListDidDisappear() {
        synchronized(lock) { chatListsOnScreen = maxOf(0, chatListsOnScreen - 1) }
    }

    /// Whether a connect reads the snapshot (the chat list's titles, states
    /// and unread counts). Always on [SyncScope.EVERYTHING]. On
    /// [SyncScope.FOR_YOU] it is the whole conversation list, sub-chats
    /// included, and costly on every reconnect and background wake, so only
    /// while a chat list is on screen with the app in front; the list reads
    /// it again itself when it comes on screen.
    private fun connectReadsSnapshot(): Boolean = synchronized(lock) {
        _syncScope.value == SyncScope.EVERYTHING || chatListsOnScreen > 0
    } && (_syncScope.value == SyncScope.EVERYTHING || isAppInFront())

    /// The socket is replaying what this device missed and [convoID] is on
    /// screen: fetches its newest events now, so the chat is current while
    /// the rest of the replay is still arriving. Does nothing for a short
    /// replay, or when a fetch for this socket is already running.
    private suspend fun startOpenScreenFetch(convoID: String) {
        val source = pages ?: return
        val cursor = store.cursor()
        val (connection, epoch) = synchronized(lock) {
            val connection = liveConnection ?: return
            val head = replayHead ?: return
            if (_state.value !is SyncConnectionState.CatchingUp || head.first !== connection) return
            if (head.second - cursor < OPEN_SCREEN_FETCH_MIN_GAP) return
            if (viewingConvoID != convoID || openScreenFetches[convoID] === connection) return
            openScreenFetches[convoID] = connection
            connection to storeEpoch
        }
        scope.launch { fetchOpenScreen(source, convoID, connection, epoch) }
    }

    /// Fetches [convoID]'s newest events back to what the mirror already
    /// holds, and stores them ahead of the replay.
    ///
    /// The rows are written as history: the cursor stays where the replay has
    /// reached, so the replay still brings every event, these included
    /// ([JournalStore.applyJournal] writes over them without counting them
    /// again). On [SyncScope.FOR_YOU] the replay never carries the chat, and
    /// its own fetch after the replay ([catchUpConversation]) settles how far
    /// the conversation is complete; this one only shows it sooner.
    ///
    /// Nothing is stored when [OPEN_SCREEN_MAX_PAGES] pages do not reach back
    /// to the stored events: the newest ones would sit right under the old
    /// ones in the timeline, as if nothing came between. The chat then waits
    /// for the replay (or that fetch), as it did before.
    private suspend fun fetchOpenScreen(
        source: ConversationPageSource,
        convoID: String,
        connection: JournalConnection,
        epoch: Int,
    ) {
        try {
            val floor = if (_syncScope.value == SyncScope.FOR_YOU) store.syncedSeq(convoID) else store.cursor()
            val fetched = mutableListOf<JournalEvent>()
            var before: Long? = null
            var reaches = false
            for (i in 0 until OPEN_SCREEN_MAX_PAGES) {
                val page = source.messages(convoID, before, CONVERSATION_PAGE_SIZE).sortedBy { it.seq }
                fetched.addAll(0, page)
                val oldest = page.firstOrNull()
                if (oldest == null || page.size < CONVERSATION_PAGE_SIZE || oldest.seq <= floor + 1) {
                    reaches = true
                    break
                }
                before = oldest.seq
            }
            if (!reaches) return
            val ahead = fetched.filter { it.seq > floor }
            if (ahead.isEmpty()) return
            // Asked inside the write's transaction, so nothing lands between
            // the answer and the write. A wipe or a newer socket since: these
            // rows answer an older question. On For you only, the replay
            // ended while this ran: the fetch that follows it decides what is
            // stored from here, and may already have dropped events these
            // rows would put back.
            // Not indexed for search here: the replay indexes these events
            // when it brings them (on For you only, the fetch that follows
            // it does), and an index write from here could land after that
            // fetch dropped an event, or after a sign-out.
            store.insertHistory(ahead, onlyIf = {
                synchronized(lock) {
                    liveConnection === connection && storeEpoch == epoch &&
                        !(_syncScope.value == SyncScope.FOR_YOU && scopedReplayDone)
                }
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // The replay brings the same events; nothing is owed.
            MatronDebug.breadcrumb("open-screen fetch failed: $e")
        } finally {
            synchronized(lock) {
                if (openScreenFetches[convoID] === connection) openScreenFetches.remove(convoID)
            }
        }
    }

    /// Fetches what [convoID] is missing, unless a fetch is already running
    /// on this socket or it was fetched since this socket came up.
    /// [attempt] counts the retries after a failed fetch.
    private fun startConversationCatchUp(convoID: String, attempt: Int = 0) {
        val source = pages ?: return
        val (connection, generation) = synchronized(lock) {
            val connection = liveConnection ?: return
            if (_syncScope.value != SyncScope.FOR_YOU || !scopedReplayDone || liveHelloSync != SyncScope.FOR_YOU) return
            if (viewingConvoID != convoID || convoID in caughtUpViewed) return
            if (settlingViewed[convoID] == viewingGeneration) return
            if (catchUpsInFlight[convoID] === connection) return
            catchUpsInFlight[convoID] = connection
            _fetchingConversations.value = _fetchingConversations.value + convoID
            connection to viewingGeneration
        }
        scope.launch { catchUpConversation(source, convoID, connection, generation, attempt) }
    }

    /// Fetches an opened conversation's newest events until they reach what
    /// the mirror already holds ([JournalStore.syncedSeq]), or for at most
    /// [CONVERSATION_MAX_PAGES] pages of [CONVERSATION_PAGE_SIZE].
    ///
    /// The `viewing` op has gone out before this runs, so from about now on
    /// the socket carries this conversation's new events, and the fetch only
    /// has to cover what came before. The read [conversationSettleDelay]
    /// later covers an event written while that op was on its way.
    private suspend fun catchUpConversation(
        source: ConversationPageSource,
        convoID: String,
        connection: JournalConnection,
        generation: Int,
        attempt: Int,
    ) {
        var refetch = false
        var retry = false
        var settle = false
        try {
            val floor = store.syncedSeq(convoID)
            val fetched = mutableListOf<JournalEvent>()
            var before: Long? = null
            var reaches = false
            for (i in 0 until CONVERSATION_MAX_PAGES) {
                val page = source.messages(convoID, before, CONVERSATION_PAGE_SIZE).sortedBy { it.seq }
                fetched.addAll(0, page)
                val oldest = page.firstOrNull()
                if (oldest == null || page.size < CONVERSATION_PAGE_SIZE || oldest.seq <= floor + 1) {
                    reaches = true
                    break
                }
                before = oldest.seq
            }
            // A wipe or a newer socket since: these rows answer an older question.
            if (synchronized(lock) { liveConnection } !== connection) return
            val dropped = store.insertConversationTail(fetched, convoID, reachesSyncedSeq = reaches)
            if (dropped.isNotEmpty()) {
                val listeners = synchronized(lock) {
                    historyResetListeners.values.filter { it.first == convoID }.map { it.second }
                }
                listeners.forEach { it() }
            }
            indexFetched(fetched, dropped)
            stats?.noteConversationFetch()
            synchronized(lock) {
                val stillViewed = viewingConvoID == convoID
                if (viewingGeneration != generation) {
                    // It left the screen (and maybe came back) while the
                    // fetch ran: what the socket carried in between is not
                    // known, so it is not complete. Still on screen: fetch
                    // again once this one is out of the way.
                    refetch = stillViewed
                } else if (stillViewed) {
                    // Complete up to the cursor only once the settle read
                    // has covered the handover (see settleConversation).
                    settle = true
                    settlingViewed[convoID] = generation
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            MatronDebug.breadcrumb("conversation catch-up failed: $e")
            // A dropped socket: the reconnect's `cursor` frame runs this again
            // for whatever is still on screen. A failed request on a live
            // socket would otherwise leave the chat on its old copy until it
            // is reopened, so try again, backing off.
            retry = attempt + 1 < CONVERSATION_CATCH_UP_ATTEMPTS &&
                synchronized(lock) { liveConnection } === connection
        } finally {
            synchronized(lock) {
                if (catchUpsInFlight[convoID] === connection) catchUpsInFlight.remove(convoID)
                if (convoID !in catchUpsInFlight) {
                    _fetchingConversations.value = _fetchingConversations.value - convoID
                }
            }
        }
        when {
            refetch -> startConversationCatchUp(convoID)
            retry -> scope.launch {
                delay((min(backoffBaseSeconds * 2.0.pow(attempt.toDouble()), 30.0) * 1000).toLong().milliseconds)
                if (synchronized(lock) { liveConnection } === connection) startConversationCatchUp(convoID, attempt + 1)
            }
            settle -> scope.launch { settleConversation(source, convoID, connection, generation) }
        }
    }

    /// The second, one-page read after an opened conversation's fetch (see
    /// [conversationSettleDelay]). Best effort: the socket carries what
    /// comes next either way.
    private suspend fun settleConversation(
        source: ConversationPageSource,
        convoID: String,
        connection: JournalConnection,
        generation: Int,
    ) {
        try {
            settle(source, convoID, connection, generation)
        } finally {
            synchronized(lock) { if (settlingViewed[convoID] == generation) settlingViewed.remove(convoID) }
            // Reopened while this waited (possibly before its fetch had even
            // let go of the in-flight slot, so the reopen could not start
            // one): fetch for the new viewing now. A no-op when the chat is
            // closed, caught up, or already being fetched.
            startConversationCatchUp(convoID)
        }
    }

    private suspend fun settle(source: ConversationPageSource, convoID: String, connection: JournalConnection, generation: Int) {
        delay(conversationSettleDelay)
        fun sameSessionLocked() =
            liveConnection === connection && viewingGeneration == generation && viewingConvoID == convoID
        fun sameSession() = synchronized(lock) { sameSessionLocked() }
        if (!sameSession()) return
        val page = runCatching { source.messages(convoID, null, SETTLE_PAGE_SIZE) }.getOrNull() ?: return
        // Written only while the chat is still on screen in the session that
        // asked, checked under the lock every viewing change takes: once it
        // closes, the socket stops carrying it and its mark is set at the
        // cursor, and a page landed after that could leave a hole marked
        // complete.
        viewingMutex.withLock {
            if (!sameSession()) return@withLock
            runCatching { store.insertConversationTail(page, convoID, reachesSyncedSeq = true) }
                .onSuccess {
                    indexFetched(page, emptyList())
                    // Only now is everything the socket carried for it, up to
                    // the cursor, known to be stored: leaving records that. A
                    // chat closed before this keeps the mark its fetch proved.
                    // Checked again in the same critical section: a socket
                    // installed during the write clears the set and must
                    // not inherit this mark.
                    synchronized(lock) { if (sameSessionLocked()) caughtUpViewed += convoID }
                }
        }
    }

    private fun indexFetched(fetched: List<JournalEvent>, dropped: List<Long>) {
        val search = this.search ?: return
        if (fetched.isEmpty() && dropped.isEmpty()) return
        scope.launch {
            // The dropped events leave search with the store: a hit on one
            // would open a timeline that no longer holds it.
            if (dropped.isNotEmpty()) runCatching { search.removeIndexed(dropped.map(Long::toString)) }
            val indexedAt = Instant.now()
            for (event in fetched) {
                val body = event.previewText(indexedAt)
                if (!body.isNullOrEmpty()) {
                    runCatching { search.index(event.convoID, event.seq.toString(), event.sender, event.ts, body) }
                }
            }
        }
    }

    /// The conversation on screen changed away from [convoID]. Everything
    /// the socket carried for it up to the cursor is stored, so the next
    /// open fetches only what came after.
    private suspend fun noteConversationLeft(convoID: String) {
        val wasCaughtUp = synchronized(lock) {
            _syncScope.value == SyncScope.FOR_YOU && caughtUpViewed.remove(convoID)
        }
        if (wasCaughtUp) runCatching { store.setSyncedSeq(convoID, store.cursor()) }
    }

    /// Inserts a placeholder conversation row for a convo id learned
    /// out-of-band. Routed through the engine so the store keeps a single
    /// writer; an existing row is never touched.
    suspend fun ensurePlaceholderConversation(id: String, title: String) {
        runCatching { store.ensureConversation(id, title) }
    }

    suspend fun refreshSummaries() {
        val (epoch, settings) = synchronized(lock) { storeEpoch to settingsEpoch }
        // A chat read while the snapshot is out keeps its own count; without
        // the markers to tell, no count is taken this time.
        val readMarks = if (_syncScope.value == SyncScope.FOR_YOU) runCatching { store.readMarks() }.getOrNull() else null
        val adoptUnread = readMarks != null
        val snapshot = runCatching { api.snapshot() }.getOrNull() ?: return
        if (synchronized(lock) { storeEpoch } != epoch) return // store wiped mid-flight; stale
        publishSnapshotSettings(snapshot, settings)
        val viewed = synchronized(lock) { setOfNotNull(viewingConvoID) }
        runCatching {
            store.refreshSummaries(
                snapshot.conversations, adoptUnread = adoptUnread,
                readMarksAtRequest = readMarks, keepUnread = viewed,
            )
        }
        runCatching { store.replaceAgents(snapshot.agents) }
    }

    /// Sends a structured request to one of the user's agent devices and awaits
    /// the correlated answer. At-most-once on `.timeout`; `not_ready` (we raced
    /// our own hello replay) is retried internally with the identical frame.
    suspend fun agentRequest(
        agentDeviceID: Long,
        method: String,
        paramsJson: String,
        timeout: Duration = 15.seconds,
        notReadyBackoff: Duration = 1.seconds,
    ): RPCReply {
        val connection = synchronized(lock) { liveConnection } ?: throw RPCRequestError.Offline
        val requestID = UUID.randomUUID().toString()
        val op = ClientOp.AgentRequest(requestID, agentDeviceID, method, paramsJson)
        val deadline = scope.launch {
            delay(timeout)
            expireRPC(requestID)
        }
        try {
            return suspendCancellableCoroutine { cont ->
                synchronized(lock) {
                    rpcPending[requestID] = PendingRPC(op, notReadyBackoff, 2, cont)
                }
                cont.invokeOnCancellation { synchronized(lock) { rpcPending.remove(requestID) } }
                scope.launch {
                    runCatching { connection.send(op) }
                        .onFailure { dropRPC(requestID, RPCRequestError.Offline) }
                }
            }
        } finally {
            deadline.cancel()
        }
    }

    // MARK: Streams

    override val stateStream: StateFlow<SyncConnectionState> get() = _state.asStateFlow()

    fun ephemerals(convoID: String): Flow<EphemeralUpdate> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { ephemeralListeners[id] = convoID to { u -> trySend(u) } }
        awaitClose { synchronized(lock) { ephemeralListeners.remove(id) } }
    }

    fun activities(convoID: String): Flow<ActivityUpdate> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { activityListeners[id] = convoID to { u -> trySend(u) } }
        awaitClose { synchronized(lock) { activityListeners.remove(id) } }
    }

    fun toolStreams(convoID: String): Flow<ToolStreamUpdate> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { toolStreamListeners[id] = convoID to { u -> trySend(u) } }
        awaitClose { synchronized(lock) { toolStreamListeners.remove(id) } }
    }

    /// Per-conversation session-status stream. Replays the last cached frame on
    /// subscribe (merged, absent-means-unchanged semantics) so a subscriber
    /// attaching on convo-open gets a populated header immediately, then live
    /// frames follow.
    fun sessionStatus(convoID: String): Flow<SessionStatusUpdate> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) {
            sessionStatusListeners[id] = convoID to { u -> trySend(u) }
            lastSessionStatus[convoID]?.let { trySend(it) }
        }
        awaitClose { synchronized(lock) { sessionStatusListeners.remove(id) } }
    }

    /// Tracker markers (`item` events) as they are applied, live AND from a
    /// reconnect replay — `(convoID, marker)` pairs. `ItemsSync` refetches the
    /// named item on each. Mirrors `newConversations()`'s shape; a payload
    /// that fails to parse is dropped here rather than handed on half-built.
    fun itemMarkers(): Flow<Pair<String, ItemMarkerEvent>> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { itemMarkerListeners[id] = { m -> trySend(m) } }
        awaitClose { synchronized(lock) { itemMarkerListeners.remove(id) } }
    }

    /// Live `box_status` frames (journal PR #82): a box's own capacity
    /// report as it lands — New Chat collects while its chooser is open. No
    /// replay: a subscriber seeds from `GET /devices` and this only carries
    /// what changes after that. Mirrors [itemMarkers].
    fun boxStatusUpdates(): Flow<Pair<Long, BoxStatus>> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { boxStatusListeners[id] = { u -> trySend(u) } }
        awaitClose { synchronized(lock) { boxStatusListeners.remove(id) } }
    }

    /// Live `box_defaults` frames (journal "Box defaults"): one agent box's
    /// full new defaults for new sessions — the Devices screen collects
    /// while it is open. No replay: a subscriber seeds from `GET /devices`.
    /// Mirrors [boxStatusUpdates].
    fun boxDefaultsUpdates(): Flow<BoxDefaultsUpdate> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { boxDefaultsListeners[id] = { u -> trySend(u) } }
        awaitClose { synchronized(lock) { boxDefaultsListeners.remove(id) } }
    }

    /// The user's default model and effort for new chats, as live `defaults`
    /// frames bring them (any device's or agent's change, this device's own
    /// echo included). No replay: a subscriber reads `GET /defaults` first.
    fun defaultsUpdates(): Flow<NewChatDefaults> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { defaultsListeners[id] = { d -> trySend(d) } }
        awaitClose { synchronized(lock) { defaultsListeners.remove(id) } }
    }

    /// The user's journal-held settings as each connect's `hello_ok` and
    /// each live `settings` control frame carry them. No replay: a
    /// subscriber seeds from `GET /settings` and this only carries what
    /// arrives after that. Mirrors [boxStatusUpdates].
    fun settingsUpdates(): Flow<UserSettings> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { settingsListeners[id] = { u -> trySend(u) } }
        awaitClose { synchronized(lock) { settingsListeners.remove(id) } }
    }

    private fun fanOutSettings(settings: UserSettings) = synchronized(lock) {
        settingsListeners.values.forEach { it(settings) }
    }

    /// Live `notify` frames (journal notification settings): the synced part
    /// of the user's notification settings after any device changed them.
    /// No replay: a subscriber seeds from `GET /notify`. Mirrors
    /// [settingsUpdates].
    fun notifyUpdates(): Flow<NotifySettings> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { notifyListeners[id] = { u -> trySend(u) } }
        awaitClose { synchronized(lock) { notifyListeners.remove(id) } }
    }

    /// Mission markers (`mission` and `milestone` events) as they are
    /// applied, live AND from a reconnect replay — `(convoID, marker)` pairs.
    /// One stream for both types: `MissionsSync`'s reaction to either is the
    /// same, refetch that mission. Mirrors [itemMarkers].
    fun missionMarkers(): Flow<Pair<String, MissionMarker>> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { missionMarkerListeners[id] = { m -> trySend(m) } }
        awaitClose { synchronized(lock) { missionMarkerListeners.remove(id) } }
    }

    /// Memory markers (`memory` events) as they are applied, live AND from a
    /// reconnect replay — `(convoID, marker)` pairs. `MemoriesSync` refetches
    /// the list on each. Mirrors [missionMarkers].
    fun memoryMarkers(): Flow<Pair<String, MemoryMarkerEvent>> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { memoryMarkerListeners[id] = { m -> trySend(m) } }
        awaitClose { synchronized(lock) { memoryMarkerListeners.remove(id) } }
    }

    /// The Coordinator setting's live feed: the journal's answer on every
    /// connect ([CoordinatorUpdate.Snapshot], replayed to a new subscriber)
    /// and each live `coordinator` event after it. Nothing at all from a
    /// journal predating the journal-held Coordinator. Ported from
    /// matron-apple's `coordinatorUpdates()`.
    fun coordinatorUpdates(): Flow<CoordinatorUpdate> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) {
            coordinatorListeners[id] = { u -> trySend(u) }
            lastCoordinatorSnapshot?.let { trySend(it) }
        }
        awaitClose { synchronized(lock) { coordinatorListeners.remove(id) } }
    }

    /// The user's pinned desk chats as the journal last stated them, in
    /// position order — replayed to a new subscriber once heard, then every
    /// change. `null` means this journal has no pins (show nothing).
    fun pinsUpdates(): Flow<List<ConvoPin>?> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) {
            pinsListeners[id] = { p -> trySend(p) }
            if (pinsHeard) trySend(lastPins)
        }
        awaitClose { synchronized(lock) { pinsListeners.remove(id) } }
    }

    /// Emits the id of a conversation created live (first-ever frame while
    /// `.running`). A reconnect backlog does NOT replay through here.
    override fun newConversations(): Flow<String> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { newConvoListeners[id] = { c -> trySend(c) } }
        awaitClose { synchronized(lock) { newConvoListeners.remove(id) } }
    }

    // MARK: State plumbing

    private fun setState(new: SyncConnectionState) {
        var caughtUpHandler: (() -> Unit)? = null
        var sweeper: JournalMaintenance? = null
        var catchUpSeconds: Double? = null
        val toResume: List<CancellableContinuation<Unit>> = synchronized(lock) {
            if (_state.value == new) return
            _state.value = new
            when (new) {
                is SyncConnectionState.CatchingUp -> catchUpStartedAt = android.os.SystemClock.elapsedRealtime()
                is SyncConnectionState.Running -> catchUpStartedAt?.let { started ->
                    catchUpSeconds = (android.os.SystemClock.elapsedRealtime() - started) / 1000.0
                }
                else -> Unit
            }
            if (new !is SyncConnectionState.CatchingUp) catchUpStartedAt = null
            if (new is SyncConnectionState.Running) {
                // First time the replay reaches the live cursor: take the
                // handler so a later reconnect's Running transition does not
                // re-invoke it.
                caughtUpHandler = catchUpCompleteHandler
                catchUpCompleteHandler = null
                sweeper = maintenance
                val w = readyWaiters.toList(); readyWaiters.clear(); w
            } else {
                emptyList()
            }
        }
        toResume.forEach { it.resumeWith(Result.success(Unit)) }
        catchUpSeconds?.let { stats?.noteCatchUp(it) }
        caughtUpHandler?.invoke()
        // Caught up with the live cursor: the disk is free again, so the
        // sweeper may run. `runIfDue` is watermark-gated, so the reconnects
        // that also land here cost one `meta` read.
        sweeper?.let { m -> scope.launch { m.runIfDue() } }
        // The replay is over: an answer it did not bring back can go again.
        if (new is SyncConnectionState.Running && promptReplies.pending().isNotEmpty()) {
            scope.launch { flushPromptReplies() }
        }
    }

    private fun failReadyWaiters(error: Throwable) {
        val w = synchronized(lock) { val l = readyWaiters.toList(); readyWaiters.clear(); l }
        w.forEach { it.resumeWith(Result.failure(error)) }
    }

    private fun isRunningState(): Boolean = synchronized(lock) { _state.value is SyncConnectionState.Running }

    // MARK: Fan-out

    private fun fanOutEphemeral(update: EphemeralUpdate) = synchronized(lock) {
        ephemeralListeners.values.forEach { (convoID, deliver) -> if (convoID == update.convoID) deliver(update) }
    }

    private fun fanOutActivity(update: ActivityUpdate) = synchronized(lock) {
        activityListeners.values.forEach { (convoID, deliver) -> if (convoID == update.convoID) deliver(update) }
    }

    private fun fanOutToolStream(update: ToolStreamUpdate) = synchronized(lock) {
        toolStreamListeners.values.forEach { (convoID, deliver) -> if (convoID == update.convoID) deliver(update) }
    }

    private fun handleSessionStatus(update: SessionStatusUpdate) = synchronized(lock) {
        val held = lastSessionStatus[update.convoID]
        lastSessionStatus[update.convoID] = if (held != null) {
            SessionStatusUpdate(
                convoID = update.convoID,
                model = update.model ?: held.model,
                context = update.context ?: held.context,
                limits = update.limits ?: held.limits,
                email = update.email ?: held.email,
                taskRef = update.taskRef ?: held.taskRef,
                workdir = update.workdir ?: held.workdir,
                vitals = update.vitals ?: held.vitals,
                modelOptions = update.modelOptions ?: held.modelOptions,
                effortLevels = update.effortLevels ?: held.effortLevels,
                // `Cleared` is a value, not null, so this `?:` carries the
                // clear into the cache rather than skipping it as an absent
                // field — a client attaching after a restart must not be
                // replayed the level the bridge just disowned.
                effort = update.effort ?: held.effort,
            )
        } else {
            update
        }
        // Live subscribers get the raw frame (not the merged cache).
        sessionStatusListeners.values.forEach { (convoID, deliver) ->
            if (convoID == update.convoID) deliver(update)
        }
    }

    private fun publishNewConversation(convoID: String) = synchronized(lock) {
        newConvoListeners.values.forEach { it(convoID) }
    }

    private fun publishItemMarker(event: JournalEvent) {
        if (event.type != JournalEventType.ITEM) return
        val marker = ItemMarkerEvent.parse(event.payload) ?: return
        synchronized(lock) { itemMarkerListeners.values.forEach { it(event.convoID to marker) } }
    }

    private fun publishMissionMarker(event: JournalEvent) {
        val marker: MissionMarker = when (event.type) {
            JournalEventType.MILESTONE -> MilestoneMarkerEvent.parse(event.payload)?.let { MissionMarker.Milestone(it) } ?: return
            JournalEventType.MISSION -> MissionMarkerEvent.parse(event.payload)?.let { MissionMarker.Mission(it) } ?: return
            else -> return
        }
        synchronized(lock) { missionMarkerListeners.values.forEach { it(event.convoID to marker) } }
    }

    private fun publishMemoryMarker(event: JournalEvent) {
        if (event.type != JournalEventType.MEMORY) return
        val marker = MemoryMarkerEvent.parse(event.payload) ?: return
        synchronized(lock) { memoryMarkerListeners.values.forEach { it(event.convoID to marker) } }
    }

    private fun publishRoutineMarker(event: JournalEvent) {
        if (event.type != JournalEventType.ROUTINE) return
        val marker = RoutineMarkerEvent.parse(event.payload) ?: return
        synchronized(lock) { routineMarkerListeners.values.forEach { it(marker) } }
    }

    /// A new socket's `hello_ok`: it is the journal's current answer about
    /// pins and the Coordinator.
    private fun publishHello(hello: ServerFrame.HelloOK) = synchronized(lock) {
        settingsEpoch += 1
        lastHelloHeadSeq = hello.headSeq
        publishPinsLocked(hello.pins)
        (hello.coordinator as? HelloCoordinator.Known)?.let { publishCoordinatorSnapshotLocked(it.convoID) }
    }

    /// A snapshot's copy of the same two settings, dropped when a live
    /// answer landed while it was in flight ([settingsEpoch]). Absent keys
    /// say nothing here: the hello is what tells an older journal apart.
    private fun publishSnapshotSettings(snapshot: SnapshotResponse, epochAtRequest: Int) = synchronized(lock) {
        if (settingsEpoch != epochAtRequest) return@synchronized
        snapshot.pins?.let { publishPinsLocked(it) }
        (snapshot.coordinator as? HelloCoordinator.Known)?.let { publishCoordinatorSnapshotLocked(it.convoID) }
    }

    private fun publishPinsLocked(pins: List<ConvoPin>?) {
        pinsHeard = true
        lastPins = pins
        pinsListeners.values.forEach { it(pins) }
    }

    private fun publishCoordinatorSnapshotLocked(convoID: String?) {
        val update = CoordinatorUpdate.Snapshot(convoID)
        lastCoordinatorSnapshot = update
        coordinatorListeners.values.forEach { it(update) }
    }

    /// An applied `coordinator` event, live or replayed. Anything at or
    /// below the hello's head seq is already reflected in that hello's
    /// snapshot — dropped rather than reapplied over fresh truth. Ported
    /// from matron-apple's `publishCoordinatorEvent`.
    private fun publishCoordinatorEvent(event: JournalEvent) {
        if (event.type != JournalEventType.COORDINATOR) return
        val marker = CoordinatorMarkerEvent.parse(event.payload) ?: return
        synchronized(lock) {
            lastHelloHeadSeq?.let { if (event.seq <= it) return }
            settingsEpoch += 1
            val update: CoordinatorUpdate = when (marker.role) {
                CoordinatorMarkerEvent.Role.ASSIGNED -> {
                    lastCoordinatorSnapshot = CoordinatorUpdate.Snapshot(event.convoID)
                    CoordinatorUpdate.Assigned(event.convoID)
                }
                CoordinatorMarkerEvent.Role.RELEASED -> {
                    if (lastCoordinatorSnapshot == CoordinatorUpdate.Snapshot(event.convoID)) {
                        lastCoordinatorSnapshot = CoordinatorUpdate.Snapshot(null)
                    }
                    CoordinatorUpdate.Released(event.convoID)
                }
            }
            coordinatorListeners.values.forEach { it(update) }
        }
    }

    /// Decides whether a live-born top-level conversation auto-opens, on
    /// whichever of its frames is in hand:
    /// - a `convo_meta` that CARRIES a title settles it: a title led by an
    ///   agent-chat room marker means a room (never opened); anything else
    ///   is the user's own new session and opens now. A meta without a
    ///   title proves nothing — the journal fans one on every membership
    ///   change (`payload: { participants }` only), and for a room that can
    ///   land ahead of the title-bearing meta — so it parks like any other
    ///   frame instead of passing as "not a room".
    /// - a message frame before any titled meta opens it too — the
    ///   pre-title behaviour, kept so a bridge that never sends a meta
    ///   still gets the /start UX.
    /// - any other frame (session_status, read_marker…) parks the id in
    ///   [pendingAutoOpen] until one of the above arrives.
    /// A verdict, either way, retires the id from the pending set.
    private fun considerAutoOpen(event: JournalEvent, firstFrame: Boolean) {
        val title = if (event.type == JournalEventType.CONVO_META) event.payload.stringOrNull("title") else null
        if (title != null) {
            synchronized(lock) { pendingAutoOpen.remove(event.convoID) }
            if (!JournalEventType.isAgentRoomTitle(title)) publishNewConversation(event.convoID)
        } else if (event.type in JournalEventType.MESSAGE_TYPES) {
            synchronized(lock) { pendingAutoOpen.remove(event.convoID) }
            publishNewConversation(event.convoID)
        } else if (firstFrame) {
            synchronized(lock) { pendingAutoOpen.add(event.convoID) }
        }
    }

    private fun isPendingAutoOpen(convoID: String): Boolean = synchronized(lock) { convoID in pendingAutoOpen }

    // MARK: RPC correlator

    private fun resumeRPC(response: RPCResponse) {
        val pending = synchronized(lock) { rpcPending.remove(response.requestID) } ?: return
        val reply = when (val outcome = response.outcome) {
            is RPCResponse.Outcome.Success -> RPCReply.Ok(outcome.result)
            is RPCResponse.Outcome.Failure -> RPCReply.Failure(outcome.code ?: "unknown", outcome.detail)
        }
        pending.continuation.resumeWith(Result.success(reply))
    }

    private fun failRPC(requestID: String, code: String, detail: String?) {
        // not_ready = our own hello replay hasn't finished; nothing was
        // forwarded, so the identical frame re-sends safely after a beat.
        val resend: Pair<ClientOp, Duration>?
        val fail: PendingRPC?
        synchronized(lock) {
            val p = rpcPending[requestID]
            if (code == "not_ready" && p != null && p.resendsRemaining > 0) {
                p.resendsRemaining -= 1
                resend = p.op to p.notReadyBackoff
                fail = null
            } else {
                resend = null
                fail = rpcPending.remove(requestID)
            }
        }
        if (resend != null) {
            val (op, backoff) = resend
            scope.launch {
                delay(backoff)
                resendRPC(requestID, op)
            }
            return
        }
        fail?.continuation?.resumeWith(Result.success(RPCReply.Failure(code, detail)))
    }

    private fun resendRPC(requestID: String, op: ClientOp) {
        val connection = synchronized(lock) {
            if (rpcPending[requestID] == null) return // timed out meanwhile
            liveConnection
        }
        if (connection == null) {
            dropRPC(requestID, RPCRequestError.Offline)
            return
        }
        scope.launch {
            runCatching { connection.send(op) }
                .onFailure { dropRPC(requestID, RPCRequestError.Offline) }
        }
    }

    private fun expireRPC(requestID: String) = dropRPC(requestID, RPCRequestError.Timeout)

    private fun dropRPC(requestID: String, error: Throwable) {
        val pending = synchronized(lock) { rpcPending.remove(requestID) } ?: return
        pending.continuation.resumeWith(Result.failure(error))
    }

    /// Connection teardown: every in-flight RPC fails now — the relay keeps no
    /// state, so an answer can never arrive on the next socket.
    private fun failAllRPC(error: Throwable) {
        val pending = synchronized(lock) { val l = rpcPending.values.toList(); rpcPending.clear(); l }
        pending.forEach { it.continuation.resumeWith(Result.failure(error)) }
    }

    // MARK: Run loop

    private suspend fun runLoop() {
        while (scope.isActive) {
            try {
                setState(SyncConnectionState.Connecting)
                val scopeNow = _syncScope.value
                // Back on Everything with a mirror that was For you only: it
                // lacks whatever that socket never carried, so rebuild it.
                // Read from the store rather than remembered, so a switch
                // made offline, or just before the app was killed, still
                // takes effect; a failed wipe leaves the marker to retry.
                if (scopeNow == SyncScope.EVERYTHING && store.forYouSince() != null) {
                    MatronDebug.breadcrumb("sync scope back to everything — rebuilding the local mirror")
                    // Fetches the new snapshot first and only then replaces
                    // the old mirror. With no connection this throws with
                    // nothing wiped: what is on the phone stays readable, and
                    // the loop backs off and tries again when it can.
                    rebuildMirror()
                }
                coldStartIfNeeded()
                // Every conversation is complete up to here. Idempotent, and
                // also covers a scope that came from settings at launch.
                if (scopeNow == SyncScope.FOR_YOU) store.markForYouStart()
                val cursor = store.cursor()
                val helloToken = synchronized(lock) { token.also { attemptToken = it } }
                val networkAtStart = synchronized(lock) { networkEpoch }
                val (connection, hello) = abandonableHandshake(networkAtStart, discard = { it.first.close() }) {
                    JournalConnection.establishWithHello(
                        connector = connector, wsUrl = api.wsUrl, token = helloToken, cursor = cursor,
                        archiveSince = archive?.helloArchiveSince(),
                        sync = scopeNow,
                    )
                }
                val headSeq = hello.headSeq
                // The scope changed while this hello was out: the socket was
                // set up for the old one, and setSyncScope had no socket to
                // close. Drop it and connect again under the new scope.
                // Checked and installed in one critical section, the one
                // setSyncScope takes: a change either lands before (seen
                // here) or after (it finds this socket and closes it).
                val scopeMoved = synchronized(lock) {
                    // Also when the network changed while this socket was
                    // being set up, however late in the handshake: it was
                    // opened over a network that is no longer the one in use.
                    val moved = _syncScope.value != scopeNow || networkEpoch != networkAtStart
                    if (moved) {
                        pathChangeReconnect = true
                    } else {
                        liveConnection = connection; attempt = 0
                        // Fetched over the last socket; this one starts behind them.
                        liveHelloSync = hello.sync
                        scopedReplayDone = false
                        caughtUpViewed.clear()
                        settlingViewed.clear()
                    }
                    moved
                }
                if (scopeMoved) {
                    connection.close()
                    throw ScopeChangedDuringHandshake()
                }
                credentialSignals?.invoke(CredentialSignal.Accepted)
                // The journal greets no device of a locked account.
                accountLock?.noteSocketAccepted()
                // Before the replay: a message the replay brings back is then
                // judged against the archive as the journal has it.
                archive?.applyHello(hello.archive)
                publishHello(hello)
                connection.helloSettings?.let(::fanOutSettings)
                synchronized(lock) { viewingConvoID }?.let {
                    runCatching { connection.send(ClientOp.Viewing(it)) }
                }
                // Ack cursor progress on every connect: a dead socket can't take
                // a final flush, so this bounds the server's stored device
                // cursor to one reconnect's worth of frames.
                if (store.cursor() > 0) runCatching { connection.send(ClientOp.Ack(store.cursor())) }
                if (connectReadsSnapshot()) {
                    startRefreshSummaries()
                } else {
                    // Skipped: the list's next appearance reads it at once.
                    synchronized(lock) { lastListRefreshAt = null }
                }
                // Prompt answers written to the last socket and not confirmed
                // are looked at again on this one.
                synchronized(lock) { promptRepliesThisConnection.clear(); directPromptReplies.clear() }
                scope.launch { flushPromptReplies(replayDone = false) }
                // Fresh socket: everything unconfirmed is eligible to resend
                // once (idem-dedup'd server-side), including messages queued
                // while offline. Launched as a child job so the frame loop
                // below starts consuming immediately.
                synchronized(lock) {
                    sentOnThisConnection.clear()
                    sendOrderThisConnection.clear()
                    mediaSendsThisConnection.clear()
                    // Parked auto-open verdicts belong to the dead socket; see
                    // [pendingAutoOpen].
                    pendingAutoOpen.clear()
                }
                scope.launch { flushOutbox() }
                // Queued attachments not uploaded yet start now; the ones
                // already uploaded go out with the flush above.
                synchronized(lock) { mediaUploadFailures = 0 }
                scope.launch { uploadQueuedMedia() }
                // Behind the head: the backlog replay is about to stream in.
                // Surface CatchingUp (hosts render "Loading messages…") and
                // batch the replay below instead of committing per frame.
                var caughtUp = store.cursor() >= headSeq
                if (caughtUp) setState(SyncConnectionState.Running)
                else setState(SyncConnectionState.CatchingUp)
                // Behind: the chat on screen first, over HTTP, while the
                // replay below brings everything else.
                synchronized(lock) {
                    replayHead = connection to headSeq
                    viewingConvoID
                }?.let { startOpenScreenFetch(it) }

                val watchdog = launchWatchdog(connection)
                // Reconnect-replay buffer (port of matron-apple #85). During
                // catch-up each journal frame previously got its own Room
                // transaction — and each commit re-triggered every observer —
                // so history load was O(backlog) commits + requeries. Journal
                // frames buffer here and land REPLAY_BATCH_SIZE at a time in
                // one transaction. Live frames (after caughtUp) keep the
                // per-frame path: latency matters more than throughput there.
                val replayBuffer = mutableListOf<JournalEvent>()
                // Set when a flush ITSELF failed (store write error): the
                // teardown salvage below must not immediately retry a batch
                // the store just refused — reconnect-from-cursor owns that.
                var replayFlushFailed = false
                suspend fun drainReplay(connection: JournalConnection, appliedSinceAck: Long): Long {
                    val next = try {
                        flushReplay(replayBuffer, connection, appliedSinceAck)
                    } catch (e: Throwable) {
                        replayFlushFailed = true
                        throw e
                    }
                    if (!caughtUp && store.cursor() >= headSeq) {
                        caughtUp = true
                        setState(SyncConnectionState.Running)
                    }
                    return next
                }
                var appliedSinceAck = 0L
                try {
                    connection.frames().collect { frame ->
                        if (!caughtUp && frame is ServerFrame.Journal) {
                            replayBuffer += frame.event
                            // The replay is contiguous from our cursor to (at
                            // least) headSeq, so a frame at/past headSeq is
                            // the end of the backlog — flush without waiting
                            // for a full batch.
                            if (replayBuffer.size >= REPLAY_BATCH_SIZE || frame.event.seq >= headSeq) {
                                appliedSinceAck = drainReplay(connection, appliedSinceAck)
                            }
                        } else {
                            // Any interleaved non-journal frame flushes first
                            // so downstream consumers never observe it ahead
                            // of journal rows that preceded it on the wire.
                            if (replayBuffer.isNotEmpty()) {
                                appliedSinceAck = drainReplay(connection, appliedSinceAck)
                            }
                            if (frame is ServerFrame.Cursor) {
                                if (hello.sync == SyncScope.FOR_YOU) {
                                    // A For you only replay is over. Its frames
                                    // skip most seqs, so take the head it
                                    // reached as the cursor.
                                    store.advanceCursor(frame.seq)
                                    runCatching { connection.send(ClientOp.Ack(store.cursor())) }
                                    appliedSinceAck = 0
                                    synchronized(lock) { scopedReplayDone = true }
                                    if (!caughtUp && store.cursor() >= headSeq) {
                                        caughtUp = true
                                        setState(SyncConnectionState.Running)
                                    }
                                    // The replay never carries the chat on screen.
                                    synchronized(lock) { viewingConvoID }?.let { startConversationCatchUp(it) }
                                }
                            } else {
                                appliedSinceAck = handleFrame(frame, connection, headSeq, appliedSinceAck)
                            }
                        }
                    }
                    // Socket ended with a partial batch pending: land it now.
                    if (replayBuffer.isNotEmpty()) {
                        appliedSinceAck = drainReplay(connection, appliedSinceAck)
                    }
                } catch (e: SnapshotRequiredExit) {
                    // Mirror already wiped in handleFrame; fall through to
                    // reconnect. The buffer is deliberately dropped — its
                    // frames predate the wipe.
                } catch (e: CancellationException) {
                    // endSync — dropping the buffer is safe: the cursor never
                    // advanced past those frames, so they replay next start.
                    throw e
                } catch (e: Throwable) {
                    // Socket died mid-replay: land what already arrived
                    // (matron-apple #85's teardown-flush lesson). Without
                    // this, a connection that never survives long enough to
                    // hit a flush trigger makes zero cursor progress and the
                    // replay restarts from scratch every reconnect — a
                    // livelock on flaky links. Skipped when the flush itself
                    // was what failed: reconnect-from-cursor retries that.
                    if (!replayFlushFailed && replayBuffer.isNotEmpty()) {
                        runCatching { appliedSinceAck = drainReplay(connection, appliedSinceAck) }
                    }
                    throw e
                } finally {
                    watchdog.cancel()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: JournalConnectionError.AuthRejected) {
                // Decided under the lock replaceToken takes, so a token swapped
                // in meanwhile is either seen here or sees this stop.
                val stale = synchronized(lock) {
                    if (attemptToken != token) {
                        true
                    } else {
                        liveConnection = null; runJob = null; stoppedForAuth = true
                        // Said here, not after: once this lock is let go a
                        // token swap may restart the loop, and a late
                        // "signed out" must not overwrite its state.
                        _state.value = SyncConnectionState.Offline("Signed out by server")
                        false
                    }
                }
                if (stale) {
                    // A hello sent with a token since replaced (an unlock
                    // gave this device a new one): retry with the new one,
                    // never taken as a sign-out.
                    closeLive()
                    continue
                }
                MatronDebug.breadcrumb("server rejected auth — stopping sync (signed out by server)")
                failReadyWaiters(JournalSyncError.AuthRevoked)
                failAllRPC(RPCRequestError.Offline)
                // Last: the app's sign-out may run from here, and it ends
                // this engine.
                credentialSignals?.invoke(CredentialSignal.Rejected)
                return
            } catch (e: JournalConnectionError.AccountLocked) {
                // Checked and told under the lock replaceToken takes: an
                // unlock that swaps the token in clears the lock after that,
                // so a stale refusal can never be told after the clear.
                val stale = synchronized(lock) {
                    if (attemptToken != token) {
                        true
                    } else {
                        // Refused because the whole account is locked: said
                        // so, then the usual backoff, so the lock's clearing
                        // is noticed.
                        accountLock?.noteLockedBySocket(AccountLock(e.since, e.canUnlock))
                        false
                    }.also { stale ->
                        // Never a revoke: a frozen device keeps its token.
                        if (!stale) credentialSignals?.invoke(CredentialSignal.AccountLocked)
                    }
                }
                if (stale) {
                    // Refused for the token an unlock has since replaced: it
                    // says nothing about the account now. Retry at once.
                    closeLive()
                    continue
                }
                MatronDebug.breadcrumb("hello refused: account locked")
            } catch (e: Throwable) {
                // Fall through to backoff — but never silently.
                val n = synchronized(lock) { attempt + 1 }
                MatronDebug.breadcrumb("connect/stream failed (attempt $n): $e")
            }
            closeLive()
            failAllRPC(RPCRequestError.Offline)
            if (!scope.isActive) return
            if (takePathChangeReconnect()) {
                setState(SyncConnectionState.Connecting)
                continue
            }
            setState(SyncConnectionState.Offline(null))
            backoff()
        }
    }

    /// Lands a buffered replay batch: outbox media confirms first (same order
    /// as the per-frame path), then one [JournalStore.applyJournalBatch]
    /// transaction, then search indexing for exactly the applied events.
    /// `publishNewConversation` is deliberately absent — the per-frame path
    /// only publishes while `isRunningState()`, which is never true mid-replay,
    /// so the batch path matches by construction. Clears [buffer] on success;
    /// a thrown store write leaves the cursor untouched and propagates to the
    /// reconnect path, identical to the per-frame failure shape.
    private suspend fun flushReplay(
        buffer: MutableList<JournalEvent>,
        connection: JournalConnection,
        appliedSinceAck: Long,
    ): Long {
        if (buffer.isEmpty()) return appliedSinceAck
        for (event in buffer) {
            confirmPromptReply(event)
            if (event.sender == ownSender &&
                (event.type == JournalEventType.FILE || event.type == JournalEventType.IMAGE)
            ) {
                event.payload.stringOrNull("blob_ref")?.let { confirmMediaSend(it) }
            }
        }
        val applied = store.applyJournalBatch(buffer.toList())
        // A replayed frame settles a parked verdict as "not opened": the
        // replay path never publishes (see above), and leaving the id parked
        // would let the convo's next LIVE frame open it. The connect-time
        // clear already empties the set before any replay on this socket;
        // this keeps the invariant local to the batch path too.
        synchronized(lock) { buffer.forEach { pendingAutoOpen.remove(it.convoID) } }
        buffer.clear()
        stats?.noteEvents(applied.size)
        applied.forEach {
            indexForSearch(it); publishItemMarker(it); publishMissionMarker(it); publishMemoryMarker(it); publishRoutineMarker(it)
            publishCoordinatorEvent(it)
        }
        var count = appliedSinceAck + applied.size
        if (count >= 50) {
            runCatching { connection.send(ClientOp.Ack(store.cursor())) }
            count = 0
        }
        return count
    }

    private suspend fun handleFrame(
        frame: ServerFrame,
        connection: JournalConnection,
        headSeq: Long,
        appliedSinceAck: Long,
    ): Long {
        when (frame) {
            is ServerFrame.Journal -> {
                val event = frame.event
                confirmPromptReply(event)
                // An own media frame confirms that send's delivery: retire its
                // rejection-FIFO slot. In-order delivery means any error frame
                // still to come belongs to a newer write.
                if (event.sender == ownSender &&
                    (event.type == JournalEventType.FILE || event.type == JournalEventType.IMAGE)
                ) {
                    event.payload.stringOrNull("blob_ref")?.let { confirmMediaSend(it) }
                }
                // Read before applyJournal creates the row: true exactly once
                // per new conversation (its first-ever frame).
                val isNewConvo = runCatching { store.conversationExists(event.convoID) }.getOrNull() == false
                var applied = appliedSinceAck
                // A thrown store write propagates (disk full / I/O error): the
                // cursor only advances inside the same transaction as a
                // successful write, so on failure it's untouched, and letting
                // the error escape routes to reconnect-from-cursor. `false`
                // (duplicate, seq <= cursor) is a legitimate no-op.
                if (store.applyJournal(event)) {
                    stats?.noteEvents(1)
                    indexForSearch(event)
                    publishItemMarker(event)
                    publishMissionMarker(event)
                    publishMemoryMarker(event)
                    publishRoutineMarker(event)
                    publishCoordinatorEvent(event)
                    applied += 1
                    if (applied >= 50) {
                        runCatching { connection.send(ClientOp.Ack(store.cursor())) }
                        applied = 0
                    }
                    // Surface a conversation the bridge created while we're live
                    // and caught up. Three guards keep the wrong convos silent
                    // regardless of frame ordering:
                    //   1. structural — `:sub:` in the id keeps subagent
                    //      children out.
                    //   2. semantic — the learned parent linkage, kept as the
                    //      forward-compatible filter.
                    //   3. agent-chat rooms — born by an agent's
                    //      `agent_chat_start`, never by the user, and
                    //      recognisable only by the room marker on the title
                    //      their `convo_meta` carries (which is not always the
                    //      first frame: the bridge's session_status can land
                    //      ahead of it). So the verdict waits for the title —
                    //      see [considerAutoOpen]. Auto-opening a room yanked
                    //      the Mac into it the instant it existed and marked
                    //      its consent card read before the user had seen it
                    //      (2026-09-06, apple #184).
                    if (isNewConvo && isRunningState() &&
                        !event.convoID.contains(JournalEventType.CHILD_CONVO_INFIX) &&
                        runCatching { store.parentConvoID(event.convoID) }.getOrNull() == null
                    ) {
                        considerAutoOpen(event, firstFrame = true)
                    } else if (!isNewConvo && isPendingAutoOpen(event.convoID)) {
                        considerAutoOpen(event, firstFrame = false)
                    }
                }
                if (store.cursor() >= headSeq) setState(SyncConnectionState.Running)
                return applied
            }
            is ServerFrame.Ephemeral -> fanOutEphemeral(frame.update)
            is ServerFrame.Activity -> fanOutActivity(frame.update)
            is ServerFrame.ToolStream -> fanOutToolStream(frame.update)
            is ServerFrame.SessionStatusFrame -> handleSessionStatus(frame.update)
            is ServerFrame.RpcResponse -> resumeRPC(frame.response)
            is ServerFrame.Error -> {
                // Correlated RPC errors resume their waiter; a rejected send op
                // fails its outbox row; other post-hello control frames are
                // advisory.
                val requestID = frame.requestID
                if (frame.code == "account_locked") accountLock?.noteLockedBySocket(AccountLock(frame.since, frame.unlock))
                when {
                    requestID != null -> failRPC(requestID, frame.code, frame.detail)
                    frame.ref == "send" -> handleSendRejected(frame.code, frame.detail)
                    frame.ref == "prompt_reply" -> handlePromptReplyRejected(frame.code, frame.detail)
                }
            }
            is ServerFrame.SnapshotRequired -> {
                // Gap too large to replay (server valve). Cancel any in-flight
                // refreshSummaries() first (its response is stale relative to
                // the wipe), bump the epoch to fence it, drop the status replay
                // cache, then wipe the mirror. Force the reconnect
                // deterministically by exiting the frame loop.
                MatronDebug.breadcrumb("snapshot_required: replay gap too large — rebuilding local mirror")
                // The new snapshot is fetched before anything is removed. If
                // it cannot be, this throws and the old mirror stays; the
                // next connect is told `snapshot_required` again.
                rebuildMirror()
                throw SnapshotRequiredExit()
            }
            is ServerFrame.DeviceMeta -> {
                // A device was renamed elsewhere — patch the local roster so
                // open chat lists relabel their chips without waiting for the
                // next snapshot.
                runCatching { store.applyDeviceMeta(frame.id, frame.name, frame.tagChar, frame.tagCharKnown) }
            }
            is ServerFrame.BoxStatusFrame -> synchronized(lock) {
                boxStatusListeners.values.forEach { it(frame.deviceID to frame.status) }
            }
            is ServerFrame.BoxDefaultsFrame -> synchronized(lock) {
                boxDefaultsListeners.values.forEach { it(frame.update) }
            }
            is ServerFrame.PinsFrame -> synchronized(lock) {
                settingsEpoch += 1
                publishPinsLocked(frame.pins)
            }
            is ServerFrame.SettingsFrame -> fanOutSettings(frame.settings)
            is ServerFrame.DefaultsFrame -> synchronized(lock) {
                defaultsListeners.values.forEach { it(frame.defaults) }
            }
            is ServerFrame.NotifyFrame -> synchronized(lock) {
                notifyListeners.values.forEach { it(frame.settings) }
            }
            is ServerFrame.ArchiveFrame -> archive?.apply(frame.delta)
            is ServerFrame.Panic -> if (frame.on) accountLock?.noteLockedBySocket(AccountLock(frame.since, frame.unlock))
            // Handled in the run loop, which owns the replay state.
            is ServerFrame.Cursor -> Unit
            is ServerFrame.HelloOK, is ServerFrame.UnknownControl -> Unit // post-hello control frames are advisory
        }
        return appliedSinceAck
    }

    /// Replaces the mirror with a fresh snapshot (`snapshot_required`, or the
    /// switch back to [SyncScope.EVERYTHING]). The snapshot is fetched FIRST:
    /// if that fails (no connection) this throws with the mirror untouched,
    /// so the conversations already on the phone stay readable. Only with
    /// the snapshot in hand is the old mirror swapped for it, in one
    /// transaction. Cancels any in-flight refreshSummaries() (its response
    /// is stale relative to the swap), bumps the epoch to fence it and drops
    /// the status replay cache.
    private suspend fun rebuildMirror() {
        val settings = synchronized(lock) { settingsEpoch }
        // Fenced before the fetch as well as after it: a summaries refresh
        // already in flight must not pass its epoch check while the snapshot
        // is on its way and then write old rows over the new mirror.
        synchronized(lock) {
            refreshJob?.cancel()
            storeEpoch += 1
        }
        val snapshot = api.snapshot()
        synchronized(lock) {
            refreshJob?.cancel()
            storeEpoch += 1
            lastSessionStatus.clear()
            // The rows those verdicts waited on are about to go; a re-fetched
            // convo arrives via the snapshot, not as a live birth.
            pendingAutoOpen.clear()
            caughtUpViewed.clear()
            settlingViewed.clear()
        }
        store.replaceWithSnapshot(snapshot.conversations, snapshot.seq, snapshot.agents)
        publishSnapshotSettings(snapshot, settings)
        // As after a cold start: events between the old cursor and the
        // snapshot head were never indexed live.
        search?.let { runCatching { it.resetBackfill() } }
    }

    /// The scope changed while a hello was out; the loop connects again.
    private class ScopeChangedDuringHandshake : Exception("The sync scope changed while connecting.")

    private suspend fun coldStartIfNeeded() {
        val emptyConvos = runCatching { store.conversations().isEmpty() }.getOrDefault(true)
        if (!(store.cursor() == 0L && emptyConvos)) return
        val settings = synchronized(lock) { settingsEpoch }
        val snapshot = api.snapshot()
        store.applyColdSnapshot(snapshot.conversations, snapshot.seq)
        publishSnapshotSettings(snapshot, settings)
        store.replaceAgents(snapshot.agents)
        // Cold snapshot means the events between the old cursor and the
        // snapshot head were never live-indexed, so any persisted "backfill
        // complete" flags may now hide head-side holes. Reset the bookkeeping
        // (messages stay indexed) so the backfill sweep re-walks every
        // conversation from its head. Best-effort: a failed reset just leaves
        // search coverage where it was. Ported from matron-apple's
        // `JournalSyncEngine` cold-start reset.
        search?.let { runCatching { it.resetBackfill() } }
    }

    /// Production liveness rides OkHttp's protocol-level `pingInterval`
    /// (see OkHttpWebSocketConnector.defaultClient): missing pongs fail the
    /// socket, `receiveText` throws, and the run loop reconnects. This
    /// watchdog is the app-level backstop for transports whose `ping()` does
    /// a real round-trip (the test fake; a future non-OkHttp transport) —
    /// on OkHttp `ping()` is a no-op and never trips it.
    private fun launchWatchdog(connection: JournalConnection): Job = scope.launch {
        var misses = 0
        while (isActive) {
            delay(watchdogInterval)
            if (!isActive) return@launch
            try {
                connection.ping()
                misses = 0
            } catch (e: Throwable) {
                misses += 1
                if (misses >= 2) {
                    connection.close()
                    return@launch
                }
            }
        }
    }

    private fun startRefreshSummaries() {
        synchronized(lock) {
            // Stamped for the chat list's pacing: a read that starts now
            // covers its next minute too.
            lastListRefreshAt = clock()
            refreshJob?.cancel()
            refreshJob = scope.launch { refreshSummaries() } // title/state stopgap
        }
    }

    private suspend fun backoff() {
        val a = synchronized(lock) { attempt += 1; attempt }
        val capped = min(backoffBaseSeconds * 2.0.pow((a - 1).toDouble()), 60.0)
        val jittered = capped * (0.8 + Random.nextDouble() * 0.4)
        val job = scope.launch { runCatching { delay((jittered * 1000).toLong().milliseconds) } }
        synchronized(lock) { backoffJob = job }
        job.join() // nudge()/onNetworkAvailable() cancels this → immediate retry
        synchronized(lock) { backoffJob = null }
    }

    private fun closeLive() {
        synchronized(lock) { val c = liveConnection; liveConnection = null; c }?.close()
    }

    private fun takePathChangeReconnect(): Boolean = synchronized(lock) {
        val p = pathChangeReconnect; pathChangeReconnect = false; p
    }

    private fun indexForSearch(event: JournalEvent) {
        val search = this.search ?: return
        val body = event.previewText()
        if (body.isNullOrEmpty()) return
        scope.launch {
            runCatching {
                search.index(event.convoID, event.seq.toString(), event.sender, event.ts, body)
            }
        }
    }
}

/// Whether an upload error is the server's refusal of this file, which sending
/// again unchanged can't fix, rather than a connection that didn't carry it.
internal fun isRefusedUpload(error: Throwable): Boolean {
    val api = error as? JournalApiError ?: return false
    return when (api) {
        is JournalApiError.Http -> api.status in 400..499 && api.status != 408 && api.status != 429
        is JournalApiError.Transport, JournalApiError.RateLimited, is JournalApiError.LockedOut,
        JournalApiError.Unauthenticated -> false
        // The whole account is locked: nothing is wrong with the file. It
        // waits and uploads once the lock is cleared.
        is JournalApiError.AccountLocked -> false
        else -> true
    }
}
