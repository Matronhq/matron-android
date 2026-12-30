package chat.matron.android

import android.content.Context
import android.content.pm.ApplicationInfo
import chat.matron.android.auth.AuthService
import chat.matron.android.platform.Haptics
import chat.matron.android.platform.SystemHaptics
import chat.matron.android.auth.JournalAuthService
import chat.matron.android.chat.ChatService
import chat.matron.android.chat.JournalChatService
import chat.matron.android.chat.JournalMediaService
import chat.matron.android.chat.MediaDiskCache
import chat.matron.android.chat.JournalTimelineService
import chat.matron.android.chat.MediaService
import chat.matron.android.chat.TimelineService
import chat.matron.android.journal.AgentSpawnAnswering
import chat.matron.android.journal.OutboxSessionStopper
import chat.matron.android.journal.PromptReplyQueue
import chat.matron.android.sync.NetworkMonitor
import chat.matron.android.journal.SessionStopping
import chat.matron.android.journal.ItemsProviding
import chat.matron.android.journal.TrackerLinkTitles
import chat.matron.android.designsystem.TrackerItemLinkOutcome
import chat.matron.android.journal.ItemsSync
import chat.matron.android.journal.ItemsSyncing
import chat.matron.android.journal.MemoriesSync
import chat.matron.android.journal.MissionsSync
import chat.matron.android.journal.MissionsSyncing
import chat.matron.android.journal.CoordinatorSync
import chat.matron.android.journal.ArchiveSync
import chat.matron.android.journal.PinsSync
import chat.matron.android.journal.PinsSyncing
import chat.matron.android.viewmodels.BoxesProviding
import chat.matron.android.viewmodels.JournalUsageHistoryService
import chat.matron.android.viewmodels.UsageHistoryProviding
import chat.matron.android.viewmodels.UnsentReplyStore
import chat.matron.android.viewmodels.CoordinatorConsentSettingViewModel
import chat.matron.android.viewmodels.CoordinatorSetting
import chat.matron.android.viewmodels.MemoriesListViewModel
import chat.matron.android.viewmodels.NewChatDefaultsStore
import chat.matron.android.viewmodels.RoutinesViewModel
import chat.matron.android.viewmodels.MemoryEditorViewModel
import chat.matron.android.viewmodels.MissionDetailViewModel
import chat.matron.android.viewmodels.NoticesSettingViewModel
import chat.matron.android.viewmodels.ConversationRoomsViewModel
import chat.matron.android.viewmodels.NotifySettingsStore
import chat.matron.android.viewmodels.TwoFactorSettingViewModel
import chat.matron.android.viewmodels.ApprovalCenter
import chat.matron.android.viewmodels.AccountLockMonitor
import chat.matron.android.viewmodels.AccountUnlockModel
import chat.matron.android.viewmodels.ApprovalKeysScreenModel
import chat.matron.android.viewmodels.ApprovalKeySetUpPrompt
import chat.matron.android.platform.ApprovalKeyStore
import chat.matron.android.platform.KeystoreApprovalKeyProvider
import chat.matron.android.viewmodels.ChangePasswordViewModel
import chat.matron.android.viewmodels.AccountEmailViewModel
import chat.matron.android.viewmodels.AutoArchiveSettingViewModel
import chat.matron.android.viewmodels.MissionsListViewModel
import chat.matron.android.viewmodels.TimelineViewModel
import chat.matron.android.designsystem.ChatMissionLine
import chat.matron.android.journal.MissionsRefreshOutcome
import chat.matron.android.models.Project
import chat.matron.android.viewmodels.ProjectPageViewModel
import chat.matron.android.viewmodels.GoToNumberResolver
import chat.matron.android.viewmodels.TrackerItemLinkResolver
import chat.matron.android.journal.JournalApi
import chat.matron.android.journal.TrackerSearchHit
import chat.matron.android.journal.TrackerSearchKind
import chat.matron.android.journal.JournalMaintenance
import chat.matron.android.journal.JournalStore
import chat.matron.android.journal.StoreDiagnostics
import chat.matron.android.journal.JournalSyncEngine
import chat.matron.android.journal.OkHttpWebSocketConnector
import chat.matron.android.journal.db.MatronDatabase
import chat.matron.android.models.ItemAwaiting
import chat.matron.android.models.ItemState
import chat.matron.android.models.LaunchTimeline
import chat.matron.android.models.MatronDebug
import chat.matron.android.models.UserSession
import chat.matron.android.models.journalStoreFileName
import chat.matron.android.models.legacyJournalStoreFileName
import chat.matron.android.models.signInKey
import chat.matron.android.journal.CredentialRevocationMonitor
import chat.matron.android.journal.CredentialSignal
import chat.matron.android.journal.LegacyStoreFileMove
import chat.matron.android.push.JournalPushService
import chat.matron.android.push.NotificationAnswerCheck
import chat.matron.android.push.NotificationAnswerOutcome
import chat.matron.android.push.PushService
import chat.matron.android.push.FirebasePush
import chat.matron.android.push.PushKeyStore
import chat.matron.android.push.PushMessageHandler
import chat.matron.android.push.PushNotificationActions
import chat.matron.android.push.PushNotifier
import chat.matron.android.push.PushRegistration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import chat.matron.android.search.SearchBackfillCoordinator
import chat.matron.android.search.SearchDatabase
import chat.matron.android.search.SearchService
import chat.matron.android.search.SearchServiceLive
import chat.matron.android.search.ServerFirstSearchService
import chat.matron.android.storage.EncryptedPrefsSessionStore
import chat.matron.android.storage.SessionStore
import chat.matron.android.storage.LRUCache
import chat.matron.android.storage.StoragePaths
import chat.matron.android.storage.TimelineCacheKey
import chat.matron.android.sync.SyncService
import chat.matron.android.sync.isAppProcessInForeground
import chat.matron.android.viewmodels.AgentRPCProviding
import chat.matron.android.viewmodels.DeviceLinking
import chat.matron.android.viewmodels.AgentChatProviding
import chat.matron.android.viewmodels.JournalAgentChatService
import chat.matron.android.viewmodels.DevicesProviding
import chat.matron.android.viewmodels.ItemsPanelViewModel
import chat.matron.android.viewmodels.JournalAgentRPCService
import chat.matron.android.viewmodels.JournalDeviceLinkService
import chat.matron.android.viewmodels.JournalDevicesService
import chat.matron.android.viewmodels.KeyValueBoxCapacityCache
import chat.matron.android.viewmodels.KeyValueStore
import chat.matron.android.viewmodels.RecentStartFolders
import chat.matron.android.viewmodels.SharedPreferencesKeyValueStore
import chat.matron.android.viewmodels.SyncScopeSettingModel
import chat.matron.android.journal.SyncScope
import chat.matron.android.journal.SyncStatsRecorder
import chat.matron.android.models.SyncConnectionState
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

/**
 * Composition root, porting matron-apple's `AppDependencies` (App/AppDependencies.swift).
 *
 * One [JournalCore] (API client + local Room mirror + sync engine) is built per
 * signed-in session; every per-session / per-room service factory below is a thin
 * wrapper over the same core so the engine, store, and API client stay singletons
 * for the session's lifetime. The single [sharedClient] (built with `pingInterval`
 * so the WebSocket keepalive fires) backs both the REST [JournalApi] and the
 * [OkHttpWebSocketConnector], matching the Swift note that one URLSession serves
 * both surfaces.
 *
 * Android adaptations vs iOS:
 * - No App Group container: the Room databases live under [StoragePaths.appSupport].
 * - `FileSessionStore` → [EncryptedPrefsSessionStore] (EncryptedSharedPreferences).
 * - Push is Firebase Cloud Messaging ([FirebasePush]), on only in builds that
 *   name a Firebase project. [pushService] registers the FCM token and this
 *   phone's [PushKeyStore] key with the journal's `/push/fcm/register`.
 */
