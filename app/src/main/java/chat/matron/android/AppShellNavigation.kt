package chat.matron.android

import chat.matron.android.designsystem.ForYouCopy
import chat.matron.android.viewmodels.SubChatStripViewModel
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/// The bottom tabs (app shell, spec §3), left to right in the bar — and
/// `entries` order is the swipe order too ([AppShellNavigation.swipeRoot]).
/// The app opens on Conversations. [route] names the tab's nested
/// navigation graph; [rootRoute] its root destination (the only place the
/// bar shows); [routePrefix] prefixes the chat / tasks / item routes a tab
/// hosts on its own stack (the Coordinator tab keeps its own copies so a
/// sub-chat opened from the coordinator pushes there, not in Conversations).
///
/// Order (apple #209): Coordinator · Missions · For you · Conversations ·
/// Search. Search is always there: it reaches every other tab, and a hit
/// opens on the tab that owns it, so its own stack is only its root.
/// The For you tab keeps its old `DECISIONS` / `decisions` identifiers: only
/// what the user reads was renamed.
/// The Missions tab is in the bar only while the journal is known to
/// support `/missions` — see [AppShellNavigation.missionsSupported]. It is
/// labelled Projects: its root is the weekly projects timeline, with the
/// missions list pushed from its toolbar (and at the root on a journal too
/// old for the timeline). Its identifiers keep the old name, as For you's do.
enum class AppTab(val route: String, val rootRoute: String, val label: String, val routePrefix: String) {
    COORDINATOR("coordinator", "coordinator/root", "Coordinator", "coordinator/"),
    MISSIONS("missions", "missions/list", "Projects", "missions/"),
    DECISIONS("decisions", "decisions/list", ForYouCopy.TITLE, "decisions/"),
    CONVERSATIONS("conversations", "chats", "Chats", ""),
    SEARCH("searchtab", "searchtab/root", "Search", "searchtab/"),
}

/// The signed-in shell's navigation rules, ported from matron-apple's
/// `AppShellNavigation`. Apple's object IS the `NavigationStack` paths; on
/// Android the `NavController` owns the back stacks, so this class keeps a
/// mirror of them ([chatPath] / [decisionsPath] / [coordinatorPath] /
/// [missionsPath], fed by
/// [noteDestination] from the host's destination-changed listener) and
/// expresses every cross-tab rule as plain, testable state changes plus
/// [Host] commands the Compose shell executes on the controller. Tests
/// construct it without a host (or with a recording one) and set the paths
/// directly, as Apple's do.
///
/// Path values: a bare room id for a chat (Apple's `[String]` path, where
/// `ChatSummary.ID == String`), `item/<id>` for an item detail (Apple's
/// `ItemRoute.pathValue`), `mission/<id>` for a mission page, and the
/// unprefixed route for anything else
/// pushed on a stack (`items/<convo>`, `search`, `settings`, …).
class AppShellNavigation(var host: Host? = null) {

    /// What the shell does to the `NavController` for each rule below. Kept
    /// as an interface so the rules stay a pure function of this object.
    interface Host {
        /// Select [tab], restoring its saved stack (the idiomatic
        /// `saveState` / `restoreState` tab switch).
        fun switchTab(tab: AppTab)
        /// REPLACE the Conversations stack with [roomID] over the list.
        fun replaceChats(roomID: String)
        /// Push [roomID] on [tab]'s stack (Conversations or Coordinator).
        fun pushChat(tab: AppTab, roomID: String)
        /// Replace the chat on top of [tab]'s stack ([current]) with
        /// [sibling] — the sub-chat switcher's pop-then-push.
        fun replaceTopChat(tab: AppTab, current: String, sibling: String)
        /// Push item [itemID]'s detail on the Decisions stack.
        fun pushDecision(itemID: String)
        /// Push mission [missionID]'s page on [tab]'s stack — the Missions
        /// tab, or whichever chat tab a title tap / milestone card sat on.
        fun pushMission(tab: AppTab, missionID: String)
        /// REPLACE the Missions stack with [missionID]'s page over the list.
        fun replaceMissions(missionID: String)
        /// Push item [itemID]'s detail on the Missions stack.
        fun pushMissionItem(itemID: String)
        /// Push item [itemID]'s detail on [tab]'s stack — every tab hosts
        /// an item route under its own prefix.
        fun pushItem(tab: AppTab, itemID: String)
        /// Push the Memories list on the Missions stack (spec 2026-09-27).
        fun pushMemories()
        /// Push the missions list on the Missions stack (the Projects
        /// root's toolbar entry).
        fun pushMissionsList() = Unit
        /// Push [pathValue] (a route without the tab prefix, such as
        /// `project/<id>`) on the Missions stack.
        fun pushOnMissions(pathValue: String) = Unit
        /// REPLACE the Missions stack with [pathValue] over its root.
        fun replaceMissionsWith(pathValue: String) = Unit
        /// Push the editor for memory [name] — `null` = a new memory — on
        /// the Missions stack.
        fun pushMemory(name: String?)
        /// Pop [tab]'s stack back to its root.
        fun popToRoot(tab: AppTab)
        /// Pop the top [count] entries off the Conversations stack (a
        /// coordinator hand-off, see [redirectCoordinatorPush]).
        fun popChats(count: Int)

