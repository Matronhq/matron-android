package chat.matron.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.statusBars
import chat.matron.android.designsystem.AccountLockedBanner
import chat.matron.android.designsystem.AccountLockedScreen
import chat.matron.android.designsystem.AccountWarningBanner
import chat.matron.android.viewmodels.AccountUnlockModel
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SupervisorAccount
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.navigation
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import chat.matron.android.designsystem.AppLockShield
import chat.matron.android.designsystem.BlockedLinkHost
import chat.matron.android.designsystem.LocalAppLockActive
import chat.matron.android.designsystem.LocalTrackerLinkTitles
import chat.matron.android.designsystem.MatronAppearance
import chat.matron.android.designsystem.MatronTheme
import chat.matron.android.designsystem.StorageSettingsRows
import chat.matron.android.designsystem.TrackerItemLinkHost
import chat.matron.android.designsystem.TrackerItemLinkOutcome
import chat.matron.android.designsystem.SyncBannerState
import chat.matron.android.designsystem.needsYouBadgeText
import chat.matron.android.designsystem.syncBannerStateFrom
import chat.matron.android.designsystem.tabRootSwipe
import chat.matron.android.features.coordinator.CoordinatorChooserSheet
import chat.matron.android.features.coordinator.CoordinatorRoot
import chat.matron.android.features.coordinator.CoordinatorSetupView
import chat.matron.android.features.coordinator.RoutineEditorScreen
import chat.matron.android.features.coordinator.RoutinesScreen
import chat.matron.android.features.coordinator.coordinatorRoot
import chat.matron.android.features.decisions.DecisionsScreen
import chat.matron.android.features.missions.MissionDetailScreen
import chat.matron.android.features.missions.MissionOpenConversationOutcome
import chat.matron.android.features.memories.MemoriesScreen
import chat.matron.android.features.memories.MemoryEditorScreen
import chat.matron.android.features.missions.MissionsScreen
import chat.matron.android.features.projects.ProjectsScreen
import chat.matron.android.features.projects.TimelineListScreen
import chat.matron.android.designsystem.TimelineListCopy
import chat.matron.android.features.projects.ProjectScreen
import chat.matron.android.features.projects.ProjectSectionScreen
import chat.matron.android.designsystem.ProjectSection
import chat.matron.android.designsystem.ChatMissionLine
import chat.matron.android.models.ProjectFileSource
import chat.matron.android.models.Project
import chat.matron.android.features.missions.missionOpenConversationOutcome
import chat.matron.android.features.chat.ChatScreen
import chat.matron.android.features.chat.ChatVMCache
import chat.matron.android.features.chat.SubChatView
import chat.matron.android.features.boxes.BoxSessionsScreen
import chat.matron.android.features.boxes.BoxesScreen
import chat.matron.android.features.boxes.UsageHistoryScreen
import chat.matron.android.features.chatlist.ChatListScreen
import chat.matron.android.features.chatlist.NewChatSheet
import chat.matron.android.features.chatlist.currentSummary
import chat.matron.android.features.items.ItemDetailScreen
import chat.matron.android.features.share.ShareShortcuts
import chat.matron.android.features.items.ItemsScreen
import chat.matron.android.viewmodels.ItemReadMemory
import chat.matron.android.features.onboarding.SignInScreen
import chat.matron.android.features.search.SearchScreen
import chat.matron.android.features.settings.DeviceLinkScreen
import chat.matron.android.features.settings.CoordinatorSettingRowModel
import chat.matron.android.features.settings.DeviceSettingsScreen
import chat.matron.android.features.settings.AgentChatScreen
import chat.matron.android.features.settings.DevicesScreen
import chat.matron.android.features.settings.ApprovalKeysRoute
import chat.matron.android.designsystem.ApprovalConfirmHost
import chat.matron.android.features.settings.NotificationSettingsScreen
import chat.matron.android.features.settings.PinnedChatsScreen
import chat.matron.android.features.chat.ConversationRoomsHost
import chat.matron.android.features.chatlist.ArchivedChatsScreen
import chat.matron.android.chat.ChatSummary
import chat.matron.android.features.pins.ChatPinMenu
import chat.matron.android.features.pins.PinDialogsHost
import chat.matron.android.features.pins.PinsController
import chat.matron.android.features.pins.chatPinMenu
import chat.matron.android.journal.TrackerSearchKind
import chat.matron.android.journal.NumberKind
import chat.matron.android.journal.RelayApi
import chat.matron.android.journal.StoreDiagnostics
import chat.matron.android.models.LaunchTimeline
import chat.matron.android.models.MatronDebug
import chat.matron.android.sync.OutboxCatchUpWorker
import chat.matron.android.models.SyncConnectionState
import chat.matron.android.models.UserSession
import chat.matron.android.models.isSameSignIn
import chat.matron.android.platform.AndroidBiometricAuthenticator
import chat.matron.android.viewmodels.AppLockController
import chat.matron.android.viewmodels.VoiceRecorderHandoff
import chat.matron.android.journal.DeviceDTO
import chat.matron.android.viewmodels.BoxesViewModel
import chat.matron.android.viewmodels.UsageHistoryViewModel
import chat.matron.android.viewmodels.KeyValueBoxCapacityCache
import chat.matron.android.viewmodels.ChatListViewModel
import chat.matron.android.viewmodels.GoToNumberResolver
import chat.matron.android.viewmodels.GoToTarget
import chat.matron.android.viewmodels.NumberHit
import chat.matron.android.viewmodels.LinkSignInViewModel
import chat.matron.android.viewmodels.MediaBrowserViewModel
import okhttp3.HttpUrl.Companion.toHttpUrl
import chat.matron.android.viewmodels.RendezvousSignInViewModel
import chat.matron.android.viewmodels.SearchViewModel
import chat.matron.android.viewmodels.SignInViewModel
import chat.matron.android.platform.BrowserHandoff
import chat.matron.android.platform.TrackerLinkUriHandler
import chat.matron.android.platform.incomingViewLink
import chat.matron.android.platform.isContactInviteLink
import chat.matron.android.features.people.InviteLinkDialog
import chat.matron.android.features.people.PeopleScreen
import chat.matron.android.viewmodels.PeopleViewModel
import chat.matron.android.platform.launchLink
import chat.matron.android.viewmodels.TrackerLinkRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Single-activity Compose host. Ports App/MatronApp.swift: bootstrap the persisted
 * session, switch signed-out → [SignInScreen] vs signed-in → the tabbed shell
 * (`SignedInApp`, apple's `AppShellView`) over the [NavHost]. A tapped
 * notification ([chat.matron.android.push.PushTaps]) opens its chat or item
 * once the shell is up, and the shell asks for the notification permission
 * and registers for push ([PushRegistrationEffect]), as iOS's push `.task` does.
 *
 * Extends [FragmentActivity] rather than `ComponentActivity` purely so
 * `BiometricPrompt` has a host for its internal fragment; `FragmentActivity` IS a
 * `ComponentActivity`, so `enableEdgeToEdge`/`setContent` are unaffected.
 */
class MainActivity : FragmentActivity() {

    /**
     * App lock, activity-scoped because its authenticator needs a
     * [FragmentActivity]. That scoping also gives the iOS "always lock on cold
     * launch" rule for free: a recreated activity builds a fresh controller,
     * which re-locks. Erring towards locking is the right direction for a lock.
     */
    private lateinit var appLock: AppLockController

    /// A shareable tracker link the system routed here (an App Link), until
    /// the signed-in shell takes it.
    private val incomingLinks = MutableStateFlow<String?>(null)

    private companion object {
        const val PENDING_LINK_KEY = "matron.pending-tracker-link"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A tapped notification that started the activity. Not again on a
        // recreation, which hands the same intent back.
        // After process death the tap still waiting comes back from the
        // saved state instead.
        if (savedInstanceState == null) chat.matron.android.push.PushTaps.record(intent)
        else chat.matron.android.push.PushTaps.restore(savedInstanceState)
        incomingLinks.value = launchLink(
            restored = savedInstanceState != null,
            saved = savedInstanceState?.getString(PENDING_LINK_KEY),
            action = intent?.action,
            data = intent?.dataString,
        )
        // Android 15 (targetSdk 35) enforces edge-to-edge, which disables the
        // manifest's adjustResize; opting in on every version keeps inset
        // behaviour uniform so screens can rely on imePadding() for the IME.
        enableEdgeToEdge()
        val deps = (application as MatronApplication).dependencies
        appLock = AppLockController(
            auth = AndroidBiometricAuthenticator(this),
            store = deps.preferences,
        )
        // Approval keys sign behind a biometric prompt, which needs this
        // activity; the app lock is told when it ends.
        chat.matron.android.platform.BiometricPromptHost.attach(this) { showing -> appLock.noteSystemPrompt(showing) }
        setContent {
            // Read lazily by dispose handlers that must tell the lock shield's
            // teardown from the user's (see LocalAppLockActive).
            CompositionLocalProvider(LocalAppLockActive provides { appLock.isLocked.value }) {
                MatronApp(deps, appLock, incomingLinks)
            }
        }
    }

    // Activity start/stop rather than ProcessLifecycleOwner: this is a
    // single-activity app, so the two coincide, and ON_START/ON_STOP need no
    // extra dependency. The controller's own guards absorb the churn from the
    // credential prompt, which runs in a system activity that stops ours.
    // A link still waiting for sign-in or unlock outlives a recreated
    // activity (process death, a configuration change the activity does
    // not handle itself).
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        incomingLinks.value?.let { outState.putString(PENDING_LINK_KEY, it) }
        chat.matron.android.push.PushTaps.save(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        incomingViewLink(intent.action, intent.dataString)?.let { incomingLinks.value = it }
        chat.matron.android.push.PushTaps.record(intent)
    }

    override fun onStart() {
        super.onStart()
        chat.matron.android.sync.MainAppVisibility.noteStarted()
        appLock.noteForegrounded()
        (application as MatronApplication).dependencies.appCameToForeground()
    }

    override fun onDestroy() {
        chat.matron.android.platform.BiometricPromptHost.detach(this)
        super.onDestroy()
    }

    override fun onStop() {
        super.onStop()
        chat.matron.android.sync.MainAppVisibility.noteStopped()
        appLock.noteBackgrounded()
    }
}

@Composable
private fun MatronApp(deps: AppDependencies, appLock: AppLockController, incomingLinks: MutableStateFlow<String?>) {
    val context = deps.context
    val prefs = remember { context.getSharedPreferences("matron-kv", android.content.Context.MODE_PRIVATE) }
    var appearance by remember {
        mutableStateOf(MatronAppearance.fromStored(prefs.getString(MatronAppearance.STORAGE_KEY, null)))
    }
    val scope = rememberCoroutineScope()
    val isLocked by appLock.isLocked.collectAsStateWithLifecycle()

    MatronTheme(appearance = appearance) {
        Surface(modifier = Modifier.fillMaxSize()) {
            var bootstrapped by remember { mutableStateOf(false) }
            var session by remember { mutableStateOf<UserSession?>(null) }
            // The sign-in the server revoked, while the sign-in screen it led
            // to is up: that screen says why. Saved with the activity, as the
            // saved session is already gone: a recreated activity must still
            // say why and keep the account filled in.
            var revokedSession by rememberSaveable(stateSaver = RevokedSessionSaver) {
                mutableStateOf<UserSession?>(null)
            }

            // The server revoked this device's token (signed out from another
            // device): the same sign-out as the Settings button, then the
            // sign-in screen with the reason. Unlike the user's own sign-out
            // this does not wait for the app lock: the session is already gone
            // on the server, and what the wipe removes is exactly what the
            // lock was guarding. A revoke for any other sign-in is ignored.
            val onRevoked: (UserSession) -> Unit = remember {
                { revoked ->
                    if (revokeSignsOut(current = session, revoked = revoked)) {
                        revokedSession = revoked
                        OutboxCatchUpWorker.cancel(context)
                        deps.signOut()
                        appLock.resetForSignOut()
                        session = null
                    }
                }
            }
            DisposableEffect(Unit) {
                onDispose { if (deps.onCredentialsRevoked === onRevoked) deps.onCredentialsRevoked = null }
            }

            LaunchedEffect(Unit) {
                // Before any session is published: a restored session whose
                // device was signed out elsewhere is refused on its first
                // connect.
                deps.onCredentialsRevoked = onRevoked
                val restored = runCatching { deps.auth.restoreSession() }
                    .onFailure { MatronDebug.breadcrumb("restoreSession threw — starting signed out: $it") }
                    .getOrNull()
                // Never publish a sign-in a revoke has just signed out.
                session = publishableRestoredSession(restored, revokedSession)
                // The notice belongs to the sign-in screen it led to: once a
                // session is up again (a sign-in that finished while the
                // activity was being recreated), it is over.
                if (session != null) revokedSession = null
                bootstrapped = true
            }

            // The shield REPLACES the app rather than covering it. Sheets and
            // dialogs render in their own platform windows, so an overlay drawn
            // "on top" would leave an open one visible; not composing content at
            // all leaves nothing to escape through, and a cold launch that
            // starts locked never shows a frame of content. See AppLockShield.
            if (isLocked) {
                val authenticating by appLock.isAuthenticating.collectAsStateWithLifecycle()
                val error by appLock.authError.collectAsStateWithLifecycle()
                AppLockShield(
                    isAuthenticating = authenticating,
                    errorMessage = error,
                    onUnlock = { scope.launch { appLock.unlock() } },
                )
                return@Surface
            }

            when {
                !bootstrapped -> LoadingScreen()
                session == null -> {
                    val vm = remember(revokedSession) {
                        SignInViewModel(
                            auth = deps.auth,
                            deviceDisplayName = "Matron Android",
                            signedOutRemotely = revokedSession,
                        )
                    }
                    val linkVm = remember {
                        LinkSignInViewModel(
                            auth = deps.auth,
                            deviceDisplayName = "Matron Android",
                            scope = scope,
                            haptics = deps.haptics,
                        )
                    }
                    val rendezvousVm = remember {
                        RendezvousSignInViewModel(
                            relay = RelayApi(client = deps.sharedClient),
                            link = linkVm,
                            scope = scope,
                            haptics = deps.haptics,
                        )
                    }
                    SignInScreen(
                        viewModel = vm,
                        linkViewModel = linkVm,
                        rendezvousViewModel = rendezvousVm,
                        onSignedIn = { s ->
                            // Gate on any in-flight sign-out teardown before publishing
                            // the new session (mirrors iOS awaitPendingTeardown), then
                            // clear any mirror files a crashed teardown left behind —
                            // a fresh login resyncs from a server snapshot anyway.
                            scope.launch {
                                deps.awaitPendingTeardown()
                                deps.wipeLocalDataForFreshLogin()
                                // Signing in interactively IS an authentication;
                                // the new session must not open behind a shield.
                                appLock.noteSignedIn()
                                revokedSession = null
                                session = s
                            }
                        },
                    )
                }
                // Links in message and item text that are not web or email
                // links are never opened; this shows the prompt that says so.
                // Inside the theme and below the lock check, so a lock
                // removes an open prompt along with everything else.
                else -> BlockedLinkHost {
                    val current = session!!
                    // Refused while locked: signing out clears the lock, so it
                    // must not be reachable from behind the shield. Unreachable
                    // in practice (the menu isn't composed while locked) — the
                    // guard belongs with the lock state regardless.
                    val signOut: () -> Unit = {
                        appLock.signOutIfUnlocked {
                            OutboxCatchUpWorker.cancel(context)
                            deps.signOut()
                            // Per-account state, cleared like the rest: the next
                            // account starts opted out.
                            appLock.resetForSignOut()
                            // The user's own sign-out: no "signed out from
                            // another device" notice.
                            revokedSession = null
                            session = null
                        }
                        Unit
                    }
                    val accountLock by deps.accountLock.state.collectAsStateWithLifecycle()
                    val accountWarning by deps.accountLock.warning.collectAsStateWithLifecycle()
                    // "This account is locked" (or a warning left by an unlock)
                    // across the top; the app below it, its top bar clear of it.
                    val lockBanner = accountLock.isLocked && !accountLock.canUnlock
                    // The lock froze this device: the locked screen, with
                    // Unlock, replaces the app (as the app lock's shield
                    // does), so nothing under it, a sheet, a dialog or the
                    // keyboard, stays reachable.
                    // The approval confirm sheet, over every screen of the app,
                    // the locked screen included (it signs the unlock).
                    ApprovalConfirmHost(remember(current.userID) { deps.approvalCenter(current) }) {
                        if (accountLock.canUnlock) {
                            // A confirm sheet already up (a step-up tap) is
                            // answered no: the account is locked, it would only
                            // be refused, and it must not hide Unlock.
                            val approvalsNow = remember(current.userID) { deps.approvalCenter(current) }
                            LaunchedEffect(Unit) { approvalsNow.cancel() }
                            val unlock = remember(current.userID) { deps.makeAccountUnlockModel(current) }
                            val phase by unlock.phase.collectAsStateWithLifecycle()
                            AccountLockedScreen(
                                since = accountLock.lock?.since,
                                method = remember(current.userID) { deps.approvalCenter(current) }.method ?: "fingerprint",
                                isUnlocking = phase == AccountUnlockModel.Phase.Unlocking,
                                error = (phase as? AccountUnlockModel.Phase.Failed)?.message,
                                onUnlock = { scope.launch { unlock.unlock() } },
                                onSignOut = signOut,
                            )
                        } else Column(modifier = Modifier.fillMaxSize()) {
                            if (lockBanner) AccountLockedBanner()
                            accountWarning?.let {
                                AccountWarningBanner(it, onDismiss = deps.accountLock::dismissWarning, clearStatusBar = !lockBanner)
                            }
                            val topTaken = lockBanner || accountWarning != null
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .then(if (topTaken) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier),
                            ) {
                                SignedInApp(
                                    deps = deps,
                                    session = current,
                                    incomingLinks = incomingLinks,
                                    appearance = appearance,
                                    appLock = appLock,
                                    onAppearanceChange = { next ->
                                        appearance = next
                                        prefs.edit().putString(MatronAppearance.STORAGE_KEY, next.rawValue).apply()
                                    },
                                    onSignOut = signOut,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/// Whether a revoke found for [revoked] signs the app out, given the session
/// on screen. The same sign-in, not just the same account: a late revoke for
/// the sign-in before this one must not sign this one out. With no session
/// published yet (a revoke found while the launch is still restoring) it
/// does.
fun revokeSignsOut(current: UserSession?, revoked: UserSession): Boolean =
    current == null || current.isSameSignIn(revoked)

/// Keeps the revoked sign-in across activity recreation, without its token:
/// the screen needs only the account, journal and device.
val RevokedSessionSaver: Saver<UserSession?, Any> = Saver(
    save = { session -> session?.let { arrayListOf(it.userID, it.deviceID, it.homeserverURL) } ?: arrayListOf<String>() },
    restore = { saved ->
        @Suppress("UNCHECKED_CAST")
        (saved as? List<String>)?.takeIf { it.size == 3 }?.let {
            UserSession(userID = it[0], deviceID = it[1], homeserverURL = it[2], accessToken = "")
        }
    },
)

/// The restored session to publish at launch: never one a revoke has just
/// signed out.
fun publishableRestoredSession(restored: UserSession?, revoked: UserSession?): UserSession? =
    restored?.takeUnless { revoked != null && it.isSameSignIn(revoked) }

/**
 * Builds the "open a spawned session's room" callback the agent-spawn card
 * and its `SpawnOutcomeRow` deep-link into (`TimelineItemView.onOpenSpawnedRoom`,
 * threaded through `ChatScreen`/`SubChatView` as `onOpenConversation`).
 *
 * Copies the exact [NewChatSheet] / `NewChatViewModel` precedent for a
 * freshly-started conversation: [prepareConversation] (ensures the
 * placeholder convo row) THEN [navigate] — in that order, so a `chat/$roomId`
 * navigation that lands before the room's first journal frame still has a
 * row to render against, rather than racing the journal's own snapshot.
 *
 * A plain top-level function — not a `@Composable` — so the ordering is unit
 * -testable without Compose: pass a test scope and fakes for the two
 * effects.
 */
fun openConversationCallback(
    scope: CoroutineScope,
    prepareConversation: suspend (roomId: String) -> Unit,
    navigate: (roomId: String) -> Unit,
): (roomId: String) -> Unit = { roomId ->
    scope.launch {
        prepareConversation(roomId)
        navigate(roomId)
    }
}

/**
 * Settings › Storage's model (apple #212): store sizes and counts from the
 * composition root, "This launch" from the persisted launch record (the one
 * describing the launch the user is in — it is written on every mark, not
 * at exit), and the last maintenance pass as a relative time.
 */
private suspend fun storageSettingsModel(deps: AppDependencies, session: UserSession): StorageSettingsRows.Model {
    val sizes = deps.storeSizes(session)
    val launch = LaunchTimeline.currentLaunch(deps.preferences) ?: LaunchTimeline.shared.record
    return StorageSettingsRows.Model(
        journalBytes = sizes.journalBytes,
        searchBytes = sizes.searchBytes,
        events = sizes.eventCount,
        conversations = sizes.conversationCount,
        launchText = LaunchTimeline.summary(launch),
        maintenanceText = StoreDiagnostics.lastMaintenanceText(sizes.lastMaintenance, System.currentTimeMillis()),
    )
}

/// Whether item [itemID]'s detail is already the top destination of the tab
/// whose routes start with [prefix] — in which case a push must no-op, the
/// same rule the chat opens follow (`AppShellNavigation.pushChat`). An inline
/// card's tap navigates at once, so a double tap would otherwise push two
/// identical details and Back would land on the same item again (Bugbot on
/// #78). Pure over the current entry's route pattern and its `itemID`
/// argument so the rule is unit-testable without a NavController.
fun itemIsAlreadyOnTop(currentRoute: String?, currentItemID: String?, prefix: String, itemID: String): Boolean =
    currentRoute == "${prefix}item/{itemID}" && currentItemID == itemID

/// The conversation an item detail page pushed over [previousRoute] is shown
/// INSIDE: the chat beneath it, or the chat whose tasks page is beneath it
/// (both carry it as their `convoID` argument, [previousConvoID]); the
/// Coordinator tab's root chat carries no argument and is
/// [coordinatorConvoID]. Anything else beneath — a mission page, another
/// item, a tab root list — is `null`. The item's context block hides the
/// owner row that would only point back at this conversation.
fun itemDetailHostConvoID(previousRoute: String?, previousConvoID: String?, coordinatorConvoID: String?): String? = when {
    previousRoute == null -> null
    previousRoute == AppTab.COORDINATOR.rootRoute -> coordinatorConvoID
    previousRoute.endsWith("chat/{convoID}") || previousRoute.endsWith("items/{convoID}") -> previousConvoID
    else -> null
}

/// The mission whose page an item detail was pushed over ([previousRoute],
/// its `missionID` argument [previousMissionID]) on any tab, else `null`.
/// The item's mission row then POPS back to that page instead of stacking a
/// second copy of it (Bugbot) — the item-side twin of the mission page's
/// own same-room pop rule.
fun itemDetailHostMissionID(previousRoute: String?, previousMissionID: String?): String? =
    if (previousRoute?.endsWith("mission/{missionID}") == true) previousMissionID else null

/// Push item [itemID]'s detail on the tab whose routes start with [prefix],
/// unless it is already on top (see [itemIsAlreadyOnTop]).
private fun NavHostController.pushItem(prefix: String, itemID: String) {
    val entry = currentBackStackEntry
    if (itemIsAlreadyOnTop(entry?.destination?.route, entry?.arguments?.getString("itemID"), prefix, itemID)) return
    navigate("${prefix}item/$itemID")
}

/// The tab-root routes: the only destinations where the bottom bar shows
/// (spec §3 — hidden inside a pushed chat and inside item detail).
private val tabRootRoutes: Set<String> = AppTab.entries.map { it.rootRoute }.toSet()

/// Which tab a destination belongs to, from its graph hierarchy.
private fun NavDestination.appTab(): AppTab =
    AppTab.entries.firstOrNull { tab -> hierarchy.any { it.route == tab.route } } ?: AppTab.CONVERSATIONS

/// [AppShellNavigation.Host] over the `NavController`: the idiomatic
/// per-tab back stacks (`saveState` / `restoreState` on the tab switch),
/// a chat REPLACE as pop-to-list-then-push, and plain pushes elsewhere.
private class NavControllerShellHost(private val nav: NavHostController) : AppShellNavigation.Host {
    override fun switchTab(tab: AppTab) {
        nav.navigate(tab.route) {
            popUpTo(nav.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    override fun replaceChats(roomID: String) {
        nav.navigate("chat/$roomID") {
            popUpTo(AppTab.CONVERSATIONS.rootRoute) { inclusive = false }
            launchSingleTop = true
        }
    }

    override fun pushChat(tab: AppTab, roomID: String) {
        nav.navigate("${tab.routePrefix}chat/$roomID")
    }

    override fun replaceTopChat(tab: AppTab, current: String, sibling: String) {
        nav.navigate("${tab.routePrefix}chat/$sibling") {
            popUpTo("${tab.routePrefix}chat/$current") { inclusive = true }
        }
    }

    override fun pushDecision(itemID: String) {
        nav.pushItem(AppTab.DECISIONS.routePrefix, itemID)
    }

    override fun pushMission(tab: AppTab, missionID: String) {
        nav.navigate("${tab.routePrefix}mission/$missionID")
    }

    override fun replaceMissions(missionID: String) {
        nav.navigate("${AppTab.MISSIONS.routePrefix}mission/$missionID") {
            popUpTo(AppTab.MISSIONS.rootRoute) { inclusive = false }
            launchSingleTop = true
        }
    }

    override fun pushMissionItem(itemID: String) {
        nav.pushItem(AppTab.MISSIONS.routePrefix, itemID)
    }

    override fun pushItem(tab: AppTab, itemID: String) {
        nav.pushItem(tab.routePrefix, itemID)
    }

    override fun pushMemories() {
        nav.navigate("${AppTab.MISSIONS.routePrefix}${AppShellNavigation.MEMORIES_ROUTE}")
    }

    override fun pushMissionsList() {
        nav.navigate("${AppTab.MISSIONS.routePrefix}${AppShellNavigation.MISSIONS_LIST_ROUTE}")
    }

    override fun pushOnMissions(pathValue: String) {
        nav.navigate("${AppTab.MISSIONS.routePrefix}$pathValue")
    }

    override fun replaceMissionsWith(pathValue: String) {
        nav.navigate("${AppTab.MISSIONS.routePrefix}$pathValue") {
            popUpTo(AppTab.MISSIONS.rootRoute) { inclusive = false }
            launchSingleTop = true
        }
    }

    override fun pushMemory(name: String?) {
        nav.navigate("${AppTab.MISSIONS.routePrefix}${AppShellNavigation.memoryRoute(name)}")
    }

    /// A tab that is saved away (another tab showing) is not on the
    /// controller's back stack, so `popBackStack` cannot reach it; dropping
    /// its saved state instead makes the next `restoreState` start at the
    /// graph's root — which is what Clear/Change from Settings need, or the
    /// old sub-chat / item would come back with the tab (Bugbot, #76).
    override fun popToRoot(tab: AppTab) {
        if (nav.currentDestination?.appTab() == tab) {
            nav.popBackStack(tab.rootRoute, inclusive = false)
        } else {
            runCatching { nav.clearBackStack(tab.route) }
        }
    }

    /// The Conversations stack may be saved away (another tab showing):
    /// restore it first, then pop; the rule that asked for this switches
    /// to the Coordinator tab right after.
    override fun pushApprovalKeys(tab: AppTab) {
        nav.navigate("${tab.routePrefix}${AppShellNavigation.APPROVAL_KEYS_ROUTE}?setUp=true")
    }

    override fun popChats(count: Int) {
        if (nav.currentDestination?.appTab() != AppTab.CONVERSATIONS) switchTab(AppTab.CONVERSATIONS)
        repeat(count) { nav.popBackStack() }
    }
}

/// The signed-in shell (app shell, spec §3): a Material3 `NavigationBar`
/// over the Conversations graph (the pre-existing chat list + every
/// deep-link path) and the Decisions graph. Owns the per-session Decisions
/// view model — one `ItemsPanelViewModel(convoID = null)` started here,
/// stopped when the shell leaves the composition on sign-out — so the tab
/// badge is live app-wide. Ported from matron-apple's `AppShellView`.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SignedInApp(
    deps: AppDependencies,
    session: UserSession,
    incomingLinks: MutableStateFlow<String?>,
    appearance: MatronAppearance,
    appLock: AppLockController,
    onAppearanceChange: (MatronAppearance) -> Unit,
    onSignOut: () -> Unit,
) {
    val nav = rememberNavController()
    val sessionScope = rememberCoroutineScope()
    val shell = remember(session.userID, nav) { AppShellNavigation(NavControllerShellHost(nav)) }
    val vmCache = remember(session.userID) { ChatVMCache(deps, session, sessionScope) }
    // The lock shield resets this navigation stack. A voice note that was
    // still recording when the lock engaged is parked, not cancelled — land
    // back in its room so the composer reclaims it (see VoiceRecorderHandoff).
    LaunchedEffect(Unit) {
        VoiceRecorderHandoff.parkedRoomID()?.let { nav.navigate("chat/$it") }
    }
    val chatListVM = remember(session.userID) { ChatListViewModel(deps.chatService(session), sessionScope) }
    val decisionsVM = remember(session.userID) { deps.makeDecisionsViewModel(session, sessionScope) }
    // The Missions list VM (apple #209): the tab, its badge and the shell's
    // support gate read it while any tab shows.
    val missionsVM = remember(session.userID) { deps.makeMissionsListViewModel(session, sessionScope) }
    // The Projects timeline (the Missions tab's root): session-long, so the
    // picked week survives a tab switch. It reads when the tab first shows.
    // "Ask the Coordinator" from the Projects pages: a message in its room.
    val askCoordinator: suspend (String) -> Unit = remember(session.userID) {
        { question ->
            val coordinator = deps.coordinatorSync(session).convoID.value ?: throw IllegalStateException("Choose a Coordinator in Settings first.")
            deps.timelineService(session, coordinator).sendText(question, null)
        }
    }
    val timelineVM = remember(session.userID) { deps.makeTimelineViewModel(session, sessionScope, askCoordinator) }
    // One view model per project for the session: its page and its sections
    // share it, and coming back to a page shows what was loaded while it
    // re-reads, rather than starting over from a spinner.
    val projectVMs = remember(session.userID) { mutableMapOf<String, chat.matron.android.viewmodels.ProjectPageViewModel>() }
    // A change made from a project's page reads the timeline's lists again.
    val makeProjectVM: (String) -> chat.matron.android.viewmodels.ProjectPageViewModel = remember(session.userID) {
        { id -> deps.makeProjectPageViewModel(session, id, askCoordinator) { sessionScope.launch { timelineVM.refresh() } } }
    }
    // Settings → People; session-wide so an invite deep link can open its
    // accept card before the screen is up.
    val inviteLinks = remember(session.userID) { deps.revealedInviteLinks(session) }
    val peopleVM = remember(session.userID) { PeopleViewModel(deps.contactsService(session), sessionScope, inviteLinks) }
    // The coordinator conversation (spec §5b): the journal's setting, mirrored
    // per session into a local cache that the tab, Settings and the nav
    // rules read (Coordinator redesign §3a).
    val coordinatorSync = remember(session.userID) { deps.coordinatorSync(session) }
    val coordinatorConvoID by coordinatorSync.convoID.collectAsStateWithLifecycle()
    var coordinatorError by remember { mutableStateOf<String?>(null) }
    // Pinned desk chats (journal "Pinned desk chats"): the Pinned section,
    // the pin menus and Settings → Pinned chats share one controller.
    // Session-level so a save started in Settings outlives the screen.
    val newChatDefaults = remember(session.userID) { deps.makeNewChatDefaultsStore(session, sessionScope) }
    val routinesVM = remember(session.userID) { deps.makeRoutinesViewModel(session, sessionScope) }
    val pinsController = remember(session.userID) { PinsController(deps.pinsSync(session), sessionScope) }
    val pins by pinsController.sync.pins.collectAsStateWithLifecycle()
    val boxNames by remember(session.userID) { deps.agentNamesFlow(session) }.collectAsStateWithLifecycle(emptyMap())

    var connectionState by remember { mutableStateOf<SyncBannerState>(SyncBannerState.Connecting) }
    var hasEverConnected by remember { mutableStateOf(false) }
    var newChatTarget by remember { mutableStateOf<NewChatTarget?>(null) }
    /// The box the Boxes screen's + opened New Chat on; null = the box list.
    var newChatStartOn by remember { mutableStateOf<DeviceDTO?>(null) }
    val boxesVM = remember(session.userID) {
        BoxesViewModel(deps.boxesService(session), KeyValueBoxCapacityCache(session.userID, deps.preferences))
    }
    var showCoordinatorChooser by remember { mutableStateOf(false) }
    // The tab whose "Go to number" button opened the dialog: the target is
    // pushed on THAT tab's stack where the tab can host it.
    val goToResolver = remember(session.userID, shell) { deps.goToNumberResolver(session) { shell.missionsSupported } }

    // Shareable tracker links (`https://<journal>/u/<user>/<num>`), tapped
    // in-app or arriving as an App Link: resolved like a typed number and
    // opened on the selected tab; what the app cannot show goes to a
    // browser. The latest link wins: a new one cancels one still resolving.
    // The Search tab's view model lives for the session, so its text and
    // results survive a trip to another tab and back.
    val tabSearchVM = remember(session.userID, goToResolver) {
        SearchViewModel(
            deps.messageSearch(session),
            emptyList(),
            numberLookup = { num -> (goToResolver.find(num) as? GoToNumberResolver.Found.Hit)?.hit },
            trackerSearch = deps.trackerSearch(session),
        )
    }
    val trackerLinks = remember(session.userID, goToResolver) {
        TrackerLinkRouter(journalBaseURL = session.homeserverURL, sessionUser = session.userID, resolver = goToResolver)
    }
    var trackerLinkMessage by remember { mutableStateOf<String?>(null) }
    val trackerLinkJob = remember(trackerLinks) { arrayOfNulls<Job>(1) }
    val openTrackerLink: (String) -> Unit = remember(trackerLinks, shell) {
        { url ->
            trackerLinkJob[0]?.cancel()
            trackerLinkJob[0] = sessionScope.launch {
                when (val route = trackerLinks.route(url)) {
                    is TrackerLinkRouter.Route.Open -> when (val target = route.target) {
                        is GoToTarget.Item -> shell.openItem(target.itemID)
                        is GoToTarget.Mission -> shell.pushMission(target.missionID)
                    }
                    is TrackerLinkRouter.Route.Explain -> trackerLinkMessage = route.message
                    is TrackerLinkRouter.Route.Browser -> BrowserHandoff.open(deps.context, route.url)
                }
            }
        }
    }
    val platformUriHandler = LocalUriHandler.current
    val trackerLinkUriHandler = remember(platformUriHandler, trackerLinks, openTrackerLink, incomingLinks) {
        TrackerLinkUriHandler(
            platformUriHandler,
            isTrackerLink = { trackerLinks.link(it) != null },
            openTrackerLink = openTrackerLink,
            // An invite link tapped in a message opens the accept card
            // here, the way one opened from another app does.
            openInviteLink = { incomingLinks.value = it },
        )
    }
    // An App Link that started or resumed the activity. It waits in the
    // activity while signed out or locked, and is taken once the shell is up.
    // A tapped notification: its item if it was about one, else its chat.
    // It waits while signed out or locked, and is taken once the shell is up.
    val pendingTap by chat.matron.android.push.PushTaps.pending.collectAsStateWithLifecycle()
    LaunchedEffect(pendingTap) {
        val tap = pendingTap ?: return@LaunchedEffect
        chat.matron.android.push.PushTaps.pending.compareAndSet(tap, null)
        if (tap.itemID != null) shell.openItem(tap.itemID) else shell.openChat(tap.convoID)
    }
    PushRegistrationEffect(deps, session)
    val pendingLink by incomingLinks.collectAsStateWithLifecycle()
    LaunchedEffect(pendingLink, openTrackerLink) {
        val url = pendingLink ?: return@LaunchedEffect
        incomingLinks.compareAndSet(url, null)
        // An invite link someone sent: People's accept card. Opening it
        // sends nothing; the user decides there.
        if (isContactInviteLink(url)) {
            peopleVM.openLink(url)
            // People lives in the Conversations tab's graph.
            if (shell.tab.value != AppTab.CONVERSATIONS) shell.selectTab(AppTab.CONVERSATIONS)
            nav.navigate("people") { launchSingleTop = true }
            return@LaunchedEffect
        }
        openTrackerLink(url)
    }
    // A link just made (People's invite, an agent's ask approved on its
    // card or its tracker item) is shown once, here, wherever the user is.
    // The store outlives this shell, so the app lock cannot lose it.
    val pendingInviteLinks by inviteLinks.current.collectAsStateWithLifecycle()
    pendingInviteLinks.firstOrNull()?.let { reveal ->
        InviteLinkDialog(reveal = reveal, onDone = { inviteLinks.done(reveal) })
    }

    val groups by chatListVM.groups.collectAsStateWithLifecycle()
    val allChats = remember(groups) { groups.flatMap { it.summaries } }
    // The most recent conversations as direct-share targets in the system
    // share sheet. Republished only when which ones (or their names) change,
    // and after a pause, so a busy list doesn't churn the system's ranking.
    val shareTargets = remember(allChats, coordinatorConvoID) { ShareShortcuts.targets(allChats, coordinatorConvoID) }
    LaunchedEffect(shareTargets.map { it.id to it.title }) {
        kotlinx.coroutines.delay(2_000)
        ShareShortcuts.publish(deps.context, shareTargets)
    }
    // Archived conversations are not in the list's groups; a chat opened
    // from Archived (or search) takes its header from here instead.
    val archivedFlow = remember(session.userID) { deps.chatService(session).archivedChatSummaries() }
    val archivedChats by archivedFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    fun summaryFor(convoID: String): ChatSummary? =
        currentSummary(groups, convoID) ?: archivedChats.firstOrNull { it.id == convoID }

    // Mirror the controller's stacks into the shell's rules (pushes, pops,
    // system back, tab roots) — see AppShellNavigation.noteDestination.
    DisposableEffect(nav, shell) {
        val listener = NavController.OnDestinationChangedListener { controller, destination, args ->
            shell.noteDestination(
                tab = destination.appTab(),
                entryID = controller.currentBackStackEntry?.id ?: "",
                pathValue = AppShellNavigation.pathValue(destination.route) { args?.getString(it) },
            )
        }
        nav.addOnDestinationChangedListener(listener)
        onDispose { nav.removeOnDestinationChangedListener(listener) }
    }
    // The Decisions VM runs for the whole signed-in session: the badge
    // must be live while any tab shows.
    DisposableEffect(decisionsVM) {
        decisionsVM.start()
        onDispose { decisionsVM.stop() }
    }
    DisposableEffect(missionsVM) {
        missionsVM.start()
        onDispose { missionsVM.stop() }
    }
    // The Missions tab shows until `GET /missions` 404s (unknown reads as
    // shown, as on iOS); the clamp off a selected Missions tab on the false
    // edge lives on `AppShellNavigation.missionsSupported` itself (apple #216).
    val missionsSupported by missionsVM.isSupported.collectAsStateWithLifecycle()
    LaunchedEffect(shell, missionsSupported) { shell.missionsSupported = AppShellNavigation.missionsTabShown(missionsSupported) }
    // The nav rules route the coordinator conversation to its own tab
    // (Bugbot, apple #197): mirror the PERSISTED setting into the shell
    // (the restored value on sign-in). Changes made from the UI go through
    // `shell.assignCoordinator` / `chooseCoordinator`, which mirror
    // synchronously — this effect lands a frame later, too late for the
    // openChat that follows a pick (Bugbot, #76).
    LaunchedEffect(shell, coordinatorConvoID) { shell.coordinatorConvoID = coordinatorConvoID }
    // The pick goes to the journal (PUT /coordinator). It shows at once (the
    // sync caches it optimistically, and the shell has already mirrored
    // it); a refusal puts both back and says why.
    val persistCoordinator: (String?) -> Unit = remember(coordinatorSync, shell) {
        { id ->
            sessionScope.launch {
                runCatching { coordinatorSync.set(id) }.onFailure { error ->
                    shell.coordinatorConvoID = coordinatorSync.convoID.value
                    coordinatorError = error.message ?: "The server refused the change."
                }
            }
        }
    }

    // Agent-spawn card / SpawnOutcomeRow "Open" deep link. remembered (keyed
    // on session.userID, matching vmCache/chatListVM above) because
    // openConversationCallback is a plain function, not @Composable — its
    // returned lambda is NOT compiler-memoised, so calling it unremembered
    // would allocate a fresh instance on every SignedInApp recomposition
    // (e.g. every `groups` emission) and, as the only unstable parameter in
    // the ChatRoute -> ChatScreen/SubChatView -> TimelineList ->
    // TimelineRowView chain, force every visible timeline row to recompose
    // under strong skipping.
    val onOpenConversation = remember(session.userID) {
        openConversationCallback(
            scope = sessionScope,
            prepareConversation = { id -> deps.prepareConversation(session, id) },
            // A repeat tap (no immediate feedback — the navigation is
            // deferred behind the suspend placeholder write, which invites a
            // double-tap) or an Open for the room already on screen must
            // no-op rather than push a duplicate back-stack entry — matches
            // the port source's explicit `path.wrappedValue.last != roomID`
            // guard (ChatView.swift). NOT launchSingleTop: that matches on
            // the destination id, so all `chat/{convoID}` screens count as
            // "the same" — opening a spawned room from its parent chat would
            // REPLACE the parent's back-stack entry (Back then skips to the
            // list and the parent's state is lost) instead of pushing.
            // The shell's push rule keeps the guard (the chat already on top
            // of the selected tab's stack is a no-op) and adds the
            // coordinator hand-off (apple #197).
            navigate = { id -> shell.pushChat(id) },
        )
    }
    // "Open conversation" from a Decisions row or its detail: the shell's
    // rule (switch to Conversations, then push — spec §3), behind the same
    // placeholder-first ordering as every other conversation deep link.
    val onOpenConversationFromDecisions = remember(session.userID, shell) {
        openConversationCallback(
            scope = sessionScope,
            prepareConversation = { id -> deps.prepareConversation(session, id) },
            navigate = { id -> shell.openConversationFromDecisions(id) },
        )
    }
    // "Open conversation" from a Missions row, a milestone or a mission
    // page's conversation list: the same hand-off rule as Decisions.
    val onOpenConversationFromMissions = remember(session.userID, shell) {
        openConversationCallback(
            scope = sessionScope,
            prepareConversation = { id -> deps.prepareConversation(session, id) },
            navigate = { id -> shell.openConversationFromMissions(id) },
        )
    }
    // A milestone tap: open its conversation (by whichever rule the host
    // page uses), then park the jump on that room's cached ChatViewModel —
    // parking is what makes the tap work before the room's stream is up
    // (`jumpToMilestone` fires it on the first snapshot).
    val jumpToMilestone: (String, Long) -> Unit = remember(session.userID) {
        { convoID, seq -> sessionScope.launch { vmCache.viewModels(convoID).first.jumpToMilestone(seq) } }
    }
    // Swipe between the conversation list and the decisions list at a
    // tab's root (apple #196); the rule itself is AppShellNavigation.swipeRoot.
    val rootSwipe = remember(shell) { Modifier.tabRootSwipe { dx, dy -> shell.swipeRoot(dx, dy) } }

    LaunchedEffect(session.userID) { chatListVM.start() }
    // One-time push of legacy local tag letters up to the journal (apple
    // #158); idempotent, and a no-op once the install carries none.
    LaunchedEffect(session.userID) { deps.migrateBoxLetters(session) }
    LaunchedEffect(session.userID) {
        // Periodic background catch-up (journal + offline outbox flush) for
        // when the process is gone — the analog of iOS's BGAppRefresh.
        runCatching { OutboxCatchUpWorker.schedule(deps.context) }
            .onFailure { MatronDebug.breadcrumb("OutboxCatchUpWorker.schedule failed: $it") }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(session.userID) {
        val sync = deps.syncService(session)
        // (Re)start on EVERY foreground entry, not once: the catch-up worker
        // legitimately stops an engine it started when the app isn't visible
        // at its teardown, which can happen while this composition is alive
        // in the background (bugbot "Worker teardown stops foreground sync").
        // start() is a no-op on an already-running engine.
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            runCatching { sync.start() }
            // Foreground sweep (apple #212, spec §3.4): a process that has
            // been backgrounded past the hour sweeps now rather than waiting
            // out the in-process timer, which does not tick while the
            // process is frozen. Watermark-gated, so a fresh foreground costs
            // one `meta` read; the launch hold keeps it off a cold start.
            launch { deps.journalMaintenance(session)?.runIfDue() }
            sync.stateStream.collect { state ->
                connectionState = syncBannerStateFrom(state)
                if (state is SyncConnectionState.Running) hasEverConnected = true
            }
        }
    }
    LaunchedEffect(session.userID) {
        // Auto-open a conversation the bridge just created while we're live.
        // A deep link REPLACES the Conversations path (never chat-on-chat)
        // and lands in that tab whichever was showing.
        deps.syncService(session).newConversations().collect { convoID ->
            shell.openChat(convoID)
        }
    }

    val currentEntry by nav.currentBackStackEntryAsState()
    val atTabRoot = currentEntry?.destination?.route in tabRootRoutes
    val selectedTab by shell.tab.collectAsStateWithLifecycle()
    val awaitingYouCount by decisionsVM.awaitingYouCount.collectAsStateWithLifecycle()
    val missionsNeedsYou by missionsVM.needsYouTotal.collectAsStateWithLifecycle()
    // The chat-list unread rule as a dot on the Coordinator tab, and its
    // needs-you count (items awaiting you from that chat) as a badge.
    val coordinatorHasUnread = coordinatorConvoID?.let { id -> (currentSummary(groups, id)?.unreadCount ?: 0) > 0 } ?: false
    val coordinatorNeedsYou = coordinatorConvoID?.let { id -> currentSummary(groups, id)?.needsUserCount } ?: 0
    val coordinatorTitle = coordinatorConvoID?.let { id -> currentSummary(groups, id)?.title?.ifEmpty { null } ?: id }

    // Settings ▸ Approval keys, opened from the For you set-up card and the
    // bridge's notice that a secret went out as a browser link, on the tab
    // that shows them. With no key on the account the set-up form opens too.
    val approvalKeyPrompt = remember(session.userID) { deps.makeApprovalKeySetUpPrompt(session) }
    val openApprovalKeys: () -> Unit = { shell.pushApprovalKeys() }

    /// Settings ▸ Approval keys on [tab]'s own stack: the set-up card and
    /// notice push it on whichever tab shows them
    /// ([AppShellNavigation.pushApprovalKeys]); Settings pushes it on
    /// Conversations, where Settings lives.
    fun NavGraphBuilder.approvalKeysDestination(tab: AppTab) {
        composable(
            route = "${tab.routePrefix}${AppShellNavigation.APPROVAL_KEYS_ROUTE}?setUp={setUp}",
            arguments = listOf(navArgument("setUp") { type = NavType.BoolType; defaultValue = false }),
        ) { entry ->
            val approvalKeys = remember(session.userID) { deps.makeApprovalKeysScreenModel(session) }
            ApprovalKeysRoute(
                model = approvalKeys,
                offerSetUp = entry.arguments?.getBoolean("setUp") ?: false,
                onBack = { nav.popBackStack() },
            )
        }
    }

    /// One chat / tasks / item-detail destination set per tab that hosts
    /// chats (Conversations, Coordinator), under the tab's route prefix.
    fun NavGraphBuilder.chatDestinations(tab: AppTab) {
        val prefix = tab.routePrefix
        composable(
            route = "${prefix}chat/{convoID}",
            arguments = listOf(navArgument("convoID") { type = NavType.StringType }),
        ) { entry ->
            val convoID = entry.arguments?.getString("convoID") ?: return@composable
            ChatRoute(
                deps = deps,
                session = session,
                convoID = convoID,
                vmCache = vmCache,
                title = summaryFor(convoID)?.title ?: "",
                boxName = summaryFor(convoID)?.boxName,
                sessionShort = summaryFor(convoID)?.sessionShort,
                boxShort = summaryFor(convoID)?.boxShort,
                roomBoxNames = summaryFor(convoID)?.roomBoxNames ?: emptyList(),
                roomBoxShorts = summaryFor(convoID)?.roomBoxShorts ?: emptyList(),
                onBack = { nav.popBackStack() },
                onOpenChild = { shell.pushChat(it) },
                // Through the shell so the mirror sees a replace, not a push.
                onSwitchTo = { sibling -> shell.switchSubChat(convoID, sibling) },
                onOpenConversation = onOpenConversation,
                onOpenItems = { nav.navigate("${prefix}items/$convoID") },
                onOpenItem = { nav.pushItem(prefix, it) },
                // The title tap and a milestone card push the mission page
                // on THIS tab's stack (idempotent for the page already on top).
                onOpenMission = { shell.pushMission(it) },
                pinMenu = chatPinMenu(pins, convoID, pinsController),
                onOpenProject = { shell.openProject(it) },
            )
        }

        // A mission page reached from a chat on this tab (title tap,
        // milestone card) — the same page the Missions tab pushes, so it
        // must not depend on which tab that was (apple #209, Bugbot).
        composable(
            route = "${prefix}mission/{missionID}",
            arguments = listOf(navArgument("missionID") { type = NavType.StringType }),
        ) { entry ->
            val missionID = entry.arguments?.getString("missionID") ?: return@composable
            // The chat beneath this page, for the same-room pop rule; the
            // coordinator root chat carries no argument and reads as null.
            val open: (String) -> Unit = { target ->
                val beneath = nav.previousBackStackEntry?.arguments?.getString("convoID")
                when (val outcome = missionOpenConversationOutcome(target, beneath, coordinatorConvoID)) {
                    MissionOpenConversationOutcome.PopMission -> nav.popBackStack()
                    // The shell's push rule redirects the coordinator id to
                    // its root, and pushes any other room over this page.
                    MissionOpenConversationOutcome.ClearToRoot -> shell.pushChat(target)
                    is MissionOpenConversationOutcome.Push -> onOpenConversation(outcome.convoID)
                }
            }
            MissionDetailRoute(
                vmCache = vmCache, missionID = missionID,
                onBack = { nav.popBackStack() },
                onOpenMilestone = { convoID, seq -> open(convoID); jumpToMilestone(convoID, seq) },
                onOpenItem = { nav.pushItem(prefix, it) },
                onOpenConversation = open,
                projectTitle = { deps.projectTitle(session, it) },
                onOpenProject = { shell.openProject(it) },
                projectTargets = { deps.openProjects(session) },
                moveToProject = { mission, project -> deps.moveMission(session, mission, project) },
            )
        }

        // The conversation's tasks page (apple #185 / #194): the items panel
        // as its own destination, reached from the chat top bar.
        composable(
            route = "${prefix}items/{convoID}",
            arguments = listOf(navArgument("convoID") { type = NavType.StringType }),
        ) { entry ->
            val convoID = entry.arguments?.getString("convoID") ?: return@composable
            val itemsVM = remember(convoID) { vmCache.itemsPanelViewModel(convoID) }
            ItemsScreen(
                viewModel = itemsVM,
                originLabels = { deps.journalStore(session).conversationOriginLabels() },
                onBack = { nav.popBackStack() },
                onSelect = { item -> nav.pushItem(prefix, item.id) },
                onOpenConversation = onOpenConversation,
            )
        }

        // One item's thread. Its own route (not a sheet inside the list) so
        // the system back returns to the list and a later port can deep-link
        // `matron://item/N` straight here.
        composable(
            route = "${prefix}item/{itemID}",
            arguments = listOf(navArgument("itemID") { type = NavType.StringType }),
        ) { entry ->
            val itemID = entry.arguments?.getString("itemID") ?: return@composable
            // Read once, when this page is first composed — it is the top of
            // the stack then, so the entry beneath is what it was pushed over.
            val beneath = remember(entry) { nav.previousBackStackEntry }
            val hostConvoID = remember(entry) {
                itemDetailHostConvoID(beneath?.destination?.route, beneath?.arguments?.getString("convoID"), coordinatorConvoID)
            }
            val hostMissionID = remember(entry) {
                itemDetailHostMissionID(beneath?.destination?.route, beneath?.arguments?.getString("missionID"))
            }
            ItemDetailRoute(
                deps = deps, session = session, vmCache = vmCache, itemID = itemID,
                onBack = { nav.popBackStack() },
                onSetUpApprovalKey = openApprovalKeys,
                onOpenConversation = onOpenConversation,
                // `[#12](matron://item/12)` inside the body or a comment pushes
                // that item over this one (apple #208).
                resolveItemLink = { num -> deps.trackerItemLinkOutcome(num, session) },
                onOpenItem = { nav.pushItem(prefix, it) },
                // The context block's mission row pushes the mission page on
                // THIS tab's stack, like a chat's title tap.
                onOpenMission = { shell.pushMission(it) },
                currentConvoID = hostConvoID,
                currentMissionID = hostMissionID,
            )
        }
    }

    // Shareable tracker links stay in the app wherever they are tapped:
    // every link opener under the shell reads this handler.
    // Every tracker link in a message body shows what its number points at.
    val trackerLinkTitles = remember(session.userID) { deps.trackerLinkTitles(session) }
    CompositionLocalProvider(LocalUriHandler provides trackerLinkUriHandler, LocalTrackerLinkTitles provides trackerLinkTitles) {
        Scaffold(
            // Only the bottom bar contributes padding; each screen keeps its own
            // Scaffold and its own status-bar / IME handling.
            contentWindowInsets = WindowInsets(0),
            bottomBar = {
                if (atTabRoot) {
                    AppTabBar(
                        selected = selectedTab,
                        awaitingYouCount = awaitingYouCount,
                        coordinatorHasUnread = coordinatorHasUnread,
                        coordinatorNeedsYou = coordinatorNeedsYou,
                        missionsSupported = AppShellNavigation.missionsTabShown(missionsSupported),
                        missionsNeedsYou = missionsNeedsYou,
                        onSelect = { shell.selectTab(it) },
                    )
                }
            },
        ) { padding ->
            NavHost(
                navController = nav,
                startDestination = AppTab.CONVERSATIONS.route,
                // consumeWindowInsets: the bar already sits above the system
                // navigation bar, so the screens beneath must not pad for it again.
                modifier = Modifier.padding(padding).consumeWindowInsets(padding),
            ) {
                // The Coordinator tab (spec §3, §5b): its own graph, rooted at the
                // setup view or the coordinator chat — full screen, no back
                // button, the bar visible (it is the only way out of the tab).
                // Sub-chats, the tasks page and items opened from it push here.
                navigation(route = AppTab.COORDINATOR.route, startDestination = AppTab.COORDINATOR.rootRoute) {
                    composable(AppTab.COORDINATOR.rootRoute) {
                        when (val root = coordinatorRoot(coordinatorConvoID)) {
                            CoordinatorRoot.Setup -> CoordinatorSetupView(onChoose = { showCoordinatorChooser = true }, modifier = rootSwipe)
                            is CoordinatorRoot.Chat -> {
                                val convoID = root.convoID
                                ChatRoute(
                                    deps = deps,
                                    session = session,
                                    convoID = convoID,
                                    vmCache = vmCache,
                                    title = summaryFor(convoID)?.title ?: "",
                                    boxName = summaryFor(convoID)?.boxName,
                                    sessionShort = summaryFor(convoID)?.sessionShort,
                                    boxShort = summaryFor(convoID)?.boxShort,
                                    roomBoxNames = summaryFor(convoID)?.roomBoxNames ?: emptyList(),
                                    roomBoxShorts = summaryFor(convoID)?.roomBoxShorts ?: emptyList(),
                                    onBack = {},
                                    showsBackButton = false,
                                    onOpenChild = { shell.pushChat(it) },
                                    // The root cannot be replaced: the sibling
                                    // is pushed once, later switches replace it.
                                    onSwitchTo = { sibling -> shell.switchSubChat(convoID, sibling) },
                                    onOpenConversation = onOpenConversation,
                                    onOpenItems = { nav.navigate("${AppTab.COORDINATOR.routePrefix}items/$convoID") },
                                    onOpenItem = { nav.pushItem(AppTab.COORDINATOR.routePrefix, it) },
                                    onOpenMission = { shell.pushMission(it) },
                                    onOpenProject = { shell.openProject(it) },
                                )
                            }
                        }
                    }
                    chatDestinations(AppTab.COORDINATOR)
                    approvalKeysDestination(AppTab.COORDINATOR)
                }

                navigation(route = AppTab.CONVERSATIONS.route, startDestination = AppTab.CONVERSATIONS.rootRoute) {
                    composable(AppTab.CONVERSATIONS.rootRoute) {
                        ChatListScreen(
                            viewModel = chatListVM,
                            connectionState = connectionState,
                            hasEverConnected = hasEverConnected,
                            // Message search asks the journal first, so it no
                            // longer needs this device's index to work.
                            searchAvailable = true,
                            chat = deps.chatService(session),
                            onOpenChat = { shell.openChat(it) },
                            onNewChat = { newChatTarget = NewChatTarget.CONVERSATIONS },
                            onOpenSearch = { nav.navigate("search") },
                            onOpenSettings = { nav.navigate("settings") },
                            onSignOut = onSignOut,
                            rootGesture = rootSwipe,
                            pins = pins,
                            boxNames = boxNames,
                            pinActions = pinsController,
                            onOpenArchived = { nav.navigate("archived") },
                            onOpenBoxes = { nav.navigate("boxes") },
                        )
                    }

                    composable("boxes") {
                        BoxesScreen(
                            viewModel = boxesVM,
                            onStartSession = { device ->
                                newChatStartOn = device
                                newChatTarget = NewChatTarget.CONVERSATIONS
                            },
                            onOpenSessions = { id -> nav.navigate("boxes/$id") },
                            onBack = { nav.popBackStack() },
                            onOpenUsageHistory = { nav.navigate("usage-history") },
                        )
                    }

                    composable("usage-history") {
                        val usageHistoryVM = remember(session.userID) {
                            UsageHistoryViewModel(deps.usageHistoryService(session))
                        }
                        UsageHistoryScreen(viewModel = usageHistoryVM, onBack = { nav.popBackStack() })
                    }

                    composable(
                        route = "boxes/{boxID}",
                        arguments = listOf(navArgument("boxID") { type = NavType.LongType }),
                    ) { entry ->
                        val boxID = entry.arguments?.getLong("boxID")
                        val boxesState by boxesVM.state.collectAsStateWithLifecycle()
                        // Restored here straight after a process death: the
                        // Boxes screen that normally loads is not underneath.
                        // Reloaded on every appear, as the Boxes screen is:
                        // after a process death nothing else has loaded, and
                        // back from a chat the sessions may have changed.
                        LaunchedEffect(Unit) { boxesVM.load() }
                        // The Boxes screen's watch stops when it leaves the
                        // stack's top, so this list keeps itself current.
                        LaunchedEffect(Unit) { boxesVM.watch() }
                        val row = boxesVM.rows(boxesState).firstOrNull { it.id == boxID }
                        BoxSessionsScreen(
                            name = row?.device?.name.orEmpty(),
                            sessions = row?.sessions.orEmpty(),
                            // Pushed, as Archived does, so Back returns here
                            // and then to Boxes. The Coordinator has its own
                            // tab, so it goes through the shell.
                            onOpenChat = { id ->
                                if (id == shell.coordinatorConvoID) {
                                    shell.openChat(id)
                                } else {
                                    nav.navigate("${AppTab.CONVERSATIONS.routePrefix}chat/$id")
                                }
                            },
                            onBack = { nav.popBackStack() },
                            hasLoaded = boxesState.hasLoaded,
                        )
                    }

                    composable("archived") {
                        ArchivedChatsScreen(
                            chat = deps.chatService(session),
                            onOpenChat = { nav.navigate("${AppTab.CONVERSATIONS.routePrefix}chat/$it") },
                            onBack = { nav.popBackStack() },
                        )
                    }

                    chatDestinations(AppTab.CONVERSATIONS)

                    composable("search") {
                        // Server first, so search works even when the local
                        // index could not be opened.
                        val searchService = remember(session.userID) { deps.messageSearch(session) }
                        val searchVM = remember {
                            SearchViewModel(searchService, allChats, numberLookup = { num ->
                                (goToResolver.find(num) as? GoToNumberResolver.Found.Hit)?.hit
                            })
                        }
                        SearchScreen(
                            viewModel = searchVM,
                            // A result REPLACES the Conversations path (the shell's
                            // openChat pops search along with anything else over
                            // the list).
                            onSelectChat = { chat -> shell.openChat(chat.id) },
                            onSelectMessage = { hit ->
                                // Arm the (cached) chat VM's in-conversation search
                                // with the query, then navigate: a cold VM parks the
                                // jump until its first snapshot lands (apple #172).
                                val query = searchVM.trimmedQuery
                                val (chatVM, _) = vmCache.viewModels(hit.roomID)
                                // sessionScope, not this route's composition scope:
                                // the navigation below cancels the latter before the
                                // query's first suspend (Bugbot, #56).
                                sessionScope.launch { chatVM.beginChatSearch(query) }
                                shell.openChat(hit.roomID)
                            },
                            // A number hit: the item is pushed over the
                            // search (back returns to the results); a mission
                            // or a milestone's mission opens on its own tab.
                            onSelectNumber = { hit ->
                                when (val opened = goToResolver.open(hit)) {
                                    is GoToNumberResolver.Opened.Message -> opened.text
                                    is GoToNumberResolver.Opened.Target -> {
                                        when (val target = opened.target) {
                                            is GoToTarget.Item -> nav.pushItem(AppTab.CONVERSATIONS.routePrefix, target.itemID)
                                            is GoToTarget.Mission -> shell.openMission(target.missionID)
                                        }
                                        null
                                    }
                                }
                            },
                            onBack = { nav.popBackStack() },
                            liveChats = allChats,
                        )
                    }

                    composable("settings") {
                        val noticesSetting = remember(session.userID) { deps.makeNoticesSettingViewModel(session, sessionScope) }
                        val autoArchiveSetting = remember(session.userID) {
                            deps.makeAutoArchiveSettingViewModel(session, sessionScope)
                        }
                        val twoFactorSetting = remember(session.userID) { deps.makeTwoFactorSettingViewModel(session) }
                        val changePassword = remember(session.userID) { deps.makeChangePasswordViewModel(session) }
                        val accountEmail = remember(session.userID) { deps.makeAccountEmailViewModel(session) }
                        val approvalKeys = remember(session.userID) { deps.makeApprovalKeysScreenModel(session) }
                        val coordinatorConsent = remember(session.userID) {
                            deps.makeCoordinatorConsentSettingViewModel(session, sessionScope)
                        }
                        val syncScopeSetting = remember(session.userID) {
                            deps.makeSyncScopeSettingModel(session, sessionScope)
                        }
                        DeviceSettingsScreen(
                            session = session,
                            devicesApi = deps.devicesService(session),
                            appearance = appearance,
                            onAppearanceChange = onAppearanceChange,
                            onManageDevices = { nav.navigate("devices") },
                            onLinkDevice = { nav.navigate("link-device") },
                            onAgentChats = { nav.navigate("agent-chats") },
                            appLock = appLock,
                            loadStorage = { storageSettingsModel(deps, session) },
                            coordinator = CoordinatorSettingRowModel(
                                title = coordinatorTitle,
                                onChoose = { showCoordinatorChooser = true },
                                onClear = { shell.assignCoordinator(null, persistCoordinator) },
                                consent = coordinatorConsent,
                                onRoutines = { nav.navigate("routines") },
                            ),
                            onPinnedChats = if (pins != null) ({ nav.navigate("pinned-chats") }) else null,
                            onPeople = { nav.navigate("people") },
                            onNotifications = { nav.navigate("notifications") },
                            notices = noticesSetting,
                            autoArchive = autoArchiveSetting,
                            twoFactor = twoFactorSetting,
                            changePassword = changePassword,
                            accountEmail = accountEmail,
                            approvalKeys = approvalKeys,
                            onApprovalKeys = { nav.navigate("approval-keys") },
                            newChatDefaults = newChatDefaults,
                            syncScope = syncScopeSetting,
                            onBack = { nav.popBackStack() },
                        )
                    }

                    approvalKeysDestination(AppTab.CONVERSATIONS)

                    composable("people") {
                        PeopleScreen(viewModel = peopleVM, onBack = { nav.popBackStack() })
                    }

                    composable("notifications") {
                        val registration by deps.pushRegistration.collectAsStateWithLifecycle()
                        // Read again whenever the screen resumes: the user may
                        // have just changed it in Android's settings and come back.
                        var enabled by remember {
                            mutableStateOf(androidx.core.app.NotificationManagerCompat.from(deps.context).areNotificationsEnabled())
                        }
                        androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                            enabled = androidx.core.app.NotificationManagerCompat.from(deps.context).areNotificationsEnabled()
                            onPauseOrDispose { }
                        }
                        NotificationSettingsScreen(
                            store = deps.notifySettings(session),
                            // Archived chats too: an override can outlive the chat's place in the list.
                            title = { id -> summaryFor(id)?.title?.takeIf { it.isNotBlank() } ?: id },
                            onBack = { nav.popBackStack() },
                            pushNote = chat.matron.android.viewmodels.NotifySettingsTitles.devicePushNote(
                                configured = chat.matron.android.push.FirebasePush.isConfigured,
                                registration = registration,
                                notificationsEnabled = enabled,
                            ),
                        )
                    }

                    composable("routines") {
                        RoutinesScreen(
                            viewModel = routinesVM,
                            onSelect = { id -> nav.navigate("routine/$id") },
                            onNew = { nav.navigate("routine-new") },
                            onBack = { nav.popBackStack() },
                        )
                    }

                    composable("routine-new") {
                        RoutineEditorScreen(viewModel = routinesVM, routineID = null, onBack = { nav.popBackStack() })
                    }

                    composable("routine/{id}") { entry ->
                        RoutineEditorScreen(
                            viewModel = routinesVM,
                            routineID = entry.arguments?.getString("id"),
                            onBack = { nav.popBackStack() },
                        )
                    }

                    composable("pinned-chats") {
                        PinnedChatsScreen(
                            sync = pinsController.sync,
                            chats = allChats,
                            actions = pinsController,
                            onBack = { nav.popBackStack() },
                        )
                    }

                    composable("devices") {
                        DevicesScreen(
                            api = deps.devicesService(session),
                            accountServerURL = session.homeserverURL,
                            onSelfRevoked = onSignOut,
                            onBack = { nav.popBackStack() },
                        )
                    }

                    composable("agent-chats") {
                        AgentChatScreen(
                            api = deps.agentChatService(session),
                            onBack = { nav.popBackStack() },
                        )
                    }

                    composable("link-device") {
                        DeviceLinkScreen(
                            api = deps.deviceLinkService(session),
                            serverURL = session.homeserverURL,
                            relay = RelayApi(client = deps.sharedClient),
                            haptics = deps.haptics,
                            onBack = { nav.popBackStack() },
                        )
                    }
                }

                // The Missions tab (apple #209): its own graph, rooted at the
                // list; a mission page and the items opened from it push WITHIN
                // this tab, while conversations hand off to Conversations the
                // way Decisions does. Stays in the graph once an old journal
                // hides it from the bar — the shell never selects it while
                // unsupported.
                navigation(route = AppTab.MISSIONS.route, startDestination = AppTab.MISSIONS.rootRoute) {
                    approvalKeysDestination(AppTab.MISSIONS)
                    composable(AppTab.MISSIONS.rootRoute) {
                        ProjectsScreen(
                            viewModel = timelineVM,
                            media = deps.mediaService(session),
                            serverURL = session.homeserverURL.toHttpUrl(),
                            layoutStore = deps.preferences,
                            onOpenMissions = { shell.openMissionsList() },
                            onOpenMemories = { shell.openMemories() },
                            onOpenProject = { shell.openProject(it) },
                            onOpenList = { place -> TimelineListCopy.wire(place)?.let { shell.openTimelineList(it) } },
                            rootGesture = rootSwipe,
                        ) {
                            // A journal without the timeline keeps the missions list here.
                            MissionsScreen(
                                viewModel = missionsVM,
                                onSelect = { shell.pushMission(it) },
                                onOpenMemories = { shell.openMemories() },
                                title = "Projects",
                                rootGesture = rootSwipe,
                            )
                        }
                    }
                    // A project's page and its sections, pushed from the timeline,
                    // a list of projects, or a mission page's project chip.
                    composable(
                        route = "${AppTab.MISSIONS.routePrefix}project/{projectID}",
                        arguments = listOf(navArgument("projectID") { type = NavType.StringType }),
                    ) { entry ->
                        val projectID = entry.arguments?.getString("projectID") ?: return@composable
                        val projectVM = remember(projectID) { projectVMs.getOrPut(projectID) { makeProjectVM(projectID) } }
                        // A project merged into another became that one: its
                        // sections (opened with the new id) share this view
                        // model, in place of any older one for that project.
                        val redirectedTo = projectVM.state.collectAsStateWithLifecycle().value.redirectedTo
                        LaunchedEffect(redirectedTo) { if (redirectedTo != null) projectVMs[redirectedTo] = projectVM }
                        ProjectScreen(
                            viewModel = projectVM,
                            media = deps.mediaService(session),
                            serverURL = session.homeserverURL.toHttpUrl(),
                            onBack = { nav.popBackStack() },
                            onOpenItem = { shell.pushMissionItem(it) },
                            onOpenSection = { shell.openProjectSection(projectVM.projectID, it.wire) },
                            showsActions = true,
                            actionsScope = sessionScope,
                        )
                    }
                    composable(
                        route = "${AppTab.MISSIONS.routePrefix}project/{projectID}/{section}",
                        arguments = listOf(
                            navArgument("projectID") { type = NavType.StringType },
                            navArgument("section") { type = NavType.StringType },
                        ),
                    ) { entry ->
                        val projectID = entry.arguments?.getString("projectID") ?: return@composable
                        val section = ProjectSection.fromWire(entry.arguments?.getString("section")) ?: return@composable
                        val projectVM = remember(projectID) { projectVMs.getOrPut(projectID) { makeProjectVM(projectID) } }
                        ProjectSectionScreen(
                            viewModel = projectVM,
                            section = section,
                            media = deps.mediaService(session),
                            serverURL = session.homeserverURL.toHttpUrl(),
                            onBack = { nav.popBackStack() },
                            onOpenMission = { shell.pushMission(it) },
                            onOpenMilestone = { onOpenConversationFromMissions(it.milestone.convoID); jumpToMilestone(it.milestone.convoID, it.milestone.seq) },
                            onOpenFileSource = { source ->
                                when (source) {
                                    is ProjectFileSource.Chat -> {
                                        onOpenConversationFromMissions(source.convoID)
                                        jumpToMilestone(source.convoID, source.seq)
                                        null
                                    }
                                    // The item by its number; when it can't be opened, the
                                    // resolver's words say why.
                                    is ProjectFileSource.Item -> when (val outcome = deps.trackerItemLinkOutcome(source.num, session)) {
                                        is TrackerItemLinkOutcome.Open -> { shell.pushMissionItem(outcome.itemID); null }
                                        is TrackerItemLinkOutcome.Explain -> outcome.message
                                        else -> null
                                    }
                                }
                            },
                        )
                    }
                    // The lists below the weeks, pushed from the week page.
                    composable(
                        route = "${AppTab.MISSIONS.routePrefix}timeline/{list}",
                        arguments = listOf(navArgument("list") { type = NavType.StringType }),
                    ) { entry ->
                        val place = TimelineListCopy.place(entry.arguments?.getString("list")) ?: return@composable
                        TimelineListScreen(
                            viewModel = timelineVM,
                            place = place,
                            onBack = { nav.popBackStack() },
                            onOpenProject = { shell.openProject(it) },
                        )
                    }
                    // The missions list, pushed from the Projects toolbar.
                    composable("${AppTab.MISSIONS.routePrefix}${AppShellNavigation.MISSIONS_LIST_ROUTE}") {
                        MissionsScreen(
                            viewModel = missionsVM,
                            onSelect = { shell.pushMission(it) },
                            onOpenMemories = { shell.openMemories() },
                            onBack = { nav.popBackStack() },
                        )
                    }
                    // Memories (spec 2026-09-27): the list and the editor, pushed
                    // within the Missions tab from its toolbar entry.
                    composable("${AppTab.MISSIONS.routePrefix}${AppShellNavigation.MEMORIES_ROUTE}") {
                        val memoriesVM = remember(session.userID) { deps.makeMemoriesListViewModel(session, sessionScope) }
                        MemoriesScreen(
                            viewModel = memoriesVM,
                            onSelect = { shell.pushMemory(it) },
                            onNew = { shell.pushMemory(null) },
                            onBack = { nav.popBackStack() },
                        )
                    }
                    composable(
                        route = "${AppTab.MISSIONS.routePrefix}memory/{name}",
                        arguments = listOf(navArgument("name") { type = NavType.StringType }),
                    ) { entry ->
                        val raw = entry.arguments?.getString("name") ?: return@composable
                        val name = raw.takeUnless { it == AppShellNavigation.NEW_MEMORY_SEGMENT }
                        val editorVM = remember(raw) { deps.makeMemoryEditorViewModel(session, name, sessionScope) }
                        MemoryEditorScreen(viewModel = editorVM, onBack = { nav.popBackStack() })
                    }
                    composable(
                        route = "${AppTab.MISSIONS.routePrefix}mission/{missionID}",
                        arguments = listOf(navArgument("missionID") { type = NavType.StringType }),
                    ) { entry ->
                        val missionID = entry.arguments?.getString("missionID") ?: return@composable
                        MissionDetailRoute(
                            vmCache = vmCache, missionID = missionID,
                            onBack = { nav.popBackStack() },
                            onOpenMilestone = { convoID, seq -> onOpenConversationFromMissions(convoID); jumpToMilestone(convoID, seq) },
                            onOpenItem = { shell.pushMissionItem(it) },
                            onOpenConversation = onOpenConversationFromMissions,
                            projectTitle = { deps.projectTitle(session, it) },
                            onOpenProject = { shell.openProject(it) },
                            projectTargets = { deps.openProjects(session) },
                            moveToProject = { mission, project -> deps.moveMission(session, mission, project) },
                        )
                    }
                    composable(
                        route = "${AppTab.MISSIONS.routePrefix}item/{itemID}",
                        arguments = listOf(navArgument("itemID") { type = NavType.StringType }),
                    ) { entry ->
                        val itemID = entry.arguments?.getString("itemID") ?: return@composable
                        // Read once, while this page is the top of the stack.
                        val hostMissionID = remember(entry) {
                            val beneath = nav.previousBackStackEntry
                            itemDetailHostMissionID(beneath?.destination?.route, beneath?.arguments?.getString("missionID"))
                        }
                        ItemDetailRoute(
                            deps = deps, session = session, vmCache = vmCache, itemID = itemID,
                            onBack = { nav.popBackStack() },
                            onSetUpApprovalKey = openApprovalKeys,
                            onOpenConversation = onOpenConversationFromMissions,
                            resolveItemLink = { num -> deps.trackerItemLinkOutcome(num, session) },
                            onOpenItem = { nav.pushItem(AppTab.MISSIONS.routePrefix, it) },
                            onOpenMission = { shell.pushMission(it) },
                            currentMissionID = hostMissionID,
                        )
                    }
                }

                // The Search tab: one field over everything. A hit opens on the
                // tab that owns it (a chat on Conversations, an item on For
                // you, a mission or memory on Missions), so this stack is
                // only its root.
                navigation(route = AppTab.SEARCH.route, startDestination = AppTab.SEARCH.rootRoute) {
                    composable(AppTab.SEARCH.rootRoute) {
                        SearchScreen(
                            viewModel = tabSearchVM,
                            onSelectChat = { chat -> shell.openChat(chat.id) },
                            onSelectMessage = { hit ->
                                val query = tabSearchVM.trimmedQuery
                                val (chatVM, _) = vmCache.viewModels(hit.roomID)
                                sessionScope.launch { chatVM.beginChatSearch(query) }
                                shell.openChat(hit.roomID)
                            },
                            onSelectNumber = { hit ->
                                when (val opened = goToResolver.open(hit)) {
                                    is GoToNumberResolver.Opened.Message -> opened.text
                                    is GoToNumberResolver.Opened.Target -> {
                                        when (val target = opened.target) {
                                            is GoToTarget.Item -> shell.openItemFromSearch(target.itemID)
                                            is GoToTarget.Mission -> shell.openMission(target.missionID)
                                        }
                                        null
                                    }
                                }
                            },
                            onBack = null,
                            liveChats = allChats,
                            onSelectTracker = { hit ->
                                val num = hit.num
                                when (hit.kind) {
                                    // Through the resolver, as a number hit is: it puts the row on
                                    // this device first, and the detail page reads it from the store.
                                    TrackerSearchKind.ITEM, TrackerSearchKind.MISSION -> sessionScope.launch {
                                        val kind = if (hit.kind == TrackerSearchKind.ITEM) NumberKind.ITEM else NumberKind.MISSION
                                        val opened = num?.let { goToResolver.open(NumberHit(kind, it, hit.title, hit.id)) }
                                        when (val target = (opened as? GoToNumberResolver.Opened.Target)?.target) {
                                            is GoToTarget.Item -> shell.openItemFromSearch(target.itemID)
                                            is GoToTarget.Mission -> shell.openMission(target.missionID)
                                            // No number, or it could not be synced: open by id as before.
                                            null -> if (hit.kind == TrackerSearchKind.ITEM) shell.openItemFromSearch(hit.id)
                                                else shell.openMission(hit.id)
                                        }
                                    }
                                    TrackerSearchKind.MEMORY -> shell.openMemoryFromSearch(hit.name ?: hit.id)
                                    // Not asked for: this app has no project page.
                                    TrackerSearchKind.PROJECT -> Unit
                                }
                            },
                        )
                    }
                }

                // The Decisions tab (spec §3): its own graph, rooted at the list;
                // a tapped decision pushes item detail WITHIN this tab.
                navigation(route = AppTab.DECISIONS.route, startDestination = AppTab.DECISIONS.rootRoute) {
                    approvalKeysDestination(AppTab.DECISIONS)
                    composable(AppTab.DECISIONS.rootRoute) {
                        DecisionsScreen(
                            viewModel = decisionsVM,
                            originLabels = { deps.journalStore(session).conversationOriginLabels() },
                            onSelect = { shell.pushDecision(it) },
                            onOpenConversation = onOpenConversationFromDecisions,
                            rootGesture = rootSwipe,
                            approvalKeyPrompt = approvalKeyPrompt,
                            onSetUpApprovalKey = openApprovalKeys,
                            onSearchEverything = { text ->
                                tabSearchVM.query = text
                                sessionScope.launch { tabSearchVM.search() }
                                shell.selectTab(AppTab.SEARCH)
                            },
                        )
                    }
                    composable(
                        route = "${AppTab.DECISIONS.routePrefix}item/{itemID}",
                        arguments = listOf(navArgument("itemID") { type = NavType.StringType }),
                    ) { entry ->
                        val itemID = entry.arguments?.getString("itemID") ?: return@composable
                        ItemDetailRoute(
                            deps = deps, session = session, vmCache = vmCache, itemID = itemID,
                            onBack = { nav.popBackStack() },
                            onSetUpApprovalKey = openApprovalKeys,
                            onOpenConversation = onOpenConversationFromDecisions,
                            // A linked item pushes within the Decisions tab too, so
                            // Back returns to the decision the link was tapped in.
                            resolveItemLink = { num -> deps.trackerItemLinkOutcome(num, session) },
                            onOpenItem = { nav.pushItem(AppTab.DECISIONS.routePrefix, it) },
                            // For you hosts no mission page: the shell opens it on
                            // the Missions tab.
                            onOpenMission = { shell.pushMission(it) },
                        )
                    }
                }
            }
        }
    }

    val target = newChatTarget
    if (target != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = { newChatTarget = null; newChatStartOn = null }, sheetState = sheetState) {
            NewChatSheet(
                startOn = newChatStartOn,
                api = deps.agentRPCService(session),
                capacityCache = KeyValueBoxCapacityCache(session.userID, deps.preferences),
                prepareConversation = { id -> deps.prepareConversation(session, id) },
                onCreated = { convoID ->
                    newChatTarget = null
                    newChatStartOn = null
                    // "New coordinator chat…" assigns the new id first (and
                    // synchronously), so the open lands on the Coordinator tab.
                    if (target == NewChatTarget.COORDINATOR) shell.chooseCoordinator(convoID, persistCoordinator) else shell.openChat(convoID)
                },
                onCancel = { newChatTarget = null; newChatStartOn = null },
            )
        }
    }


    PinDialogsHost(pinsController, chats = allChats, isLoading = chatListVM.isLoading.collectAsStateWithLifecycle().value)

    trackerLinkMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { trackerLinkMessage = null },
            title = { Text("Tracker") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { trackerLinkMessage = null }) { Text("OK") } },
        )
    }

    coordinatorError?.let { message ->
        AlertDialog(
            onDismissRequest = { coordinatorError = null },
            title = { Text("Couldn't change the Coordinator") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { coordinatorError = null }) { Text("OK") } },
        )
    }

    if (showCoordinatorChooser) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val isLoading by chatListVM.isLoading.collectAsStateWithLifecycle()
        ModalBottomSheet(onDismissRequest = { showCoordinatorChooser = false }, sheetState = sheetState) {
            CoordinatorChooserSheet(
                chats = allChats,
                isLoading = isLoading,
                onPick = { id ->
                    showCoordinatorChooser = false
                    shell.chooseCoordinator(id, persistCoordinator)
                },
                onNewChat = {
                    showCoordinatorChooser = false
                    newChatTarget = NewChatTarget.COORDINATOR
                },
                onCancel = { showCoordinatorChooser = false },
            )
        }
    }

    // Approval keys: after every sign-in and launch, is this device's key
    // still attached to this sign-in? Then the confirm sheet, over whatever
    // is on screen, for every request that needs a signature.
    val approvals = remember(session.userID) { deps.approvalCenter(session) }
    LaunchedEffect(approvals) { approvals.refresh() }
}

/// Who asked for the New Chat sheet: the list (an ordinary chat) or the
/// coordinator chooser (the new chat becomes the coordinator).
private enum class NewChatTarget { CONVERSATIONS, COORDINATOR }

/// The bottom bar: Coordinator, Missions (until the journal is known NOT
/// to support it), Decisions and Conversations. The Decisions badge is the
/// app-wide awaiting-you count and the Missions badge the needs-you total
/// across open missions, both hidden at zero; the Coordinator badge is its
/// chat's needs-you count, else the chat-list unread rule as a dot.
@Composable
private fun AppTabBar(
    selected: AppTab,
    awaitingYouCount: Int,
    coordinatorHasUnread: Boolean,
    coordinatorNeedsYou: Int,
    missionsSupported: Boolean,
    missionsNeedsYou: Int,
    onSelect: (AppTab) -> Unit,
) {
    NavigationBar {
        AppShellNavigation.tabs(missionsSupported).forEach { tab ->
            NavigationBarItem(
                selected = tab == selected,
                onClick = { onSelect(tab) },
                label = { Text(tab.label, maxLines = 1, softWrap = false) },
                icon = {
                    val icon = when (tab) {
                        AppTab.COORDINATOR -> Icons.Filled.SupervisorAccount
                        AppTab.MISSIONS -> Icons.Filled.Layers
                        AppTab.CONVERSATIONS -> Icons.Filled.Forum
                        AppTab.DECISIONS -> Icons.Filled.CheckCircle
                        AppTab.SEARCH -> Icons.Filled.Search
                    }
                    when {
                        tab == AppTab.DECISIONS && awaitingYouCount > 0 ->
                            BadgedBox(badge = { Badge { Text(needsYouBadgeText(awaitingYouCount)) } }) {
                                Icon(icon, contentDescription = null)
                            }
                        tab == AppTab.MISSIONS && missionsNeedsYou > 0 ->
                            BadgedBox(badge = { Badge { Text(needsYouBadgeText(missionsNeedsYou)) } }) {
                                Icon(icon, contentDescription = null)
                            }
                        tab == AppTab.COORDINATOR && coordinatorNeedsYou > 0 ->
                            BadgedBox(badge = { Badge { Text(needsYouBadgeText(coordinatorNeedsYou)) } }) {
                                Icon(icon, contentDescription = null)
                            }
                        tab == AppTab.COORDINATOR && coordinatorHasUnread ->
                            BadgedBox(badge = { Badge() }) { Icon(icon, contentDescription = null) }
                        else -> Icon(icon, contentDescription = null)
                    }
                },
            )
        }
    }
}

/// One mission page, shared by the Missions tab and the chat tabs (a title
/// tap / milestone card pushes it on the chat's own stack) — same screen,
/// different "open conversation" rule. A fresh detail VM per page.
@Composable
private fun MissionDetailRoute(
    vmCache: ChatVMCache,
    missionID: String,
    onBack: () -> Unit,
    onOpenMilestone: (convoID: String, seq: Long) -> Unit,
    onOpenItem: (String) -> Unit,
    onOpenConversation: (String) -> Unit,
    projectTitle: suspend (String) -> String?,
    onOpenProject: (String) -> Unit,
    projectTargets: (suspend () -> List<Project>)? = null,
    moveToProject: suspend (String, String) -> Unit = { _, _ -> },
) {
    val viewModel = remember(missionID) { vmCache.missionDetailViewModel(missionID) }
    MissionDetailScreen(
        viewModel = viewModel,
        onBack = onBack,
        onOpenMilestone = onOpenMilestone,
        onOpenItem = onOpenItem,
        onOpenConversation = onOpenConversation,
        projectTitle = projectTitle,
        onOpenProject = onOpenProject,
        projectTargets = projectTargets,
        moveToProject = moveToProject,
    )
}

/// One item's thread, shared by the Conversations (`item/{itemID}`) and
/// Decisions (`decision/{itemID}`) graphs — same screen, different
/// "open conversation" rule.
@Composable
private fun ItemDetailRoute(
    deps: AppDependencies,
    session: UserSession,
    vmCache: ChatVMCache,
    itemID: String,
    onBack: () -> Unit,
    onOpenConversation: (String) -> Unit,
    /// `[#12](matron://item/12)` inside the body or a comment (apple #208):
    /// resolved through the session's store + sync …
    resolveItemLink: suspend (Int) -> TrackerItemLinkOutcome,
    /// … and pushed over this item WITHIN the hosting tab, so Back returns
    /// to the item the link was tapped in.
    onOpenItem: (String) -> Unit,
    /// Opens a mission page from the item's context block, by the hosting
    /// tab's rule ([AppShellNavigation.pushMission]).
    onOpenMission: (String) -> Unit,
    /// The conversation this item is shown inside, if any
    /// ([itemDetailHostConvoID]).
    currentConvoID: String? = null,
    /// The mission page this item was pushed over, if any
    /// ([itemDetailHostMissionID]): opening THAT mission pops back to it.
    currentMissionID: String? = null,
    /// Settings ▸ Approval keys, from the bridge's set-up notice.
    onSetUpApprovalKey: (() -> Unit)? = null,
) {
    val detailVM = remember(itemID) { vmCache.itemDetailViewModel(itemID) }
    val readMemory = remember(session.userID) { ItemReadMemory(deps.preferences) }
    ItemDetailScreen(
        viewModel = detailVM,
        media = deps.mediaService(session),
        serverURL = session.homeserverURL.toHttpUrl(),
        originLabel = { deps.journalStore(session).conversationOriginLabel(it) },
        readMemory = readMemory,
        onBack = onBack,
        onOpenConversation = onOpenConversation,
        resolveItemLink = resolveItemLink,
        onOpenItem = onOpenItem,
        currentConvoID = currentConvoID,
        missions = deps.journalStore(session),
        refreshMission = { id -> deps.missionsSync(session).refreshMission(id) },
        onOpenMission = { id -> if (id == currentMissionID) onBack() else onOpenMission(id) },
        onSetUpApprovalKey = onSetUpApprovalKey,
    )
}

/**
 * Routes a `chat/{convoID}` destination to the read-only [SubChatView] (subagent
 * child) or the full [ChatScreen]. The parent lookup is a suspend Room read on
 * Android, so a brief spinner covers it (iOS resolved it synchronously).
 */
@Composable
private fun ChatRoute(
    deps: AppDependencies,
    session: UserSession,
    convoID: String,
    vmCache: ChatVMCache,
    title: String,
    onBack: () -> Unit,
    onOpenChild: (String) -> Unit,
    onSwitchTo: (String) -> Unit,
    onOpenConversation: (String) -> Unit,
    /// Opens the conversation's tasks page (the tracker button in the top bar).
    onOpenItems: () -> Unit,
    /// Opens one item's thread from an inline marker card in the timeline
    /// (apple #186) — the same `item/{itemID}` route the tasks page pushes,
    /// under the hosting tab's prefix.
    onOpenItem: (String) -> Unit,
    /// Opens a mission page on this tab's stack: the title tap (this
    /// conversation's mission) and a tapped milestone card (apple #209).
    onOpenMission: (String) -> Unit,
    /// `false` at the Coordinator tab's root, where the chat IS the tab.
    showsBackButton: Boolean = true,
    /// Which agent box runs this session, or null when the user has fewer
    /// than two boxes. Threaded from the list's ChatSummary (same source as
    /// the row chip) so header and row can never disagree.
    boxName: String? = null,
    /// The `A:bc` tag halves + multi-agent room participants, threaded from
    /// the same ChatSummary so the in-chat header matches the row.
    sessionShort: String? = null,
    boxShort: String? = null,
    roomBoxNames: List<String> = emptyList(),
    roomBoxShorts: List<String> = emptyList(),
    /// The "⋮" menu's pin entries; null offers none (the Coordinator root).
    pinMenu: ChatPinMenu? = null,
    /// Opens a project from the mission line under the title.
    onOpenProject: ((String) -> Unit)? = null,
) {
    // `[#65](matron://item/65)` links in any message body (apple #208):
    // resolved through the session's store + sync, opened where an inline
    // item card opens it; a miss stays put and explains itself.
    //
    // Installed over the WHOLE route, not just the full-chat branch: a
    // sub-chat renders its bodies through the same [MarkdownText], so an
    // item link there is underlined, accent and tappable exactly like one
    // in the parent chat. With the host only on the [ChatScreen] branch the
    // tap found a null `LocalOpenTrackerItem` and was swallowed — a link
    // that looks live and does nothing, with no navigation and no miss
    // alert (Bugbot on #78). One install per destination, so the gate's
    // "last tap wins" rule spans the whole route, including the flip from
    // the full chat to the sub-chat presentation.
    TrackerItemLinkHost(
        resolve = { num -> deps.trackerItemLinkOutcome(num, session) },
        open = onOpenItem,
    ) { gatedOpenItem ->
        // Observed, not one-shot: the mirror can learn parent_convo_id AFTER this
        // route composes (convo_meta or a snapshot upsert), and the route must
        // switch to the read-only sub-chat presentation when it does (bugbot
        // "Sub-chat parent never refreshes"). Linkage is immutable once set, so
        // emissions only ever go null → parent.
        val lookup by produceState<ParentLookup?>(initialValue = null, convoID) {
            deps.parentConvoIDFlow(session, convoID).collect { value = ParentLookup(it) }
        }
        val resolved = lookup
        if (resolved == null) {
            LoadingScreen()
            return@TrackerItemLinkHost
        }
        val parent = resolved.parent
        if (parent != null) {
            val (chatVM, stripVM) = vmCache.subChatViewModels(convoID, parent)
            // No `onOpenItem` here: an inline item CARD stays tap-inert in a
            // sub-chat (apple #186's scope decision, [TimelineList]). Only
            // the body links this host serves navigate out of it.
            SubChatView(
                chatVM = chatVM,
                stripVM = stripVM,
                childID = convoID,
                fallbackTitle = "Subagent",
                onBack = onBack,
                // A coordinator that is itself a sub-chat (or learns its parent
                // later) is still the tab's root: no back control there either
                // (Apple hides it on the whole ChatDestinationView).
                showsBackButton = showsBackButton,
                onSwitchTo = onSwitchTo,
                onOpenConversation = onOpenConversation,
            )
        } else {
            val (chatVM, composerVM) = vmCache.viewModels(convoID)
            val stripVM = vmCache.stripViewModel(convoID)
            // The per-room items panel VM runs while the chat is open so the
            // top-bar badge is live; the generation guard keeps a stale
            // disposal (this route re-entered from the tasks page) from
            // cancelling the successor's observation.
            val itemsVM = remember(convoID) { vmCache.itemsPanelViewModel(convoID) }
            DisposableEffect(itemsVM) {
                itemsVM.start()
                val generation = itemsVM.observationGeneration
                onDispose { itemsVM.stop(generation) }
            }
            val needsYouCount by itemsVM.needsYouCount.collectAsStateWithLifecycle()
            val itemsSupported by itemsVM.isSupported.collectAsStateWithLifecycle()
            // Which mission this conversation belongs to (spec: Transcript and
            // title), derived locally from the mission cache — null until the
            // first missions refresh lands, which is exactly when the title-tap
            // affordance should appear. Keyed on convoID so a re-used route
            // never shows the previous room's mission for a frame.
            val missionID by produceState<String?>(initialValue = null, convoID) {
                // A reused route never keeps the previous room's mission (the
                // title tap would open it) while this room's is read.
                value = null
                deps.missionIDFlow(session, convoID).collect { value = it }
            }
            // The mission and project under the title: read when the room opens
            // and again whenever the cache says its mission changed.
            // Held per room: a reused route never shows the previous room's
            // line while this one's is read; a mission change in the same
            // room, or a failed read, keeps the old line until a new one lands.
            val missionLineState = remember(convoID) { mutableStateOf<ChatMissionLine?>(null) }
            LaunchedEffect(convoID, missionID) {
                // A failed read keeps the line already shown.
                deps.chatMissionLine(session, convoID).onSuccess { missionLineState.value = it }
            }
            val missionLine = missionLineState.value
            // The header's "Rooms · n": the agent-chat rooms this
            // conversation is in, live off the store while the chat shows.
            val roomsScope = rememberCoroutineScope()
            val roomsVM = remember(convoID) { deps.makeConversationRoomsViewModel(session, convoID, roomsScope) }
            DisposableEffect(roomsVM) {
                roomsVM.start()
                val generation = roomsVM.observationGeneration
                onDispose { roomsVM.stop(generation) }
            }
            val conversationRooms = remember(roomsVM) {
                ConversationRoomsHost(
                    rooms = roomsVM.rooms,
                    room = { roomID -> vmCache.viewModels(roomID).first to vmCache.stripViewModel(roomID) },
                    subagent = { childID, roomID -> vmCache.subChatViewModels(childID, roomID) },
                )
            }
            ChatScreen(
                chatVM = chatVM,
                composerVM = composerVM,
                stripVM = stripVM,
                chatTitle = title,
                boxName = boxName,
                sessionShort = sessionShort,
                boxShort = boxShort,
                roomBoxNames = roomBoxNames,
                roomBoxShorts = roomBoxShorts,
                onBack = onBack,
                onOpenChild = onOpenChild,
                onOpenConversation = onOpenConversation,
                onOpenItems = onOpenItems,
                showsBackButton = showsBackButton,
                itemsSupported = itemsSupported,
                needsYouCount = needsYouCount,
                // Through the host's gate, not straight to the route: a card
                // tap must supersede a link resolve still in flight.
                onOpenItem = gatedOpenItem,
                missionID = missionID,
                onOpenMission = onOpenMission,
                pinMenu = pinMenu,
                missionLine = missionLine,
                onOpenProject = onOpenProject,
                conversationRooms = conversationRooms,
                notify = remember(session.userID) { deps.notifySettings(session) },
                // Deferred: built when the browser sheet opens, on the sheet's own
                // scope, over the same store the sync engine writes (apple #142).
                mediaBrowser = { scope ->
                    MediaBrowserViewModel(
                        store = deps.journalStore(session),
                        convoID = convoID,
                        serverURL = session.homeserverURL.toHttpUrl(),
                        media = deps.mediaService(session),
                        scope = scope,
                    )
                },
            )
        }
    }
}

private data class ParentLookup(val parent: String?)

@Composable
private fun LoadingScreen() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

/**
 * Push, once per sign-in: asks for the notification permission where iOS
 * does (as the signed-in app first shows), then registers this phone's FCM
 * token and key with the journal. Only in builds with push set up; the
 * registration goes ahead whatever the answer, as on iOS, so turning
 * notifications on later in Android's settings needs nothing more.
 */
@Composable
private fun PushRegistrationEffect(deps: AppDependencies, session: UserSession) {
    if (!chat.matron.android.push.FirebasePush.isConfigured) return
    val context = deps.context
    val scope = rememberCoroutineScope()
    val permission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { scope.launch { deps.registerPush(session) } }
    LaunchedEffect(session.userID) {
        deps.pushNotifier.ensureChannels()
        val needsAsk = android.os.Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (needsAsk) permission.launch(android.Manifest.permission.POST_NOTIFICATIONS) else deps.registerPush(session)
    }
}