class AppDependencies(
    val context: Context,
    /**
     * Test seams (production defaults). The Swift `AppDependencies()` was
     * directly constructible in the test runner because `FileSessionStore` and
     * on-disk SQLite work there; on Android EncryptedSharedPreferences needs the
     * AndroidKeyStore and Room a file, neither hermetic under Robolectric — so the
     * session store and both databases are injectable, letting the smoke test
     * build the whole graph with an in-memory store + in-memory Room.
     */
    private val sessionStoreFactory: (Context) -> SessionStore = { EncryptedPrefsSessionStore.create(it) },
    private val journalDatabaseFactory: (Context, File) -> MatronDatabase = { c, f ->
        // Room opens on first access, off the main thread; the launch
        // timeline's store-open interval closes there, with the migration
        // (if one ran) recorded nested inside it — the one launch that runs
        // v9 pays its index build and backfill here, and that contrast is
        // the headline number of apple #212.
        MatronDatabase.open(c, f) { migrationMillis ->
            LaunchTimeline.shared.endStoreOpen()
            migrationMillis?.let { LaunchTimeline.shared.recordMigration(it) }
        }
    },
    private val searchDatabaseFactory: (Context, File) -> SearchDatabase = { c, f -> SearchDatabase.open(c, f) },
    /** This phone's key for sealed notification content; AndroidKeyStore-backed, so a seam. */
    private val pushKeyStoreFactory: (Context) -> PushKeyStore = {
        PushKeyStore(EncryptedPrefsSessionStore.create(it, PushKeyStore.FILE))
    },
    /**
     * Background scope for startup sweeps and sign-out teardown. Injectable so
     * tests can pump teardown jobs on a paused dispatcher and pin down the
     * signOut/awaitPendingTeardown interleavings deterministically.
     */
    private val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

    /**
     * One shared OkHttp client (keepalive pings) for REST + WebSocket. Internal
     * (not private) so the sign-in stage can hand it to [chat.matron.android.journal.RelayApi]
     * for the rendezvous relay, which is unauthenticated and predates a session.
     */
    internal val sharedClient: OkHttpClient = OkHttpWebSocketConnector.defaultClient()

    val auth: AuthService

    /**
     * The local FTS index. `null` only if the Room search DB can't be opened;
     * the journal services all treat search as optional, so the app degrades to
     * "search disabled" rather than failing to launch.
     */
    val search: SearchService?

    /**
     * The app's plain (unencrypted) preference store — the iOS originals'
     * `UserDefaults.standard`. Holds nothing secret: answered-prompt ids,
     * recent start folders, and the app-lock settings, all of which are
     * device-local UI state rather than credentials (those live in the
     * EncryptedSharedPreferences-backed session store).
     */
    val preferences: KeyValueStore

    /**
     * This device's per-day sync counts (Settings › Sync on this device).
     * One recorder for the engine and the background worker, so both count
     * into the same days.
     */
    val syncStats: SyncStatsRecorder

    /**
     * Recent start-folder completion, a `UserDefaults` singleton on iOS; here it
     * rides the same [preferences] store, injected into the VMs the UI stage
     * constructs.
     */
    val recentStartFolders: RecentStartFolders

    /** Where the composer stages picked/pasted attachment copies. App-private
     *  and outside the cache (the OS may clear the cache), because an unsent
     *  reply keeps its files here across restarts; excluded from backups. */
    val stagingDirectory: File

    /** Every reply box's unsent text and files, kept on disk until sent. */
    val unsentReplies: UnsentReplyStore

    /** Where photos, files and voice notes waiting to be sent are kept. */
    private val mediaOutboxFiles: chat.matron.android.journal.MediaOutboxFiles

    /** Foreground haptics singleton. No-op on devices without a vibrator. */
    val haptics: Haptics = SystemHaptics(context)

    private val appSupport: File = StoragePaths.appSupport(context)
    private val journalDirectory: File = File(appSupport, "journal-store").apply { mkdirs() }

    /**
     * One journal stack per signed-in session: the API client, the local Room
     * mirror (+ its database handle), and the sync engine that's the sole writer
     * of that mirror.
     */
    class JournalCore(
        val api: JournalApi,
        val db: MatronDatabase,
        /**
         * Where the mirror lives on disk — the Storage section's size row.
         * `null` for a mirror in memory (an inert stack, or a launch whose old
         * database could not be made whole — see [LegacyStoreFileMove]).
         */
        val dbFile: File?,
        val store: JournalStore,
        val engine: JournalSyncEngine,
        /**
         * Background store housekeeping (TTL + retention sweeps and the
         * matching search removal). Replaces the boot-time purge the
         * composition root used to launch at store creation; stopped (and
         * its in-flight pass awaited) by sign-out before the wipe.
         */
        val maintenance: JournalMaintenance,
        /**
         * Keeps the tracker cache fresh off the engine's item markers and
         * connection state; started with the core, stopped (and awaited)
         * before the sign-out wipe so no in-flight fetch writes into it.
         */
        val itemsSync: ItemsSync,
        /**
         * Keeps the mission cache fresh off the engine's mission/milestone
         * markers and connection state; same lifecycle as [itemsSync].
         */
        val missionsSync: MissionsSync,
        /** Memories (spec 2026-09-27): in-memory list + writes, per session. */
        val memoriesSync: MemoriesSync,
        /** Pinned desk chats: the journal's list, cached for a cold start. */
        val pinsSync: PinsSync,
        /** The journal-held Coordinator, mirrored into [CoordinatorSetting]. */
        val coordinatorSync: CoordinatorSync,
        /** Settings → Notifications and each chat's Notifications menu. */
        val notifySettings: NotifySettingsStore,
        /**
         * Background search-history backfill sweep for this session (see
         * [SearchBackfillCoordinator]). Cancelled on sign-out, and joined by
         * teardown before the search wipe so a straggler page can't re-insert
         * the previous user's rows after the wipe.
         */
        var backfillJob: Job? = null,
        /**
         * The launch sweep of the queued attachments' folder. The folder is
         * shared by every sign-in, so sign-out waits for it: a late one would
         * delete a file the next account had just queued.
         */
        val mediaSweepJob: Job? = null,
        /** Invite links waiting to be shown once; in memory only. */
        val inviteLinks: chat.matron.android.journal.RevealedInviteLinks =
            chat.matron.android.journal.RevealedInviteLinks(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)),
        /**
         * Decides when the server has revoked this sign-in's token (see
         * [CredentialRevocationMonitor]); fed by [api] and [engine]. Disarmed
         * on an inert stack and by sign-out.
         */
        val revocation: CredentialRevocationMonitor = CredentialRevocationMonitor(onRevoked = {}).apply { cancel() },
        /** The account this stack is for (its per-account caches are cleared with it). */
        val userID: String = "",
        /**
         * The account's approval keys and this device's own: the confirm
         * sheet every signed request goes through. Null only for a core
         * built without one (tests).
         */
        var approvals: ApprovalCenter? = null,
    )

    /**
     * One journal stack per sign-in, keyed by [signInKey] (user, journal and
     * device id), never by the user id alone: after a sign-out and a new
     * sign-in to the same account, a late call for the old sign-in must not
     * hand the new one the old token's stack.
     */
    private val cores: MutableMap<String, JournalCore> = mutableMapOf()

    /**
     * Sign-ins this object has signed out of. [core] refuses them: a screen
     * that still holds the old session after sign-out gets an inert stack
     * (see [refusedCore]) instead of a new live one on the revoked token.
     */
    private val retiredSignIns: MutableSet<String> = mutableSetOf()

    /** The inert stacks handed to retired sign-ins, one each. */
    private val refusedCores: MutableMap<String, JournalCore> = mutableMapOf()

    /** Per-sign-in [MediaService] cache — one instance (one image cache) per sign-in. */
    private val mediaServices: MutableMap<String, MediaService> = mutableMapOf()

    /// Each account's on-disk media cache (chat images and files, kept for a
    /// week after last use), closed and deleted at sign-out.
    private val mediaCaches: MutableMap<String, MediaDiskCache> = mutableMapOf()
    private val mediaCacheRoot: File = MediaDiskCache.rootDirectory(context.cacheDir)

    /**
     * Revokes are handed to the host on the main thread: they are found on
     * OkHttp's threads and in the sync engine's coroutines.
     */
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * Per-room [TimelineService] cache, bounded LRU so a long session that visits
     * many rooms doesn't accumulate one timeline handle per room forever. Mirrors
     * the iOS `timelineCache`.
     */
    private var timelineCache = LRUCache<TimelineCacheKey, JournalTimelineService>(timelineCacheLimit)

    init {
        val sessionStore = sessionStoreFactory(context)
        auth = JournalAuthService(sessionStore = sessionStore, client = sharedClient)

        search = runCatching {
            SearchServiceLive(searchDatabaseFactory(context, StoragePaths.searchDb(appSupport)))
        }.onFailure { MatronDebug.breadcrumb("AppDependencies: search DB open failed: $it") }.getOrNull()

        val prefs = context.getSharedPreferences("matron-kv", Context.MODE_PRIVATE)
        preferences = SharedPreferencesKeyValueStore(prefs)
        LaunchTimeline.shared.attachStore(preferences)
        syncStats = SyncStatsRecorder(preferences)
        recentStartFolders = RecentStartFolders(preferences)

        stagingDirectory = File(context.noBackupFilesDir, "staged-attachments").apply { mkdirs() }
        unsentReplies = UnsentReplyStore(File(context.noBackupFilesDir, "unsent-replies"), stagingDirectory)
        // Copies left by a crash between staging and saving, before any
        // reply box exists. The old cache location held nothing worth keeping.
        unsentReplies.sweepOrphans()
        // Queued attachments live in a folder of their own, so the sweep
        // above (staged files no reply box names) can never take one.
        mediaOutboxFiles = chat.matron.android.journal.MediaOutboxFiles(File(context.noBackupFilesDir, "media-outbox"))
        runCatching { File(context.cacheDir, "attachments").deleteRecursively() }
    }

    /** Answers to prompts, kept until the journal confirms them. */
    /// Prompt answers waiting for the journal, one file per account: an
    /// answer written late by a signed-out session can then never be read
    /// by the next account's.
    private fun promptReplyQueue(userID: String): PromptReplyQueue {
        val name = java.security.MessageDigest.getInstance("SHA-256").digest(userID.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(32)
        return PromptReplyQueue(File(File(context.noBackupFilesDir, "prompt-replies"), "$name.json"))
    }

    /**
     * The device has a network again (or a different one): reconnect now
     * rather than after the rest of a backoff. Live stacks only.
     */
    private fun networkBecameAvailable(changed: Boolean) {
        if (signingOut) return
        synchronized(this) { cores.values.toList() }.forEach { it.engine.reconnectNow(networkChanged = changed) }
    }

    /** Null when the encrypted store cannot be opened: push then registers without a key. */
    private val pushKeyStore: PushKeyStore? by lazy {
        runCatching { pushKeyStoreFactory(context) }
            .onFailure { MatronDebug.breadcrumb("push: key store unavailable: ${it.javaClass.simpleName}") }
            .getOrNull()
    }

    val pushNotifier: PushNotifier by lazy { PushNotifier(context) }

    // After init: `preferences` is set there.
    private val pushRegistrationState =
        MutableStateFlow(PushRegistration.fromStored(preferences.getString(PUSH_REGISTRATION_KEY)))

    /**
     * Where this phone's push registration stands (Settings → Notifications
     * says so). Null until the first attempt of this sign-in; remembered
     * across launches.
     */
    val pushRegistration: StateFlow<PushRegistration?> get() = pushRegistrationState

    private fun notePushRegistration(result: PushRegistration) {
        pushRegistrationState.value = result
        preferences.setString(PUSH_REGISTRATION_KEY, result.stored)
    }

    /**
     * Bumped at every sign-out. Push work that began before one (a token
     * registration, an answer from a notification, a message being shown)
     * checks it afterwards and leaves no trace for the signed-out account.
     */
    @Volatile
    var pushGeneration: Long = 0L
        private set

    /** Registers this phone for push with [session]'s journal (after sign-in, and at each launch). */
    suspend fun registerPush(session: UserSession): PushRegistration {
        val started = pushGeneration
        return pushService(session, started).register().also { finishRegistration(started, it) }
    }

    /// Records [result] unless a sign-out came in between. (No key can be
    /// left behind: [PushKeyStore.publicKeyForRegistration] makes none once
    /// the generation has moved, under the lock sign-out's delete takes.)
    private fun finishRegistration(started: Long, result: PushRegistration) {
        if (pushGeneration == started) notePushRegistration(result)
    }

    /**
     * A new FCM token from Firebase: the signed-in account's journal learns
     * it. It may arrive with no activity running, so this uses the stored
     * session and a plain API client, as [answerItem] does.
     */
    suspend fun registerPushToken(token: String) {
        val started = pushGeneration
        val session = runCatching { auth.restoreSession() }.getOrNull() ?: return
        val api = JournalApi(session.homeserverURL, sharedClient, session.accessToken)
        val result = JournalPushService(
            api,
            pushKey = { pushKeyStore?.publicKeyForRegistration { pushGeneration == started } },
            token = { token },
        ).register(token)
        finishRegistration(started, result)
    }

    /** Turns FCM messages into notifications (MatronMessagingService). */
    fun pushMessageHandler(): PushMessageHandler = PushMessageHandler(
        notifier = pushNotifier,
        privateKey = { pushKeyStore?.privateKey() },
        signedIn = { runCatching { runBlocking { auth.restoreSession() } }.getOrNull() != null },
        generation = { pushGeneration },
        itemNeedsUser = ::itemNeedsUser,
    )

    /**
     * Whether the journal still has the item open and awaiting the user;
     * null when it can't be read. Like [answerItem] it may run with no
     * session core.
     */
    private suspend fun itemNeedsUser(itemID: String): Boolean? {
        val session = runCatching { auth.restoreSession() }.getOrNull() ?: return null
        val item = try {
            JournalApi(session.homeserverURL, sharedClient, session.accessToken).item(itemID).item
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        return item.state == ItemState.OPEN && item.awaiting == ItemAwaiting.USER
    }

    /**
     * A button tapped on an item's notification: the same answer a tap on
     * the item's own button sends (the label as both the action and the
     * comment's text). It may run with no activity and no session core, so
     * it uses the stored session and a plain API client.
     *
     * It reads the item first. A question that must be answered in the app
     * (a consent card, a signed answer, several answers at once) or a
     * button the item no longer offers is not sent ([NotificationAnswerCheck]).
     * Nor is anything when the item can't be read (a notification left
     * from another account, or no connection).
     */
    suspend fun answerItem(answer: PushNotificationActions.Answer): NotificationAnswerOutcome {
        val session = runCatching { auth.restoreSession() }.getOrNull() ?: return NotificationAnswerOutcome.OPEN_IN_APP
        return NotificationAnswerCheck.answer(answer, JournalApi(session.homeserverURL, sharedClient, session.accessToken))
    }

    /**
     * Builds (or returns the cached) journal stack for [session]. A store that
     * fails to open is unrecoverable config; the exception propagates rather than
     * limping along with a null store every caller would have to guard.
     */
    @Synchronized
    private fun core(session: UserSession): JournalCore {
        val key = session.signInKey
        cores[key]?.let { return it }
        // A sign-in this object already signed out of: never a live stack
        // again. Building one here would reopen the account's database and
        // reconnect on the revoked token, and a new sign-in to the same
        // account could then pick that stack up, be refused, and sign out.
        if (key in retiredSignIns) return refusedCore(session)
        val core = buildCore(session, dbFile = adoptLegacyStoreFile(session), live = true)
        cores[key] = core
        return core
    }

    /**
     * An inert stack for a sign-in that has been signed out: its database is
     * in memory, nothing in it is started, it holds no token, and its
     * revocation check is off, so it can neither touch the next sign-in's
     * files nor sign it out. Screens that outlive their session read empty
     * data from it until they go away.
     */
    private fun refusedCore(session: UserSession): JournalCore =
        refusedCores.getOrPut(session.signInKey) {
            MatronDebug.breadcrumb("AppDependencies: refused a journal stack for a signed-out session")
            buildCore(session, dbFile = null, live = false)
        }

    /** This sign-in's local journal mirror, named per sign-in. */
    internal fun journalStoreFile(session: UserSession): File = File(journalDirectory, session.journalStoreFileName)

    /**
     * Moves the mirror an older build kept as `<user>.sqlite` to this
     * sign-in's name, once. Only a restored session can find one: a fresh
     * sign-in empties the directory first. Returns the file to open: the old
     * one, for now, if the move could not finish, or `null` (an in-memory
     * database for this launch) if the old one could not be made whole.
     */
    private fun adoptLegacyStoreFile(session: UserSession): File? = LegacyStoreFileMove.adopt(
        legacy = File(journalDirectory, session.legacyJournalStoreFileName),
        target = journalStoreFile(session),
    )

    /**
     * Builds a journal stack. [live] `false` is the refused stack: no token,
     * no revocation check, no search, no launch timings, and nothing started.
     * [dbFile] `null` keeps the mirror in memory.
     */
    private fun buildCore(session: UserSession, dbFile: File?, live: Boolean): JournalCore {
        // Built first so the API client and the engine report to it from
        // their very first request: a revoke found while a restored session
        // is still connecting at launch counts too.
        val revocation = CredentialRevocationMonitor(
            onRevoked = { mainScope.launch { credentialsRevoked(session) } },
        )
        if (!live) revocation.cancel()
        val api = JournalApi(
            baseUrl = session.homeserverURL,
            client = sharedClient,
            token = if (live) session.accessToken else null,
            authResponses = revocation::noteResponse,
        )
        // The file-backed factory closes the store-open interval on first open.
        if (live && dbFile != null) LaunchTimeline.shared.beginStoreOpen()
        val db = if (dbFile != null) journalDatabaseFactory(context, dbFile) else MatronDatabase.inMemory(context)
        val store = JournalStore(
            db = db, ownSender = "user:${session.userID}",
            // Queued attachments' files. An inert stack queues nothing.
            mediaOutboxFiles = if (live) mediaOutboxFiles else null,
        )
        val search = if (live) this.search else null
        val engine = JournalSyncEngine(
            api = api,
            store = store,
            connector = OkHttpWebSocketConnector(client = sharedClient),
            // An inert stack's engine is never started; if something did
            // start it, a hello with no token is simply refused.
            token = if (live) session.accessToken else "",
            ownSender = "user:${session.userID}",
            search = search,
            archive = ArchiveSync(store = store, writer = api),
            credentialSignals = revocation::handle,
            pages = api,
            promptReplies = if (live) promptReplyQueue(session.userID) else PromptReplyQueue(),
            // Settings › Sync on this device: per device, not per account.
            syncScope = SyncScope.stored(preferences),
            stats = if (live) syncStats else null,
            isAppInFront = { chat.matron.android.sync.MainAppVisibility.isStarted },
            mediaUploader = { file, contentType -> api.uploadMedia(file, contentType, null) },
        )
        if (live) {
            // Something was sent with no connection: ask the system to wake
            // the app once there is a network, so it leaves the phone even if
            // the app is closed by then.
            engine.onQueuedWithoutConnection = {
                runCatching { chat.matron.android.sync.OutboxCatchUpWorker.flushWhenOnline(context) }
            }
        }
        // Files a crash left in the queue's folder. One it stopped while
        // handing over has to be settled before a composer reads its saved
        // reply, or it would offer a queued message again, so then (only
        // then) this is waited for.
        val mediaSweepJob = if (live) appScope.launch { runCatching { engine.sweepMediaOutboxFiles() } } else null
        if (live && mediaOutboxFiles.hasUnsettledHandovers) runBlocking { mediaSweepJob?.join() }
        val maintenance = JournalMaintenance(
            store = store,
            search = search,
            openConversations = { engine.viewedConversationIDs() },
        )
        val itemsSync = ItemsSync(
            api = api,
            store = store,
            markers = { engine.itemMarkers() },
            connectionStates = { engine.stateStream },
        )
        val missionsSync = MissionsSync(
            api = api,
            store = store,
            markers = { engine.missionMarkers() },
            connectionStates = { engine.stateStream },
            // A mission detail refresh re-fetches the cached open items the
            // server no longer lists under that mission (closed or moved).
            refreshItem = itemsSync::refreshItem,
        )
        // Memories (spec 2026-09-27): in-memory, fetched when the screen
        // shows; markers and reconnects refetch a list that was loaded.
        val memoriesSync = MemoriesSync(
            api = api,
            markers = { engine.memoryMarkers() },
            connectionStates = { engine.stateStream },
        )
        val pinsSync = PinsSync(
            api = api,
            updates = { engine.pinsUpdates() },
            cache = preferences,
            userID = session.userID,
        )
        val coordinatorSync = CoordinatorSync(
            api = api,
            setting = CoordinatorSetting(session.userID, preferences),
            updates = { engine.coordinatorUpdates() },
        )
        val notifySettings = NotifySettingsStore(
            api = api,
            updates = { engine.notifyUpdates() },
            connectionStates = { engine.stateStream },
        )
        val core = JournalCore(
            api, db, dbFile, store, engine, maintenance, itemsSync, missionsSync, memoriesSync,
            pinsSync = pinsSync, coordinatorSync = coordinatorSync, notifySettings = notifySettings,
            mediaSweepJob = mediaSweepJob, revocation = revocation, userID = session.userID,
        )
        // The account lock: every answer and the socket say whether it holds.
        api.accountLock = accountLock
        engine.accountLock = accountLock
        core.approvals = ApprovalCenter(
            api = api,
            keys = KeystoreApprovalKeyProvider(
                context,
                // Debuggable builds also take a software-held key, for
                // emulators without secure hardware; release builds refuse it.
                allowSoftwareKeys = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
            ),
            // One record per journal account: the journal's host and port
            // and any base path it is served under.
            store = ApprovalKeyStore(preferences, ApprovalCenter.journalScope(session.homeserverURL), session.userID),
            user = session.userID,
            deviceID = session.deviceID.toLongOrNull(),
            deviceName = approvalKeyName,
            journalHost = ApprovalCenter.journalHost(session.homeserverURL),
        )
        if (!live) return core
        core.itemsSync.onInviteLink = { link, askId ->
            core.inviteLinks.show(link, chat.matron.android.journal.RevealedInviteLinks.Source.ASK, askId)
        }
        // Nothing proportional to store history runs on the launch path any
        // more (apple #212): the tool-output TTL sweep that used to be
        // launched here at store creation — a full `event` scan in one write
        // transaction on every launch — now runs watermarked and chunked
        // inside JournalMaintenance, 10 s after this core is built or as soon
        // as the first catch-up reaches the live cursor, whichever comes
        // first, then hourly, and on every foreground when the last pass is
        // older than an hour.
        engine.attachMaintenance(maintenance)
        engine.setCatchUpCompleteHandler {
            // The engine must not call LaunchTimeline itself; this hook lets
            // the app layer record the mark the first time the replay
            // reaches the live cursor — and lets maintenance past its launch
            // hold early, since catch-up reaching the cursor is the signal
            // the launch path is over.
            LaunchTimeline.shared.mark(LaunchTimeline.Mark.CATCH_UP_COMPLETE)
            appScope.launch { maintenance.runAfterCatchUp() }
        }
        maintenance.start()
        // Subscribes to markers and connection state; the first `Running`
        // runs the probe refresh (a 404 hides the tracker UI) and drains any
        // outbox rows left from the previous run.
        itemsSync.start()
        // Same probe for `/missions`: a 404 hides the Missions tab.
        missionsSync.start()
        memoriesSync.start()
        pinsSync.start()
        coordinatorSync.start()
        notifySettings.start()
        core.backfillJob = startBackfill(search = search, api = api, store = store, syncScope = { engine.syncScope.value })
        return core
    }

    /**
     * The session's background sweeper — the foreground trigger and the
     * periodic worker call `runIfDue()` on it. Reads the EXISTING core only:
     * housekeeping never builds a journal stack. A trigger that lands after
     * [signOut] has cleared [cores] — the worker's post-catch-up run, or the
     * foreground hook on the way out — would otherwise recreate an engine,
     * sweeper and backfill against the very file teardown is about to wipe
     * and close (Bugbot, #73). `null` then; the caller skips the pass, and a
     * worker-started process sweeps once `backgroundCatchUp` has built the
     * core it needs anyway.
     */
    @Synchronized
    fun journalMaintenance(session: UserSession): JournalMaintenance? = cores[session.signInKey]?.maintenance

    /**
     * Settings › Storage's numbers: on-disk size of the journal mirror and
     * the FTS index (`.sqlite` + `-wal` + `-shm`), row counts, and the last
     * maintenance stamp. On demand only, off the main thread.
     */
    suspend fun storeSizes(session: UserSession): StoreDiagnostics.Sizes {
        val core = core(session)
        return StoreDiagnostics.sizes(
            store = core.store,
            journalFile = core.dbFile,
            searchFile = if (search != null) StoragePaths.searchDb(appSupport) else null,
        )
    }

    /**
     * Kicks off the background search-history backfill for a session's core:
     * a low-priority sweep that walks every conversation's server history into
     * the FTS index, so search covers messages this device never saw live
     * (fresh installs and snapshot re-bootstraps start with an empty message
     * index). Retries with backoff while any conversation fails (offline
     * launch, server error). Stays resident for the whole session even after a
     * clean sweep: a mid-session `snapshot_required` bootstrap resets the
     * backfill bookkeeping (the engine's cold-start `resetBackfill`) and only
     * a later pass here re-walks the gap — exiting after the first clean sweep
     * would leave that hole until the next launch. An all-complete idle pass
     * is pure local reads, so the long cadence costs no network.
     *
     * Ported from matron-apple's `AppDependencies.startBackfill` (including
     * Apple PR #130's page-batched indexing in the coordinator). Android
     * deviations: a coroutine [Job] on [appScope] instead of a `Task`; the
     * "don't page history while backgrounded" check reads process importance
     * ([isAppProcessInForeground] — the same check the catch-up worker uses)
     * instead of `UIApplication.applicationState`; the iOS-only
     * `resetBookkeepingFirst` late-attach path is dropped because the Android
     * search DB opens with the process (no device-unlock deferral).
     */
    private fun startBackfill(
        search: SearchService?,
        api: JournalApi,
        store: JournalStore,
        /// Read on every pass: the setting can change while the app runs.
        syncScope: () -> SyncScope,
    ): Job? {
        if (search == null) return null
        val coordinator = SearchBackfillCoordinator(search = search) { convoID, beforeSeq, limit ->
            api.messages(convoID, beforeSeq, limit)
        }
        return appScope.launch {
            // Let the initial connect + catch-up replay land before adding
            // background request load.
            delay(10_000)
            var backoffMillis = 30_000L
            while (true) {
                // Backgrounded (a WorkManager catch-up wake or the outbox
                // grace window): that runtime belongs to catch-up and send
                // delivery, not to history paging — don't spend its radio
                // time on a sweep the next foreground can run.
                if (!isAppProcessInForeground(context)) {
                    delay(60_000)
                    continue
                }
                // For you only: a chat's history is fetched when it is
                // opened, not swept in the background (search asks the
                // journal for what this device does not hold).
                if (syncScope() == SyncScope.FOR_YOU) {
                    delay(60_000)
                    continue
                }
                // An empty list means the first snapshot hasn't landed yet —
                // treat it like a failed pass and retry on the backoff curve.
                val ids = runCatching { store.allConversationIDs() }.getOrDefault(emptyList())
                if (ids.isNotEmpty() && coordinator.run(ids)) {
                    backoffMillis = 30_000 // a later failure restarts the curve
                    delay(900_000)
                } else {
                    delay(backoffMillis)
                    backoffMillis = (backoffMillis * 2).coerceAtMost(600_000)
                }
            }
        }
    }

    fun syncService(session: UserSession): SyncService = core(session).engine

    /**
     * Whether the journal says the account is locked (HTTP 423, the socket's
     * `panic` frame or a refused hello). One for the app: one account is
     * signed in at a time.
     */
    @Volatile
    private var signingOut = false

    val accountLock: AccountLockMonitor = AccountLockMonitor().also { monitor ->
        // Replies held while the account was locked go once it is cleared.
        monitor.whenCleared {
            // Not the outbox of a sign-in that is going.
            if (signingOut) return@whenCleared
            // Read under the monitor every other use of `cores` takes: this
            // runs on the socket's or OkHttp's thread.
            synchronized(this@AppDependencies) { cores.values.toList() }
                .forEach { core -> appScope.launch { core.itemsSync.drainOutbox() } }
        }
    }

    /**
     * The app's window came to the front. For you reads the tracker list
     * at once (what changed since its last read), ahead of the socket's
     * reconnect and replay. Live stacks only; this never builds one.
     */
    fun appCameToForeground() {
        if (signingOut) return
        synchronized(this) { cores.values.toList() }.forEach {
            it.itemsSync.refreshOnForeground()
            it.engine.appCameToFront()
            // Do not sit out a reconnect backoff with the app on screen.
            it.engine.reconnectNow(networkChanged = false)
        }
    }

    /**
     * Unlocking the account from this device, when the lock froze it: the
     * confirm sheet and signature, `POST /panic/unlock`, then the new token
     * saved and swapped into the API client and the socket. An answer that
     * comes back after a sign-out (or a new sign-in) is thrown away.
     */
    fun makeAccountUnlockModel(session: UserSession): AccountUnlockModel {
        val core = core(session)
        val center = approvalCenter(session)
        return AccountUnlockModel(
            monitor = accountLock,
            api = core.api,
            sign = { since -> center.signUnlock(since, AccountUnlockModel.unlockDetail(since)) },
            adoptToken = { token ->
                // Saved first, so the next launch has it; then every client of
                // this session uses it.
                val saved = runCatching { auth.persist(session.copy(accessToken = token)) }.isSuccess
                core.api.setToken(token)
                core.engine.replaceToken(token)
                saved
            },
            isCurrent = { synchronized(this) { cores.values.any { it === core } } },
            // No revocation sign-out while the unlock swaps the token: the old
            // token is refused from the moment the journal unlocks.
            attempt = AccountUnlockModel.Attempt(
                begin = { core.revocation.hold() },
                end = { tookNewToken -> core.revocation.release(discard = tookNewToken) },
            ),
        )
    }

    /** The session's approval centre: keys, and the confirm sheet signing goes through. */
    fun approvalCenter(session: UserSession): ApprovalCenter = core(session).approvals!!

    /** Settings ▸ Approval keys. */
    fun makeApprovalKeysScreenModel(session: UserSession): ApprovalKeysScreenModel =
        ApprovalKeysScreenModel(approvalCenter(session))

    /** The For you card that invites setting up an approval key; Not Now is kept per account. */
    fun makeApprovalKeySetUpPrompt(session: UserSession): ApprovalKeySetUpPrompt = ApprovalKeySetUpPrompt(
        center = approvalCenter(session),
        store = preferences,
        host = ApprovalCenter.journalScope(session.homeserverURL),
        user = session.userID,
    )

    /** What this device's approval key is called on the account: the model's name. */
    private val approvalKeyName: String
        get() = listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL)
            .filter { it.isNotBlank() }
            .let { parts -> if (parts.size == 2 && parts[1].startsWith(parts[0], ignoreCase = true)) listOf(parts[1]) else parts }
            .joinToString(" ")
            .ifBlank { "Android device" }
            .take(40)

    /**
     * Bounded background catch-up — the Android analog of iOS's BGAppRefresh
     * handler (`chat.matron.refresh`): ensures the sync engine is running,
     * waits (capped) until the journal is caught up, then gives queued outbox
     * rows a short grace to flush so a send-then-pocket actually delivers.
     * When this call started the engine itself (app not visible), it stops it
     * again so a background process doesn't hold a socket open between runs;
     * an engine the UI started is left untouched.
     */
    suspend fun backgroundCatchUp(session: UserSession, isAppVisible: () -> Boolean = { false }) {
        try {
            val engine = core(session).engine
            val startedHere = !engine.isRunning()
            if (startedHere) engine.beginSync()
            // stateStream is a StateFlow: an already-Running engine passes through
            // immediately. The cap bounds the whole wait, not each yield.
            withTimeoutOrNull(15_000) {
                engine.stateStream.first { it is SyncConnectionState.Running }
            }
            // An answer to a prompt given offline: a moment to leave.
            withTimeoutOrNull(5_000) {
                while (engine.hasPendingPromptReplies()) delay(250)
            }
            withTimeoutOrNull(10_000) {
                while (engine.hasPendingOutbox()) delay(500)
            }
            // A queued photo or voice note has to upload first: give it
            // longer than text, still well inside a worker's allowance.
            withTimeoutOrNull(120_000) {
                while (engine.hasPendingMediaOutbox()) delay(500)
            }
            if (startedHere && !isAppVisible()) engine.endSync()
        } finally {
            // The process may be stopped as soon as the worker returns, a
            // failed or cancelled catch-up included.
            syncStats.flush()
        }
    }

    /** Whether the session's offline outbox still holds unsent messages (the share screen waits on it). */
    suspend fun hasPendingOutbox(session: UserSession): Boolean = core(session).engine.hasPendingTextOutbox()

    /** Whether a queued photo, file or voice note is still to be sent. */
    suspend fun hasPendingMediaOutbox(session: UserSession): Boolean = core(session).engine.hasPendingMediaOutbox()

    /**
     * Sends what the item outbox holds (replies, taps and new items written
     * offline), bounded for a background wake. Without it they would wait
     * until the app is next opened. Returns whether anything is still queued.
     */
    suspend fun drainItemOutbox(session: UserSession, budgetMs: Long = 20_000): Boolean {
        val items = core(session).itemsSync
        if (!items.hasPendingOutbox()) return false
        withTimeoutOrNull(budgetMs) {
            items.drainOutbox()
            // A pass already running (started as the connection came up)
            // makes the call above return at once: wait for that pass too.
            while (items.isDraining()) delay(250)
        }
        return items.hasPendingOutbox()
    }

    fun chatService(session: UserSession): ChatService {
        val core = core(session)
        return JournalChatService(store = core.store, engine = core.engine)
    }

    fun mediaService(session: UserSession): MediaService =
        synchronized(this) {
            mediaServices.getOrPut(session.signInKey) {
                val cache = MediaDiskCache(MediaDiskCache.directory(mediaCacheRoot, session.userID))
                mediaCaches[session.signInKey] = cache
                JournalMediaService(core(session).api, cache)
            }
        }

    /**
     * The session's journal store, for read-only feature queries (media
     * browser). Same instance the sync engine writes. Port of apple #142's
     * `journalStore(for:)`.
     */
    fun journalStore(session: UserSession): JournalStore = core(session).store

    /** The tracker's sync for a session, for the panel and detail view models. */
    fun itemsSync(session: UserSession): ItemsSyncing = core(session).itemsSync

    fun missionsSync(session: UserSession): MissionsSyncing = core(session).missionsSync

    /** The session's pinned desk chats (journal "Pinned desk chats"). */
    fun pinsSync(session: UserSession): PinsSyncing = core(session).pinsSync

    /**
     * Whether this device's stored session state for a conversation follows
     * the journal live (every one on Everything, only the Coordinator's on
     * For you only). The item thread's working indicator asks it.
     */
    fun sessionLiveness(session: UserSession): (String) -> Boolean {
        val engine = core(session).engine
        return engine::followsSessionStateLive
    }

    /** Settings › Sync on this device: saved here, applied by the session's engine. */
    fun makeSyncScopeSettingModel(session: UserSession, scope: CoroutineScope): SyncScopeSettingModel {
        val engine = core(session).engine
        return SyncScopeSettingModel(
            preferences = preferences, apply = engine::setSyncScope, scope = scope, stats = syncStats,
        )
    }

    /** The session's journal-held Coordinator (Coordinator redesign §3a). */
    fun coordinatorSync(session: UserSession): CoordinatorSync = core(session).coordinatorSync

    /** The session's notification settings (`GET`/`PUT /notify`), shared by every surface. */
    fun notifySettings(session: UserSession): NotifySettingsStore = core(session).notifySettings

    /** Agent box id → name, live — the pin successor hint names the box. */
    fun agentNamesFlow(session: UserSession): kotlinx.coroutines.flow.Flow<Map<Long, String>> =
        core(session).store.agentNamesFlow()

    /**
     * The one Missions list instance per signed-in session (apple #209):
     * feeds the Missions tab, its badge and the shell's support gate.
     * Created and started by the shell, stopped when the shell leaves the
     * composition on sign-out — like [makeDecisionsViewModel].
     */
    fun makeMissionsListViewModel(session: UserSession, scope: CoroutineScope): MissionsListViewModel {
        val c = core(session)
        return MissionsListViewModel(store = c.store, sync = c.missionsSync, scope = scope)
    }

    /**
     * The Projects timeline's view model, one per signed-in session: the
     * Projects tab's week page reads it, and it reads the journal only when
     * the tab first shows.
     */
    fun makeTimelineViewModel(
        session: UserSession,
        scope: CoroutineScope,
        askCoordinator: (suspend (String) -> Unit)? = null,
    ): TimelineViewModel = TimelineViewModel(timeline = core(session).api, scope = scope, askCoordinator = askCoordinator)

    /** A project's page (or one of its sections): a fresh view model per screen. */
    fun makeProjectPageViewModel(
        session: UserSession,
        projectID: String,
        askCoordinator: (suspend (String) -> Unit)? = null,
        projectChanged: () -> Unit = {},
    ): ProjectPageViewModel {
        val c = core(session)
        return ProjectPageViewModel(
            projectID = projectID, timeline = c.api, projects = c.api,
            unfiledMissions = { c.store.missionsFlow(chat.matron.android.models.MissionState.OPEN).first().filter { it.projectID == null } },
            askCoordinator = askCoordinator,
            missionChanged = { id -> c.missionsSync.refreshMission(id) },
            projectChanged = projectChanged,
        )
    }

    /**
     * The mission and project line under a chat's title, read from the
     * journal (`GET /conversations/:id/missions`, then the project's title):
     * null when the conversation was never on a mission, a failure when the
     * read failed (the header then keeps what it showed).
     */
    suspend fun chatMissionLine(session: UserSession, convoID: String): Result<ChatMissionLine?> =
        try {
            val api = core(session).api
            val line = ChatMissionLine.from(api.conversationMissions(convoID))
            // The project's title is part of the read: when it fails, the
            // whole read fails and the header keeps what it showed.
            Result.success(line?.projectID?.let { id -> line.copy(projectTitle = api.timelineProject(id).project.title) } ?: line)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            Result.failure(error)
        }

    /** The open projects a mission can be moved to. */
    suspend fun openProjects(session: UserSession): List<Project> = core(session).api.listProjects(openOnly = true)

    /** Files [missionID] in [projectID], then refreshes the mission's cached row. */
    suspend fun moveMission(session: UserSession, missionID: String, projectID: String) {
        val c = core(session)
        c.api.setMissionProject(missionID, projectID)
        // The page reads the cached row: a refetch that failed would leave it
        // on the old project with nothing said, so say so.
        val outcome = c.missionsSync.refreshMission(missionID)
        if (outcome is MissionsRefreshOutcome.Failed) {
            throw IllegalStateException("The mission moved, but this page couldn't refresh: ${outcome.message}")
        }
    }

    /** A project's title, for the chip on a mission's page; null when it can't be read. */
    suspend fun projectTitle(session: UserSession, projectID: String): String? =
        try {
            core(session).api.timelineProject(projectID).project.title
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            null
        }

    /** The Memories list VM, per screen showing (spec 2026-09-27 memories). */
    fun makeMemoriesListViewModel(session: UserSession, scope: CoroutineScope): MemoriesListViewModel =
        MemoriesListViewModel(sync = core(session).memoriesSync, scope = scope)

    /** Settings → Coordinator → Routines: one VM shared by the list and its editor. */
    fun makeRoutinesViewModel(session: UserSession, scope: CoroutineScope): RoutinesViewModel {
        val c = core(session)
        return RoutinesViewModel(api = c.api, markers = { c.engine.routineMarkers() }, scope = scope)
    }

    /** The editor VM for one memory by name, or a new one when [name] is null. */
    fun makeMemoryEditorViewModel(session: UserSession, name: String?, scope: CoroutineScope): MemoryEditorViewModel =
        MemoryEditorViewModel(name = name, sync = core(session).memoriesSync, scope = scope)

    /** A fresh detail VM per mission page (not cached: one page, one mission). */
    fun makeMissionDetailViewModel(session: UserSession, missionID: String, scope: CoroutineScope): MissionDetailViewModel {
        val c = core(session)
        return MissionDetailViewModel(missionID = missionID, store = c.store, sync = c.missionsSync, scope = scope)
    }

    /**
     * Which mission a conversation belongs to, live (spec: Transcript and
     * title). `null` until the first missions refresh lands — exactly when
     * the title-tap affordance should appear.
     */
    fun missionIDFlow(session: UserSession, convoID: String): kotlinx.coroutines.flow.Flow<String?> =
        core(session).store.missionIDFlow(convoID)

    /** The tracker's network surface — the session's API client. */
    fun itemsApi(session: UserSession): ItemsProviding = core(session).api

    /**
     * Per-chat / cross-chat items panel (spec: Apps → Panel content).
     * `convoID = null` is the app-wide instance — see [makeDecisionsViewModel].
     * [scope] is the host's lifecycle scope (the Swift original's implicit
     * `@MainActor` tasks).
     */
    fun makeItemsPanelViewModel(session: UserSession, convoID: String?, scope: CoroutineScope): ItemsPanelViewModel {
        val c = core(session)
        return ItemsPanelViewModel(
            convoID = convoID, store = c.store, api = c.api, sync = c.itemsSync, scope = scope, approvals = c.approvals,
        )
    }

    /**
     * A chat header's "Rooms · n": the agent-chat rooms [convoID] takes part
     * in, live off the session store's rooms stream. One per chat showing.
     */
    fun makeConversationRoomsViewModel(session: UserSession, convoID: String, scope: CoroutineScope): ConversationRoomsViewModel {
        val store = core(session).store
        return ConversationRoomsViewModel(convoID = convoID, source = { store.roomsFlow() }, scope = scope)
    }

    /**
     * The one Decisions instance per signed-in session (app shell, spec §1):
     * no home conversation, starts in `All`, feeds the Decisions list and the
     * tab badge. Created and started by the shell, stopped when the shell
     * leaves the composition on sign-out.
     */
    fun makeDecisionsViewModel(session: UserSession, scope: CoroutineScope): ItemsPanelViewModel =
        makeItemsPanelViewModel(session, convoID = null, scope = scope)

    /**
     * Settings → For you's "notices" switch: `GET`/`PATCH /settings` on the
     * session's API client, live-updated from the engine's settings frames.
     * One per settings screen showing.
     */
    /** Settings → New chats: the user's default model and effort (`GET`/`PUT /defaults`). */
    fun makeNewChatDefaultsStore(session: UserSession, scope: CoroutineScope): NewChatDefaultsStore {
        val c = core(session)
        return NewChatDefaultsStore(api = c.api, updates = { c.engine.defaultsUpdates() }, scope = scope)
    }

    fun makeNoticesSettingViewModel(session: UserSession, scope: CoroutineScope): NoticesSettingViewModel {
        val c = core(session)
        return NoticesSettingViewModel(api = c.api, updates = { c.engine.settingsUpdates() }, scope = scope)
    }

    /** Settings → Security's two-factor status: `GET /2fa` on the session's API client. */
    fun makeTwoFactorSettingViewModel(session: UserSession): TwoFactorSettingViewModel =
        TwoFactorSettingViewModel(api = core(session).api)

    /** Settings → Security's "Change password": `POST /password` on the session's API client. */
    fun makeChangePasswordViewModel(session: UserSession): ChangePasswordViewModel =
        ChangePasswordViewModel(api = core(session).api)

    /** Settings → Security's "Email address": `GET`/`PUT /account/email` on the session's API client. */
    fun makeAccountEmailViewModel(session: UserSession): AccountEmailViewModel =
        AccountEmailViewModel(api = core(session).api)

    /**
     * Settings → Archive's "Archive idle chats" choice: `GET`/`PATCH
     * /settings {auto_archive_days}`, live-updated like the notices switch.
     */
    fun makeAutoArchiveSettingViewModel(session: UserSession, scope: CoroutineScope): AutoArchiveSettingViewModel {
        val c = core(session)
        return AutoArchiveSettingViewModel(api = c.api, updates = { c.engine.settingsUpdates() }, scope = scope)
    }

    /**
     * Resolves a tapped `[#65](matron://item/65)` link to a local item id,
     * with one `refresh(All)` retry on a miss, expressed in the design
     * system's vocabulary so a link-hosting screen can hand it straight to
     * `TrackerItemLinkHost` (apple #208). Lives here
     * because this is the one layer that sees both the resolver and the
     * session's store + sync; mapping in each host instead is how the miss
     * path drifts between surfaces. `alertMessage` is null only for `Open`,
     * which the `when` has already taken.
     */
    suspend fun trackerItemLinkOutcome(num: Int, session: UserSession): TrackerItemLinkOutcome {
        val c = core(session)
        return when (val resolution = TrackerItemLinkResolver(c.store, c.itemsSync).resolve(num)) {
            is TrackerItemLinkResolver.Resolution.Open -> TrackerItemLinkOutcome.Open(resolution.itemID)
            else -> TrackerItemLinkOutcome.Explain(resolution.alertMessage(num) ?: "Item #$num couldn't be opened.")
        }
    }

    /**
     * "Go to #N" for a session: the local store first, then the journal's
     * `/lookup`, then whatever sync puts the target on this device. Lives
     * here for the same reason as [trackerItemLinkOutcome] — this is the one
     * layer that sees the store, the API and both syncs. [missionsSupported]
     * is the shell's live answer, read at open time.
     */
    /// The message search the search screen and find-in-chat query: the
    /// journal server first, this device's index when the server can't be
    /// reached. Works with no local index at all (the index failed to open).
    fun messageSearch(session: UserSession): SearchService =
        ServerFirstSearchService(remote = core(session).api, local = search)

    /// The Search tab's journal search: items, missions and memories. No
    /// projects, as this app has no project page to open one on.
    fun trackerSearch(session: UserSession): suspend (String) -> List<TrackerSearchHit> {
        val api = core(session).api
        return { query ->
            api.searchAll(query, setOf(TrackerSearchKind.ITEM, TrackerSearchKind.MISSION, TrackerSearchKind.MEMORY))
        }
    }

    /// What each tracker link in a message body points at, for the chip
    /// beside it (`TrackerLinkChips`). One per session: its cache is the
    /// session's.
    fun trackerLinkTitles(session: UserSession): TrackerLinkTitles {
        val c = core(session)
        return TrackerLinkTitles(
            journalBaseURL = session.homeserverURL,
            sessionUser = session.userID,
            lookup = { user, num -> c.api.lookup(user = user, num = num) },
        )
    }

    fun goToNumberResolver(session: UserSession, missionsSupported: () -> Boolean): GoToNumberResolver {
        val c = core(session)
        return GoToNumberResolver(
            localItem = { c.store.item(num = it) },
            localMission = { c.store.mission(num = it) },
            lookup = { c.api.lookup(user = session.userID, num = it) },
            resolveItem = { TrackerItemLinkResolver(c.store, c.itemsSync).resolve(it) },
            missionCached = { c.store.mission(id = it) != null },
            refreshMission = { c.missionsSync.refreshMission(it) },
            missionsSupported = missionsSupported,
        )
    }

    fun pushService(session: UserSession, generation: Long = pushGeneration): PushService =
        JournalPushService(
            api = core(session).api,
            // With this phone's key, so the journal can seal what each
            // notification says for this phone alone; none once signed out.
            pushKey = { pushKeyStore?.publicKeyForRegistration { pushGeneration == generation } },
            token = { FirebasePush.currentToken(context) },
        )

    /** Devices/pairing surface (Settings → Manage Devices). */
    fun devicesService(session: UserSession): DevicesProviding =
        core(session).let { JournalDevicesService(it.api, it.engine) }

    /**
     * Agent-chat consent surface: answering the cards inline in a chat, and the
     * Settings screen listing the parked requests.
     */
    fun agentChatService(session: UserSession): AgentChatProviding =
        JournalAgentChatService(core(session).api)

    /**
     * Agent-spawn consent surface: answering the card inline in a chat.
     * Unlike [agentChatService] there is no parked-list screen to back —
     * [JournalApi] implements [AgentSpawnAnswering] directly, so this is
     * just the session's existing API client.
     */
    fun agentSpawnService(session: UserSession): AgentSpawnAnswering = core(session).api

    /**
     * Answers a reply's busy-queue card from an item thread (Send now,
     * Cancel, Edit): the same `prompt_reply` a tap on the card in the
     * conversation sends.
     */
    fun queuedReplySender(session: UserSession): chat.matron.android.viewmodels.QueuedReplySending {
        val engine = core(session).engine
        return chat.matron.android.viewmodels.QueuedReplySending { convoID, targetSeq, choice ->
            engine.sendOp(chat.matron.android.journal.ClientOp.PromptReply(convoID, targetSeq, choice = choice, text = null))
        }
    }

    /** Answers person-to-person grant cards (mission shares, hand-overs). */
    fun grantService(session: UserSession): chat.matron.android.journal.GrantAnswering = core(session).api

    /** Answers an agent's invite-link ask from its card in a chat. */
    fun inviteAskService(session: UserSession): chat.matron.android.journal.InviteAskAnswering = core(session).api

    /** Settings → People: contacts and invite links. */
    fun contactsService(session: UserSession): chat.matron.android.journal.ContactsProviding = core(session).api

    /** Invite links waiting to be shown once, for the shell. Never stored. */
    fun revealedInviteLinks(session: UserSession): chat.matron.android.journal.RevealedInviteLinks =
        core(session).inviteLinks

    /** Stops a session the Coordinator let start, from its spawn card. */
    fun sessionStopper(session: UserSession): SessionStopping = OutboxSessionStopper(core(session).engine)

    /** Settings → Coordinator's consent-approval switch. */
    fun makeCoordinatorConsentSettingViewModel(
        session: UserSession,
        scope: CoroutineScope,
    ): CoordinatorConsentSettingViewModel = CoordinatorConsentSettingViewModel(api = core(session).api, scope = scope)

    /** Show-QR surface (Settings → Link a Device). */
    fun deviceLinkService(session: UserSession): DeviceLinking =
        JournalDeviceLinkService(core(session).api)

    /** New Chat surface: agent roster + recent-folders / start RPCs. */
    fun agentRPCService(session: UserSession): AgentRPCProviding = boxesService(session)

    /** Boxes → Usage history: `GET /usage/history`. */
    fun usageHistoryService(session: UserSession): UsageHistoryProviding =
        JournalUsageHistoryService(core(session).api)

    /** Boxes screen: New Chat's slice plus `GET /roster`. */
    fun boxesService(session: UserSession): BoxesProviding {
        val core = core(session)
        return JournalAgentRPCService(api = core.api, engine = core.engine)
    }

    /**
     * Placeholder conversation row so navigating to a just-started conversation
     * holds even when the `start` answer beats the convo's first journal frame.
     */
    suspend fun prepareConversation(session: UserSession, id: String) {
        core(session).engine.ensurePlaceholderConversation(id = id, title = "New chat")
    }

    /**
     * Per-room [TimelineService] factory, cached by `(userID, roomID)` so repeat
     * navigations reuse the same overlay state instead of rebuilding it.
     */
    fun timelineService(session: UserSession, roomID: String): TimelineService {
        val key = TimelineCacheKey(signIn = session.signInKey, roomID = roomID)
        timelineCache[key]?.let { return it }
        val core = core(session)
        val service = JournalTimelineService(
            convoID = roomID,
            store = core.store,
            engine = core.engine,
            api = core.api,
            session = session,
            search = search,
        )
        timelineCache[key] = service
        return service
    }

    /**
     * The parent conversation id of [convoID], or `null` for a top-level
     * conversation. Backs the nav router's read-only sub-chat vs full-chat
     * decision. Suspend on Android (the Room read is suspend) where iOS was
     * synchronous.
     */
    suspend fun parentConvoID(session: UserSession, convoID: String): String? =
        runCatching { core(session).store.parentConvoID(convoID) }.getOrNull()

    /**
     * Live parent linkage for the nav router: re-emits when the mirror learns
     * a child's `parent_convo_id` (convo_meta / snapshot upsert) so a subagent
     * chat opened before the field landed still switches to the read-only
     * sub-chat presentation.
     */
    fun parentConvoIDFlow(session: UserSession, convoID: String): kotlinx.coroutines.flow.Flow<String?> =
        core(session).store.parentConvoIDFlow(convoID)

    /**
     * Sign-out path. Ends every session's sync engine, wipes and closes its local
     * mirror, clears every per-session/per-room cache, wipes the search index, and
     * drops the persisted auth session. Runs as one sequenced teardown job — push
     * deregistration first (while the token is still valid), then `endSync()` to
     * stop the writer, then `wipe()` + `close()` — so the wipe can never race a
     * still-running sync write. The job closes over its own cores, so it's safe to
     * clear [cores] synchronously right after.
     */
    /**
     * Called on the main thread when the server has revoked the signed-in
     * device's token (signed out from another device). The host runs its
     * normal sign-out from here and shows the sign-in screen with a reason.
     * A revoke found while no host is listening (a background catch-up with
     * no activity up) is signed out for here and handed over as soon as a
     * host sets this — see [credentialsRevoked].
     */
    var onCredentialsRevoked: ((UserSession) -> Unit)? = null
        set(value) {
            field = value
            val pending = pendingRevokedSession ?: return
            if (value == null) return
            pendingRevokedSession = null
            value(pending)
        }

    /**
     * A revoke this object already signed out for because no host was
     * listening; delivered to [onCredentialsRevoked] once it is set, so the
     * sign-in screen still says why.
     */
    private var pendingRevokedSession: UserSession? = null

    /**
     * Forwards a revoke to [onCredentialsRevoked], only while the sign-in it
     * was found for is still live. A late report from a stack that has
     * already been torn down (the user signed out, or signed in again and got
     * a new stack) is dropped, so one revoke signs out at most once. With no
     * host listening, signs out right here (the wipe must not wait for a
     * screen that may never open) and keeps the session for the host's
     * notice. Main thread.
     */
    internal fun credentialsRevoked(session: UserSession) {
        // `hasFired` tells this sign-in's current stack from one a sign-out
        // already replaced: a fresh stack's monitor has not fired.
        val core = synchronized(this) { cores[session.signInKey] }
        if (core == null || !core.revocation.hasFired) return
        MatronDebug.breadcrumb("AppDependencies: the server revoked this device's token — signing out")
        onCredentialsRevoked?.let {
            it(session)
            return
        }
        signOut()
        pendingRevokedSession = session
    }

    @Synchronized
    fun signOut() {
        val oldCores = cores.values.toList()
        // A lock (or its warning) belongs to the sign-in that is going. Its
        // clients stop reporting first: teardown's own requests (push
        // deregistration) would otherwise answer 423 and put the old
        // account's lock back for the next sign-in.
        for (core in oldCores) {
            core.api.accountLock = null
            core.engine.accountLock = null
        }
        signingOut = true
        accountLock.cleared()
        signingOut = false
        accountLock.dismissWarning()
        val oldUserIDs = cores.values.map { it.userID }.distinct()
        // Disarm first: the teardown below still talks to the server with the
        // old token (push deregistration), and a revoked token's 401s must not
        // ask for a second sign-out.
        for (core in oldCores) core.revocation.cancel()
        // The next account must not be offered this one's conversations as
        // direct-share targets in the system share sheet.
        chat.matron.android.features.share.ShareShortcuts.clear(context)
        // These sign-ins are over: a late core() with one of them gets an
        // inert stack, never a live one on the old token.
        retiredSignIns += cores.keys
        refusedCores.clear()
        val oldMediaCaches = mediaCaches.values.toList()
        // Chain onto any previous teardown: overwriting the job would leave
        // awaitPendingTeardown() watching only the newest one while an older
        // wipe/close still runs (bugbot "Sign-out drops prior teardown job").
        val previous = teardownJob
        teardownJob = appScope.launch {
            previous?.join()
            for (core in oldCores) {
                // Stop the history sweep before anything else: joining (not
                // just cancelling) guarantees no in-flight indexBatch commits
                // after the search wipe below.
                core.backfillJob?.cancel()
                core.backfillJob?.join()
                core.mediaSweepJob?.cancel()
                core.mediaSweepJob?.join()
                // Stop the sweeper too, and WAIT for a pass already running:
                // one suspended in `search.removeAll` would otherwise resume
                // after the wipe below and stamp `maintenance_last_run` on an
                // empty `meta`. stop() also fences every later trigger, so a
                // Running transition during the seconds of push deregistration
                // below can't open a fresh pass against the doomed store.
                core.maintenance.stop()
                val pushResult = withTimeoutOrNull(5_000) { runCatching { core.api.unregisterPush() } }
                when {
                    pushResult == null ->
                        MatronDebug.breadcrumb("signOut: unregisterPush timed out after 5s")
                    pushResult.isFailure ->
                        MatronDebug.breadcrumb("signOut: unregisterPush failed: ${pushResult.exceptionOrNull()}")
                }
                // Stop the tracker sync BEFORE the engine: it awaits every
                // in-flight refresh/refetch/drain, so nothing can resume after
                // the wipe below and write the old account's items back.
                core.itemsSync.onInviteLink = null
                core.inviteLinks.clearAll()
                core.inviteLinks.scope.cancel()
                runCatching { core.itemsSync.stop() }
                    .onFailure { MatronDebug.breadcrumb("signOut: itemsSync.stop failed: $it") }
                runCatching { core.missionsSync.stop() }
                    .onFailure { MatronDebug.breadcrumb("signOut: missionsSync.stop failed: $it") }
                runCatching { core.memoriesSync.stop() }
                    .onFailure { MatronDebug.breadcrumb("signOut: memoriesSync.stop failed: $it") }
                runCatching { core.pinsSync.stop() }
                    .onFailure { MatronDebug.breadcrumb("signOut: pinsSync.stop failed: $it") }
                runCatching { core.engine.archive?.stop() }
                    .onFailure { MatronDebug.breadcrumb("signOut: archive.stop failed: $it") }
                runCatching { core.coordinatorSync.stop() }
                    .onFailure { MatronDebug.breadcrumb("signOut: coordinatorSync.stop failed: $it") }
                runCatching { core.notifySettings.stop() }
                    .onFailure { MatronDebug.breadcrumb("signOut: notifySettings.stop failed: $it") }
                core.engine.endSync()
                // Again now that the engine has stopped: an answer given
                // while it was winding down must not outlive the sign-out.
                core.engine.promptReplies.clear()
                runCatching { core.store.wipe() }
                    .onFailure { MatronDebug.breadcrumb("signOut: store.wipe failed: $it") }
                // wipe() keeps the item outbox for the same reason it keeps
                // the text outbox; sign-out clears the whole tracker cache.
                runCatching { core.store.wipeItems() }
                    .onFailure { MatronDebug.breadcrumb("signOut: store.wipeItems failed: $it") }
                // wipe() already cleared the mission tables; this is the
                // belt for a wipe() that threw partway.
                runCatching { core.store.wipeMissions() }
                    .onFailure { MatronDebug.breadcrumb("signOut: store.wipeMissions failed: $it") }
                // wipe() deliberately preserves the offline outbox (a
                // snapshot_required mirror wipe must not eat unsent messages);
                // sign-out must clear it so the next account can't inherit —
                // or send — the previous user's queued messages.
                runCatching { core.store.wipeOutbox() }
                    .onFailure { MatronDebug.breadcrumb("signOut: store.wipeOutbox failed: $it") }
                runCatching { core.db.close() }
                    .onFailure { MatronDebug.breadcrumb("signOut: db.close failed: $it") }
            }
            runCatching { search?.wipe() }
                .onFailure { MatronDebug.breadcrumb("signOut: search.wipe failed: $it") }
            // Close each live media cache first (a fetch still in flight must
            // not write back), then delete the whole root to catch folders an
            // earlier launch left.
            for (cache in oldMediaCaches) runCatching { cache.removeAll() }
            runCatching { withContext(Dispatchers.IO) { MediaDiskCache.removeAllOnDisk(mediaCacheRoot) } }
                .onFailure { MatronDebug.breadcrumb("signOut: media cache wipe failed: $it") }
            // The chooser's last-known capacity cache is per account (agent
            // device ids are only unique within a journal) and would otherwise
            // outlive the sign-out (apple #164).
            for (userID in oldUserIDs) KeyValueBoxCapacityCache.removeAll(userID, preferences)
            // The pin list and the Coordinator cache are per account too.
            for (userID in oldUserIDs) {
                PinsSync.clear(userID, preferences)
                CoordinatorSetting.clear(userID, preferences)
            }
        }
        // Prompt answers still waiting belong to the account too.
        for (core in oldCores) core.engine.promptReplies.clear()
        // Unsent replies belong to the account: their text and staged files go.
        unsentReplies.wipeAll()
        // So do attachments still waiting to be sent.
        runCatching { mediaOutboxFiles.removeAll() }
        // The key belongs to the session: the next one registers a new key,
        // and the last account's notifications leave the shade.
        runCatching { pushNotifier.endSession { pushGeneration += 1 } }
            .onFailure { pushGeneration += 1 }
        pushKeyStore?.delete()
        chat.matron.android.push.PushTaps.clear()
        pushRegistrationState.value = null
        preferences.remove(PUSH_REGISTRATION_KEY)
        cores.clear()
        mediaServices.clear()
        mediaCaches.clear()
        timelineCache = LRUCache(timelineCacheLimit)
        runCatching { auth.clearSession() }
    }

    private var teardownJob: Job? = null

    /**
     * Blocks until any pending sign-out teardown finishes. The sign-in path calls
     * this before publishing the new session so no new journal core races the old
     * one's endSync/wipe.
     */
    suspend fun awaitPendingTeardown() {
        while (true) {
            val job = teardownJob ?: return
            job.join()
            // A signOut() that ran while we were joining chained a newer job onto
            // the field; loop so this caller waits for that one too. The field is
            // deliberately never cleared here — nulling it after the join could
            // drop a just-chained teardown, letting a later sign-in skip its wipe
            // (bugbot "Teardown await drops newer job").
            if (teardownJob === job) return
        }
    }

    /**
     * Removes every on-disk journal mirror plus the shared search index. Fresh
     * interactive sign-in calls this (after [awaitPendingTeardown], before the
     * first core opens): if the process died between `signOut()`'s synchronous
     * `clearSession()` and its background wipe, the previous user's mirror and
     * index survive on disk (bugbot "Sign-out leaves local mirror"). A fresh
     * login resyncs from a server snapshot, so the clean slate costs nothing.
     * Session restore must NOT call this — a restored session keeps its mirror.
     */
    suspend fun wipeLocalDataForFreshLogin() {
        // Never a file a live stack holds open: deleting it under an open
        // connection breaks that stack's next query ("disk I/O error").
        val held = synchronized(this) { cores.values.mapNotNull { it.dbFile?.name } }.toSet()
        withContext(Dispatchers.IO) {
            journalDirectory.listFiles()?.forEach { file ->
                if (isHeldStoreFile(file.name, held)) {
                    MatronDebug.breadcrumb("freshLogin: kept ${file.name}, a live stack has it open")
                    return@forEach
                }
                if (!file.deleteRecursively()) {
                    MatronDebug.breadcrumb("freshLogin: could not delete ${file.name}")
                }
            }
        }
        runCatching { search?.wipe() }
            .onFailure { MatronDebug.breadcrumb("freshLogin: search.wipe failed: $it") }
        // Cached media too: a sign-out whose teardown never finished (the
        // process died first) would otherwise leave the previous account's
        // images and files on disk.
        runCatching { withContext(Dispatchers.IO) { MediaDiskCache.removeAllOnDisk(mediaCacheRoot) } }
            .onFailure { MatronDebug.breadcrumb("freshLogin: media cache wipe failed: $it") }
    }

    // MARK: - Test seams (mirror AppDependenciesTests.swift)

    /** Number of entries currently held by the timeline cache. */
    val timelineCacheCount: Int get() = timelineCache.count

    /** Whether the timeline cache currently holds an entry for `(session, roomID)`. */
    fun timelineCacheContains(session: UserSession, roomID: String): Boolean =
        timelineCache.contains(TimelineCacheKey(signIn = session.signInKey, roomID = roomID))

    /** Whether [session] has a live journal stack (never builds one). */
    @Synchronized
    fun hasLiveCore(session: UserSession): Boolean = cores.containsKey(session.signInKey)

    /**
     * Reports this session's handshake as refused, exactly as the sync
     * engine does when the server rejects the device's token.
     */
    fun simulateConnectionAuthRejected(session: UserSession) {
        core(session).revocation.handle(CredentialSignal.Rejected)
    }

    /** Reports a REST answer for this session, exactly as its API client does. */
    fun simulateRESTResponse(status: Int, session: UserSession) {
        core(session).revocation.noteResponse(status)
    }

    companion object {
        /** Where the last push registration stood ([PushRegistration.stored]). */
        const val PUSH_REGISTRATION_KEY = "matron.push.registration"

        /**
         * Whether [name] is one of the files of a database in [held]: the
         * database itself or one of its side files (`-wal`, `-shm`,
         * `-journal`).
         */
        internal fun isHeldStoreFile(name: String, held: Set<String>): Boolean =
            name in held || LegacyStoreFileMove.sideSuffixes.any { name.endsWith(it) && name.removeSuffix(it) in held }

        /** How many distinct rooms the timeline cache holds before LRU eviction. */
        const val timelineCacheLimit = 16
    }

    /** Tells the sync engines when the device's network comes back or changes. */
    private val networkMonitor = NetworkMonitor(context) { changed -> networkBecameAvailable(changed) }

    // Last, once everything above exists: the system reports the current
    // network from another thread as soon as the monitor is registered.
    init {
        runCatching { networkMonitor.start() }
            .onFailure { MatronDebug.breadcrumb("network monitor unavailable: ${it.javaClass.simpleName}") }
    }
}