        /// Push Settings ▸ Approval keys on [tab]'s own stack, offering the
        /// set-up form ([APPROVAL_KEYS_ROUTE]).
        fun pushApprovalKeys(tab: AppTab) = Unit
    }

    private val _tab = MutableStateFlow(AppTab.CONVERSATIONS)
    val tab: StateFlow<AppTab> = _tab.asStateFlow()

    /// Conversations tab stack (see the class doc for the value shapes).
    var chatPath: List<String> = emptyList()
    /// Decisions tab stack: `item/<id>` values.
    var decisionsPath: List<String> = emptyList()
    /// The Search tab's stack; a hit hands off to its own tab, so it stays
    /// empty in practice.
    var searchPath: List<String> = emptyList()
    /// Coordinator tab stack: sub-chats and items opened from the
    /// coordinator push here, so back returns to it.
    var coordinatorPath: List<String> = emptyList()
    /// Missions tab stack: `mission/<id>` entries, plus `item/<id>` for an
    /// item opened from a mission page.
    var missionsPath: List<String> = emptyList()

    /// `false` once `GET /missions` has 404'd (set by the shell from
    /// `MissionsListViewModel.isSupported` through [missionsTabShown]);
    /// `true` while support is unknown or confirmed — the Missions tab is
    /// shown until proven unsupported, exactly as iOS's `AppShellView`
    /// (`isSupported != false`). Once `false` the tab is absent from the
    /// bar, so nothing may select its tag: the root swipe walks [tabs]
    /// rather than the unconditional `AppTab.entries`, [openMission]
    /// no-ops, and a selected Missions tab is walked back to Conversations
    /// the instant the flag flips false (apple #209 / #216). The clamp lives
    /// here, in the setter, so it is testable without a view.
    var missionsSupported: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (!value && _tab.value == AppTab.MISSIONS) selectTabInternal(AppTab.CONVERSATIONS)
        }

    /// The designated coordinator conversation, mirrored from
    /// `CoordinatorSetting` by the shell so the rules below can route to
    /// its tab. `null` when none is set. A change pops the Coordinator
    /// stack to its new root and evicts the chat from wherever else it is
    /// mounted (Bugbot, apple #197).
    var coordinatorConvoID: String? = null
        set(value) {
            if (field == value) return
            field = value
            if (coordinatorPath.isNotEmpty()) {
                coordinatorPath = emptyList()
                entryIDs.getValue(AppTab.COORDINATOR).clear()
                drivingController { host?.popToRoot(AppTab.COORDINATOR) }
            }
            redirectCoordinatorPush()
        }

    /// The controller's entry ids, parallel to each path, so a destination
    /// change can be told apart as a push (new id) or a pop (known id).
    private val entryIDs: MutableMap<AppTab, MutableList<String>> =
        AppTab.entries.associateWith { mutableListOf<String>() }.toMutableMap()

    /// The path value a rule below has just navigated to, per tab, so the
    /// mirror stays idempotent (Bugbot, #75): the rule updates the path
    /// FIRST and the controller then reports the same destination as a new
    /// entry — without this token [noteDestination] would append it a
    /// second time (`[id, id]`), the sole-open-chat check would stop
    /// matching, and a repeated `openChat` for the same room would remount
    /// the screen. A matching report binds the entry id to the existing
    /// top instead; the token is one-shot.
    private val expected: MutableMap<AppTab, String?> = mutableMapOf()

    /// Records [pathValue] as the destination the controller is about to
    /// report for [tab], then runs the host command that navigates there.
    private fun navigateExpecting(tab: AppTab, pathValue: String, command: () -> Unit) {
        expected[tab] = pathValue
        command()
    }

    /// Set while a rule drives the controller through pops whose end state
    /// the model has ALREADY applied ([redirectCoordinatorPush]'s eviction,
    /// [landOnCoordinatorRoot]): each pop — and the restore `popChats` may
    /// need first — re-enters [noteDestination], which would re-append the
    /// evicted room and re-run the redirect mid-mutation, over-popping the
    /// stack (Bugbot, #76). The mirror ignores reports while this is set;
    /// the tab switch that follows is outside the guard and reports normally.
    private var drivingController = false

    private inline fun drivingController(command: () -> Unit) {
        val outer = drivingController
        drivingController = true
        try {
            command()
        } finally {
            drivingController = outer
        }
    }

    /// Settings → Coordinator / the chooser: persist the choice, mirror it
    /// into these rules SYNCHRONOUSLY (Compose copies the persisted value in
    /// later — too late for the `openChat` that follows a pick, which would
    /// mount the room in Conversations first and only then evict it —
    /// Bugbot, #76), and evict the room from wherever it is mounted.
    fun assignCoordinator(convoID: String?, persist: (String?) -> Unit) {
        persist(convoID)
        coordinatorConvoID = convoID
    }

    /// A chooser pick: assign, then land on the Coordinator tab's root.
    fun chooseCoordinator(convoID: String, persist: (String?) -> Unit) {
        assignCoordinator(convoID, persist)
        openChat(convoID)
    }

    /// Open a top-level conversation by REPLACING the whole Conversations
    /// path, never appending: notification taps, search results and
    /// auto-opened new conversations used to stack chat-on-chat. Back from
    /// a conversation always returns to the chat list.
    /// No-op on the path when the target is already the sole open chat.
    /// The coordinator has its own tab (spec §5b) and is never mounted in
    /// Conversations as well.
    fun openChat(roomID: String) {
        if (roomID == coordinatorConvoID) {
            landOnCoordinatorRoot()
            return
        }
        selectTabInternal(AppTab.CONVERSATIONS)
        if (chatPath != listOf(roomID)) {
            chatPath = listOf(roomID)
            navigateExpecting(AppTab.CONVERSATIONS, roomID) { host?.replaceChats(roomID) }
        }
    }

    /// "Open conversation" from a Decisions row or its detail: switch to
    /// Conversations first, then push, in that order so the push lands in
    /// the visible stack (spec §3). The Decisions stack is left where it was.
    fun openConversationFromDecisions(convoID: String) = handOffToConversations(convoID)

    /// "Open the conversation" from a Missions row, a milestone or a
    /// mission page's conversation list: the same hand-off, so the two
    /// entry points cannot drift on the coordinator special case.
    fun openConversationFromMissions(convoID: String) = handOffToConversations(convoID)

    /// Open a mission from anywhere: select the tab and REPLACE its stack,
    /// so the page is never stacked on a stale copy of itself. No-op on an
    /// old journal that has no Missions tab to select.
    fun openMission(missionID: String) {
        if (!missionsSupported) return
        selectTabInternal(AppTab.MISSIONS)
        val value = missionRoute(missionID)
        if (missionsPath != listOf(value)) {
            missionsPath = listOf(value)
            navigateExpecting(AppTab.MISSIONS, value) { host?.replaceMissions(missionID) }
        }
    }

    /// Push a mission page on the SELECTED tab's stack — a Missions row, a
    /// chat's title tap, a milestone card (apple #209, `ChatView.pushMission`).
    /// Idempotent for the mission already on top: a double title tap or a
    /// second card tap for the same mission must not stack two identical
    /// pages. From Decisions or Search (which host no mission page) it opens
    /// the mission on the Missions tab.
    fun pushMission(missionID: String) {
        val current = _tab.value
        if (current == AppTab.DECISIONS || current == AppTab.SEARCH) {
            openMission(missionID)
            return
        }
        val value = missionRoute(missionID)
        if (path(current).lastOrNull() == value) return
        setPath(current, path(current) + value)
        navigateExpecting(current, value) { host?.pushMission(current, missionID) }
    }

    /// Push the Memories list on the Missions stack (the tab's toolbar
    /// entry, spec 2026-09-27 memories). Idempotent for a list already on
    /// top. Never changes the tab.
    fun openMemories() {
        if (missionsPath.lastOrNull() == MEMORIES_ROUTE) return
        missionsPath = missionsPath + MEMORIES_ROUTE
        navigateExpecting(AppTab.MISSIONS, MEMORIES_ROUTE) { host?.pushMemories() }
    }

    /// Push the missions list on the Missions stack (the Projects root's
    /// toolbar entry). Idempotent for a list already on top. Never changes
    /// the tab.
    fun openMissionsList() {
        if (missionsPath.lastOrNull() == MISSIONS_LIST_ROUTE) return
        missionsPath = missionsPath + MISSIONS_LIST_ROUTE
        navigateExpecting(AppTab.MISSIONS, MISSIONS_LIST_ROUTE) { host?.pushMissionsList() }
    }

    /// Open a project's page: pushed on the Projects stack when that tab is
    /// showing (a card, a list row), otherwise the tab is selected and its
    /// stack REPLACED with the page (a mission page's project chip on a chat
    /// tab), as [openMission] does. Idempotent for the page already on top.
    /// No-op on a journal with no Projects tab.
    fun openProject(projectID: String) {
        if (!missionsSupported) return
        val value = projectRoute(projectID)
        if (_tab.value != AppTab.MISSIONS) {
            selectTabInternal(AppTab.MISSIONS)
            if (missionsPath != listOf(value)) {
                missionsPath = listOf(value)
                navigateExpecting(AppTab.MISSIONS, value) { host?.replaceMissionsWith(value) }
            }
            return
        }
        pushOnMissions(value)
    }

    /// Push one section of a project's page (its history, missions or
    /// files) on the Projects stack. Idempotent for the section on top.
    fun openProjectSection(projectID: String, section: String) = pushOnMissions(projectSectionRoute(projectID, section))

    /// Push one of the timeline's lists ([list] is `projects`, `quiet`,
    /// `long` or `finished`) on the Projects stack. Idempotent for the list
    /// on top.
    fun openTimelineList(list: String) = pushOnMissions(timelineListRoute(list))

    private fun pushOnMissions(value: String) {
        if (missionsPath.lastOrNull() == value) return
        missionsPath = missionsPath + value
        navigateExpecting(AppTab.MISSIONS, value) { host?.pushOnMissions(value) }
    }

    /// Push the editor for one memory (`null` = new) on the Missions stack.
    fun pushMemory(name: String?) {
        val value = memoryRoute(name)
        if (missionsPath.lastOrNull() == value) return
        missionsPath = missionsPath + value
        navigateExpecting(AppTab.MISSIONS, value) { host?.pushMemory(name) }
    }

    /// Push an item's detail on the Missions stack (a mission page's open
    /// item). Never changes the tab.
    fun pushMissionItem(itemID: String) {
        val value = itemRoute(itemID)
        // Same guard as `pushDecision`: the controller's own push no-ops
        // for the item already on top, so the mirror must not grow nor a
        // token dangle (Bugbot, #79).
        if (missionsPath.lastOrNull() == value) return
        missionsPath = missionsPath + value
        navigateExpecting(AppTab.MISSIONS, value) { host?.pushMissionItem(itemID) }
    }

    /// Open an item from a shareable link — tapped in a message or an item
    /// body, or arriving from outside the app: push it on the SELECTED
    /// tab's stack, so Back returns to wherever the link was. Never changes
    /// the tab. Idempotent for the item already on top, like [pushDecision].
    fun openItem(itemID: String) {
        val tab = _tab.value
        // The Search stack is only its root: an item opens on For you, as a hit does.
        if (tab == AppTab.SEARCH) {
            openItemFromSearch(itemID)
            return
        }
        val value = itemRoute(itemID)
        if (path(tab).lastOrNull() == value) return
        setPath(tab, path(tab) + value)
        navigateExpecting(tab, value) { host?.pushItem(tab, itemID) }
    }

    private fun handOffToConversations(convoID: String) {
        if (convoID == coordinatorConvoID) {
            landOnCoordinatorRoot()
            return
        }
        selectTabInternal(AppTab.CONVERSATIONS)
        if (chatPath.lastOrNull() != convoID) {
            chatPath = chatPath + convoID
            navigateExpecting(AppTab.CONVERSATIONS, convoID) { host?.pushChat(AppTab.CONVERSATIONS, convoID) }
        }
    }

    /// Push a chat on the SELECTED tab's stack (a sub-chat from the strip,
    /// a spawn card's Open, an item detail's origin link): Apple's
    /// `push(_:on:)`. Idempotent for the chat already on top. The
    /// coordinator id is redirected on the way in (never stored, never
    /// mounted for a frame — Bugbot, apple #197): on its own tab that is a
    /// pop to the root, elsewhere a hand-off to the tab. From Decisions a
    /// chat push means "open the conversation" (spec §3).
    fun pushChat(roomID: String) {
        val current = _tab.value
        if (roomID == coordinatorConvoID) {
            landOnCoordinatorRoot()
            return
        }
        if (current == AppTab.DECISIONS) {
            openConversationFromDecisions(roomID)
            return
        }
        // The Search stack is only its root: a chat opens on Conversations.
        if (current == AppTab.SEARCH) {
            openChat(roomID)
            return
        }
        if (path(current).lastOrNull() == roomID) return
        setPath(current, path(current) + roomID)
        navigateExpecting(current, roomID) { host?.pushChat(current, roomID) }
    }

    /// The sub-chat switcher (mini-header menu, subtask card): move the
    /// viewer from [childID] to its sibling [siblingID] WITHOUT growing the
    /// stack — `SubChatStripViewModel.pathReplacingCurrentChild`'s rule on
    /// the selected tab. When the child is the stack's top it is replaced
    /// in place; when it is not on the stack at all — the coordinator chat
    /// at its tab's root, which cannot be replaced — the sibling is pushed
    /// once, so back returns to the coordinator and the pushed sibling's
    /// own switches replace from there (Bugbot, #76; Apple's root switch
    /// is a no-op — a dead menu — so this is the Android deviation).
    /// Switching to the coordinator itself lands on its root.
    fun switchSubChat(childID: String, siblingID: String) {
        if (siblingID == childID) return
        if (siblingID == coordinatorConvoID) {
            landOnCoordinatorRoot()
            return
        }
        val tab = _tab.value
        val current = path(tab)
        if (current.lastOrNull() != childID) {
            pushChat(siblingID)
            return
        }
        val replaced = SubChatStripViewModel.pathReplacingCurrentChild(current, childID, siblingID) ?: return
        setPath(tab, replaced)
        navigateExpecting(tab, siblingID) { host?.replaceTopChat(tab, childID, siblingID) }
    }

    /// Push an item's detail on the Decisions stack. Never changes the tab.
    /// Idempotent for the item already on top, decided HERE like [pushChat]
    /// — before the mirror grows and before the one-shot expectation is
    /// set — so a double tap on a Decisions row cannot leave the path with
    /// an entry the controller (whose own push no-ops for the same item)
    /// never has, nor a dangling token that would swallow the next genuine
    /// report of that value (Bugbot on #78).
    fun pushDecision(itemID: String) {
        val value = itemRoute(itemID)
        if (decisionsPath.lastOrNull() == value) return
        decisionsPath = decisionsPath + value
        navigateExpecting(AppTab.DECISIONS, value) { host?.pushDecision(itemID) }
    }

    /// Settings ▸ Approval keys from the For you set-up card or the bridge's
    /// set-up notice: pushed on the SELECTED tab's stack (every tab that can
    /// show the card or the notice hosts its own copy of the screen), so
    /// Back returns to where the button was and the bar keeps its tab.
    /// Search hosts no items; from there it opens on For you, as an item
    /// hit does. Idempotent for the screen already on top.
    fun pushApprovalKeys() {
        val tab = if (_tab.value == AppTab.SEARCH) AppTab.DECISIONS else _tab.value
        selectTabInternal(tab)
        if (path(tab).lastOrNull() == APPROVAL_KEYS_ROUTE) return
        setPath(tab, path(tab) + APPROVAL_KEYS_ROUTE)
        navigateExpecting(tab, APPROVAL_KEYS_ROUTE) { host?.pushApprovalKeys(tab) }
    }

    /// A Search tab hit on an item: it opens on For you, where items live,
    /// so Back returns to that list rather than to the search.
    fun openItemFromSearch(itemID: String) {
        selectTabInternal(AppTab.DECISIONS)
        pushDecision(itemID)
    }

    /// A Search tab hit on a memory: its editor, on the Missions tab that
    /// hosts the Memories list. No-op on a journal with no Missions tab.
    fun openMemoryFromSearch(name: String) {
        if (!missionsSupported) return
        selectTabInternal(AppTab.MISSIONS)
        pushMemory(name)
    }

    /// Chat-list rows and origin links can land the coordinator on the
    /// Conversations stack, or a second copy over the Coordinator root:
    /// cut the stack back to just below it and hand off to its tab instead
    /// of mounting it twice (Bugbot, apple #197 — the entries beneath stay,
    /// so back in Conversations is unchanged). Returns whether anything
    /// moved. Runs after every mirrored destination change and on a
    /// setting change.
    fun redirectCoordinatorPush(): Boolean {
        val coordinator = coordinatorConvoID ?: return false
        var moved = false
        if (coordinatorPath.contains(coordinator)) {
            coordinatorPath = emptyList()
            entryIDs.getValue(AppTab.COORDINATOR).clear()
            drivingController { host?.popToRoot(AppTab.COORDINATOR) }
            moved = true
        }
        val index = chatPath.indexOf(coordinator)
        if (index >= 0) {
            val count = chatPath.size - index
            chatPath = chatPath.take(index)
            entryIDs.getValue(AppTab.CONVERSATIONS).let { ids -> while (ids.size > index) ids.removeAt(ids.size - 1) }
            drivingController { host?.popChats(count) }
            _tab.value = AppTab.COORDINATOR
            host?.switchTab(AppTab.COORDINATOR)
            moved = true
        }
        return moved
    }

    /// A bar tap: select [tab], or pop the already-selected tab to its root
    /// (the SwiftUI default for a `NavigationStack` tab).
    fun selectTab(tab: AppTab) {
        if (tab == _tab.value) {
            if (!isAtRoot) host?.popToRoot(tab)
            return
        }
        selectTabInternal(tab)
    }

    /// Whether the selected tab is showing its root (nothing pushed).
    val isAtRoot: Boolean
        get() = path(_tab.value).isEmpty()

    /// Swipe between the tabs' root lists. A mostly
    /// horizontal drag past 80dp at a tab's ROOT moves one tab in bar order
    /// (left = next, right = previous). Deeper in a stack the chat and the
    /// item detail own horizontal drags, so a non-empty path ignores it.
    /// Returns whether the tab changed.
    fun swipeRoot(dx: Float, dy: Float): Boolean {
        if (!isAtRoot || abs(dx) <= SWIPE_THRESHOLD_DP || abs(dx) <= abs(dy)) return false
        // Search is reached from the bar only: its field owns horizontal drags,
        // and a swipe could not lead back out of it.
        val tabs = tabs(missionsSupported).filter { it != AppTab.SEARCH }
        val index = tabs.indexOf(_tab.value)
        if (index < 0) return false
        val next = if (dx < 0) index + 1 else index - 1
        if (next !in tabs.indices) return false
        selectTabInternal(tabs[next])
        return true
    }

    /// Host feedback: the controller's current destination changed. [tab]
    /// is the graph it belongs to, [entryID] the controller's back-stack
    /// entry id and [pathValue] the value to mirror — `null` for a tab's
    /// root, which empties that tab's path. A known entry id is a pop
    /// (truncate after it); a new one is a push (append). The tab follows
    /// the destination so a system back out of Decisions into
    /// Conversations reselects the right item in the bar. A coordinator
    /// landing anywhere it should not is redirected as a backstop.
    fun noteDestination(tab: AppTab, entryID: String, pathValue: String?) {
        if (drivingController) return
        _tab.value = tab
        val ids = entryIDs.getValue(tab)
        if (pathValue == null) {
            ids.clear()
            setPath(tab, emptyList())
            return
        }
        val current = path(tab)
        val index = ids.indexOf(entryID)
        val pending = expected.remove(tab)
        when {
            index >= 0 && index < current.size -> {
                while (ids.size > index + 1) ids.removeAt(ids.size - 1)
                setPath(tab, current.take(index + 1))
            }
            pending != null && pending == pathValue && pathValue == current.lastOrNull() -> {
                // The rule already put this value on top; bind the entry id
                // to it rather than appending a duplicate.
                while (ids.size > current.size - 1) ids.removeAt(ids.size - 1)
                ids.add(entryID)
            }
            else -> {
                ids.add(entryID)
                setPath(tab, current + pathValue)
            }
        }
        redirectCoordinatorPush()
    }

    private fun landOnCoordinatorRoot() {
        if (coordinatorPath.isNotEmpty()) {
            coordinatorPath = emptyList()
            entryIDs.getValue(AppTab.COORDINATOR).clear()
            drivingController { host?.popToRoot(AppTab.COORDINATOR) }
        }
        selectTabInternal(AppTab.COORDINATOR)
    }

    private fun selectTabInternal(tab: AppTab) {
        if (_tab.value == tab) return
        _tab.value = tab
        host?.switchTab(tab)
    }

    private fun path(tab: AppTab): List<String> = when (tab) {
        AppTab.COORDINATOR -> coordinatorPath
        AppTab.MISSIONS -> missionsPath
        AppTab.CONVERSATIONS -> chatPath
        AppTab.DECISIONS -> decisionsPath
        AppTab.SEARCH -> searchPath
    }

    private fun setPath(tab: AppTab, value: List<String>) {
        when (tab) {
            AppTab.COORDINATOR -> coordinatorPath = value
            AppTab.MISSIONS -> missionsPath = value
            AppTab.CONVERSATIONS -> chatPath = value
            AppTab.DECISIONS -> decisionsPath = value
            AppTab.SEARCH -> searchPath = value
        }
    }

    companion object {
        /// Apple's 80pt, in dp.
        const val SWIPE_THRESHOLD_DP = 80f

        /// Apple's `ItemRoute.pathValue`.
        fun itemRoute(itemID: String): String = "item/$itemID"

        /// A project's page, and one section of it, on the Projects stack.
        fun projectRoute(projectID: String): String = "project/$projectID"
        fun projectSectionRoute(projectID: String, section: String): String = "project/$projectID/$section"
        fun timelineListRoute(list: String): String = "timeline/$list"

        /// Apple's `MissionRoute.pathValue`.
        fun missionRoute(missionID: String): String = "mission/$missionID"

        /// The Memories list's path value on the Missions stack, and the
        /// editor's (`memory/<name>`, or `memory/__new` for a new memory:
        /// the sentinel carries an underscore, which a memory name can
        /// never hold, so no real memory is ever mistaken for the form).
        const val MEMORIES_ROUTE = "memories"
        /// The missions list's path value on the Missions stack, under the
        /// Projects timeline.
        const val MISSIONS_LIST_ROUTE = "missionlist"
        const val NEW_MEMORY_SEGMENT = "__new"
        fun memoryRoute(name: String?): String = "memory/${name ?: NEW_MEMORY_SEGMENT}"

        /// Settings ▸ Approval keys' path value on any tab's stack. Its
        /// route also carries `?setUp=`, which the mirror leaves out.
        const val APPROVAL_KEYS_ROUTE = "approval-keys"

        /// Apple's `missionsVM.isSupported != false`: the tri-state support
        /// flag as the bar reads it — unknown (`null`) and confirmed (`true`)
        /// both show the Missions tab; only a 404 (`false`) hides it.
        fun missionsTabShown(isSupported: Boolean?): Boolean = isSupported != false

        /// The tabs actually in the bar for a given support state — the same
        /// set the shell's `NavigationBar` renders, in bar (and swipe) order.
        fun tabs(missionsSupported: Boolean): List<AppTab> =
            if (missionsSupported) AppTab.entries else AppTab.entries.filter { it != AppTab.MISSIONS }

        /// The path value a `NavController` destination mirrors to
        /// ([noteDestination]), from its route pattern and argument lookup:
        /// `null` for a tab root, the bare room id for a chat, `item/<id>`
        /// for an item-detail route on any tab, and the (tab-prefix-free)
        /// route with its argument filled in for everything else.
        fun pathValue(route: String?, argument: (String) -> String?): String? {
            if (route == null || AppTab.entries.any { it.rootRoute == route }) return null
            // Optional query arguments (`approval-keys?setUp={setUp}`) are
            // how a screen is opened, not where it is: left out of the path.
            val path = route.substringBefore('?')
            val bare = AppTab.entries.firstOrNull { it.routePrefix.isNotEmpty() && path.startsWith(it.routePrefix) }
                ?.let { path.removePrefix(it.routePrefix) } ?: path
            return when (bare) {
                "chat/{convoID}" -> argument("convoID")
                "item/{itemID}" -> argument("itemID")?.let(::itemRoute)
                "mission/{missionID}" -> argument("missionID")?.let(::missionRoute)
                else -> Regex("\\{([^}]+)\\}").replace(bare) { m -> argument(m.groupValues[1]) ?: m.value }
            }
        }
    }
}
