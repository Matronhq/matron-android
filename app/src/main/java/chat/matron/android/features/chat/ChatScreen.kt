package chat.matron.android.features.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.platform.testTag
import chat.matron.android.models.ConversationRoom
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.PushPin
import chat.matron.android.features.pins.ChatPinMenu
import chat.matron.android.viewmodels.NotifySettingsStore
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.matron.android.chat.SessionTag
import chat.matron.android.chat.TimelineItem
import chat.matron.android.designsystem.NeedsYouBadge
import chat.matron.android.designsystem.SessionTagText
import chat.matron.android.journal.AgentChatDecision
import chat.matron.android.designsystem.ActivityIndicatorRow
import chat.matron.android.designsystem.AttachmentFullscreenViewer
import chat.matron.android.designsystem.MarkdownPreviewState
import chat.matron.android.designsystem.rememberAttachmentSaver
import chat.matron.android.chat.MediaFetchOutcome
import chat.matron.android.designsystem.MarkdownPreviewTarget
import chat.matron.android.designsystem.ChatSearchBar
import chat.matron.android.designsystem.ImageGallery
import chat.matron.android.designsystem.ChatMissionLine
import chat.matron.android.designsystem.ChatMissionLineView
import kotlinx.coroutines.CancellationException
import chat.matron.android.designsystem.CompactContextBanner
import chat.matron.android.designsystem.DateSeparator
import chat.matron.android.designsystem.DateSeparatorLabel
import chat.matron.android.designsystem.EmptyChatPlaceholder
import chat.matron.android.designsystem.JumpToBottomButton
import chat.matron.android.designsystem.MatronTimelineBackground
import chat.matron.android.designsystem.PaginatingHeader
import chat.matron.android.designsystem.ChatTopTrailingControls
import chat.matron.android.designsystem.RoomsChip
import chat.matron.android.designsystem.chatTopTrailingShowsJump
import chat.matron.android.designsystem.SubtaskLinkCard
import chat.matron.android.designsystem.TimelineLoadingIndicator
import chat.matron.android.designsystem.UsageMetersFormat
import chat.matron.android.designsystem.shouldShowCompactHeader
import chat.matron.android.viewmodels.ChatViewModel
import chat.matron.android.viewmodels.ComposerViewModel
import chat.matron.android.viewmodels.MediaBrowserViewModel
import chat.matron.android.viewmodels.SubChatStripViewModel
import chat.matron.android.viewmodels.TimelineRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Full chat screen. Ports Features/Chat/ChatView.swift: the timeline (windowed
 * rows via [TimelineList]) above a [ComposerView], a running-subagent strip, and
 * a session-status sheet (context gauge, usage bars, this chat's subagents). The
 * elaborate iOS scroll-anchoring machinery has no Compose analogue — a
 * [LazyListState] keeps the tail pinned and drives near-top backward pagination.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    chatVM: ChatViewModel,
    composerVM: ComposerViewModel,
    stripVM: SubChatStripViewModel,
    chatTitle: String,
    onBack: () -> Unit,
    onOpenChild: (String) -> Unit,
    /// Opens a spawned session's room from an agent-spawn card or its
    /// `SpawnOutcomeRow` — the nav host's `prepareConversation` → `navigate`
    /// callback (`MainActivity.openConversationCallback`).
    onOpenConversation: (String) -> Unit,
    /// Which agent box runs this session, or null when the user has fewer
    /// than two boxes. Threaded from the list's ChatSummary (same source as
    /// the row chip) so header and row can never disagree.
    boxName: String? = null,
    /// The `A:bc` tag halves, threaded from the list summary like [boxName]
    /// (see ChatSummary.sessionShort / .boxShort). Composed ahead of the
    /// title so the in-chat header matches the row.
    sessionShort: String? = null,
    boxShort: String? = null,
    /// Multi-agent room participants (ChatSummary.roomBoxNames /
    /// .roomBoxShorts, parallel arrays), threaded like the halves above so
    /// a room's header shows the same colored `A↔B` tag as its row.
    roomBoxNames: List<String> = emptyList(),
    roomBoxShorts: List<String> = emptyList(),
    /// Builds the media & links browser's VM when its sheet opens (deferred,
    /// like the iOS sheet's `.task` construction — the store queries only run
    /// for users who open the browser). `null` (previews/tests) hides the
    /// toolbar button. Port of apple #142's ChatView toolbar + sheet.
    mediaBrowser: ((CoroutineScope) -> MediaBrowserViewModel)? = null,
    /// Opens this conversation's tasks page (the task & decision tracker,
    /// apple #185 / #194). `null` (previews/tests) hides the top-bar button;
    /// [itemsSupported] false (a journal predating the tracker 404'd on
    /// `GET /items`) hides it too. [needsYouCount] is the button's badge —
    /// open items in THIS chat awaiting the user.
    onOpenItems: (() -> Unit)? = null,
    /// `false` at the Coordinator tab's root (apple #197): that chat IS the
    /// tab, full screen with no back button — the bottom bar is the way out.
    showsBackButton: Boolean = true,
    itemsSupported: Boolean = true,
    needsYouCount: Int = 0,
    /// Opens one tracker item's thread (the `item/{itemID}` route) from an
    /// inline marker card in the timeline (apple #186). `null`
    /// (previews/tests) leaves the cards tap-inert.
    onOpenItem: ((String) -> Unit)? = null,
    /// Which mission this conversation belongs to (spec: Transcript and
    /// title), derived locally from the mission cache — `null` until the
    /// first missions refresh lands, which is exactly when the title-tap
    /// affordance should appear. With no mission the title is not a button.
    missionID: String? = null,
    /// Opens a mission page: the title tap (this conversation's mission)
    /// and a tapped milestone card / mission notice in the timeline (apple
    /// #209). `null` (previews/tests) leaves both inert.
    onOpenMission: ((String) -> Unit)? = null,
    /// Pin… / Move pin… / Unpin in the "⋮" menu (journal pinned desk
    /// chats). `null` — a journal without pins, previews — offers none.
    pinMenu: ChatPinMenu? = null,
    /// The mission (and its project) under the title; null draws no line.
    missionLine: ChatMissionLine? = null,
    /// Opens the project named on [missionLine].
    onOpenProject: ((String) -> Unit)? = null,
    /// The agent-chat rooms this conversation is in: the header's
    /// "Rooms · n" chip and the sheet it opens. `null` (previews/tests)
    /// offers no chip.
    conversationRooms: ConversationRoomsHost? = null,
    /// The "⋮" menu's Notifications entry (this chat's own level and mute).
    /// `null` (previews/tests) offers none.
    notify: NotifySettingsStore? = null,
) {
    val error by chatVM.error.collectAsStateWithLifecycle()
    val isFetchingLatest by chatVM.isFetchingLatest.collectAsStateWithLifecycle()
    val chatSearch by chatVM.chatSearch.collectAsStateWithLifecycle()
    val chatSearchScope = rememberCoroutineScope()
    val children by stripVM.children.collectAsStateWithLifecycle()
    val runningChildren by stripVM.runningChildren.collectAsStateWithLifecycle()
    val activityLabel by chatVM.activityLabel.collectAsStateWithLifecycle()
    val isTurnRunning by chatVM.isTurnRunning.collectAsStateWithLifecycle()
    val sessionStatus by chatVM.sessionStatus.collectAsStateWithLifecycle()

    var showSessionStatus by remember { mutableStateOf(false) }
    var showRoomsSheet by remember { mutableStateOf(false) }
    val noRooms = remember { MutableStateFlow(emptyList<ConversationRoom>()) }
    val conversationRoomList by (conversationRooms?.rooms ?: noRooms).collectAsStateWithLifecycle()
    var showMediaBrowser by remember { mutableStateOf(false) }
    var showSwitcher by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var notifyMenuOpen by remember { mutableStateOf(false) }
    // The Notifications submenu opens a frame after the overflow menu closes,
    // so the closing popup's outside-tap or focus loss can't dismiss it.
    var notifyMenuRequested by remember { mutableStateOf(false) }
    LaunchedEffect(notifyMenuRequested) {
        if (!notifyMenuRequested) return@LaunchedEffect
        androidx.compose.runtime.withFrameNanos { }
        notifyMenuOpen = true
        notifyMenuRequested = false
    }
    var previewModel by remember { mutableStateOf<Any?>(null) }
    val compactScope = rememberCoroutineScope()
    // The gallery a timeline tap opens: every image in the conversation,
    // oldest → newest (so swipe-left means "newer", matching the direction
    // the timeline reads), starting at the tapped one. Built from the same
    // store mapping the media browser uses, so it covers the whole
    // conversation rather than the loaded scrollback window; with no
    // browser factory, or a URL the store doesn't hold yet (an outgoing image
    // still uploading), the viewer falls back to just the tapped image
    // (apple #175).
    var previewGallery by remember { mutableStateOf<ImageGallery?>(null) }
    LaunchedEffect(previewModel) {
        val tapped = previewModel
        if (tapped == null) { previewGallery = null; return@LaunchedEffect }
        val image = tapped as? TappedImage ?: run { previewGallery = ImageGallery.single(tapped); return@LaunchedEffect }
        // The tapped image opens on the SAME frame as the tap; the full
        // gallery swaps in underneath once the store has answered (Bugbot).
        previewGallery = ImageGallery.single(image.model, image.name)
        val browser = mediaBrowser?.invoke(compactScope)
        val stored = if (browser == null || image.url == null) {
            emptyList()
        } else {
            try {
                browser.imageEntries()
            } catch (cancel: CancellationException) {
                // A superseding tap or a screen exit: this build is stale
                // and must not land at all.
                throw cancel
            } catch (_: Throwable) {
                emptyList()
            }
        }
        val entries = stored.asReversed().map { ImageGallery.Entry(it.id.toString(), it.url, it.expired, it.name) }
        val start = entries.indexOfFirst { it.url == image.url }
        if (browser != null && start >= 0) {
            previewGallery = ImageGallery(entries, start, image.model) { url ->
                // The timeline may already hold this neighbour's bytes.
                chatVM.resolvedImage(url) ?: browser.openMedia(url)
            }
        }
    }

    ChatLifecycle(chatVM, stripVM)

    Scaffold(
        topBar = {
            TopAppBar(
                // Under the title, "box · ~/workdir" in small text — which
                // machine and folder this session lives on, readable without
                // opening the info sheet (apple #150). Box comes from the
                // list summary (same gate as the row chip); the path arrives
                // with the first session-status frame, home-abbreviated like
                // the info sheet.
                // Tappable title → this conversation's mission (spec:
                // Transcript and title, apple #209). This replaced the
                // summaries TOC sheet; with no mission the title is not a
                // button — same content, just inert.
                title = {
                    ChatHeaderTitle(
                        chatTitle = chatTitle, boxName = boxName, sessionShort = sessionShort, boxShort = boxShort,
                        roomBoxNames = roomBoxNames, roomBoxShorts = roomBoxShorts, workdir = sessionStatus?.workdir,
                        missionID = missionID, onOpenMission = onOpenMission, missionLine = missionLine, onOpenProject = onOpenProject,
                        roomCount = if (conversationRooms != null) conversationRoomList.size else 0,
                        onOpenRooms = { showRoomsSheet = true },
                    )
                },
                navigationIcon = {
                    if (showsBackButton) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                actions = {
                    // The tracker button stays outside the ellipsis menu: its
                    // needs-you badge is the whole point (the agent is
                    // waiting on you), and a badge inside a menu is invisible.
                    if (onOpenItems != null && itemsSupported) {
                        Box {
                            IconButton(onClick = onOpenItems) {
                                Icon(Icons.Filled.Checklist, contentDescription = "Tasks")
                            }
                            NeedsYouBadge(
                                count = needsYouCount,
                                modifier = Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 2.dp),
                            )
                        }
                    }
                    // One ellipsis menu instead of a row of icon buttons —
                    // trailing icons squeezed the title down to a few
                    // characters (apple #150). The sub-chats section that
                    // used to lead this menu now lives in the Session Info
                    // sheet (apple #189: the toolbar carried
                    // too many items and the subagents menu is rarely used).
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "Chat options")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        // Apple's photo.on.rectangle.angled toolbar button lives
                        // in the single ellipsis menu here (apple #142 + #150).
                        if (mediaBrowser != null) {
                            DropdownMenuItem(
                                text = { Text("Media, files & links") },
                                leadingIcon = { Icon(Icons.Outlined.PhotoLibrary, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    showMediaBrowser = true
                                },
                            )
                        }
                        if (pinMenu != null) {
                            if (pinMenu.isPinned) {
                                DropdownMenuItem(
                                    text = { Text("Edit pin…") },
                                    leadingIcon = { Icon(Icons.Outlined.PushPin, contentDescription = null) },
                                    onClick = { menuOpen = false; pinMenu.onPin() },
                                )
                                DropdownMenuItem(
                                    text = { Text("Move pin…") },
                                    leadingIcon = { Icon(Icons.Outlined.PushPin, contentDescription = null) },
                                    onClick = { menuOpen = false; pinMenu.onMove() },
                                )
                                DropdownMenuItem(
                                    text = { Text("Unpin") },
                                    leadingIcon = { Icon(Icons.Outlined.PushPin, contentDescription = null) },
                                    onClick = { menuOpen = false; pinMenu.onUnpin() },
                                )
                            } else {
                                DropdownMenuItem(
                                    text = { Text("Pin…") },
                                    leadingIcon = { Icon(Icons.Outlined.PushPin, contentDescription = null) },
                                    onClick = { menuOpen = false; pinMenu.onPin() },
                                )
                            }
                        }
                        if (notify != null) {
                            val notifyView by notify.view.collectAsStateWithLifecycle()
                            val notifyClock by notify.clock.collectAsStateWithLifecycle()
                            val notifyState = notify.state(chatVM.roomID, notifyView, notifyClock)
                            DropdownMenuItem(
                                text = { Text("Notifications") },
                                leadingIcon = { Icon(convoNotifyIcon(notifyState), contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    notifyMenuRequested = true
                                },
                                modifier = Modifier.testTag("chat-menu-notifications"),
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Session Info") },
                            leadingIcon = { Icon(Icons.Default.Info, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                showSessionStatus = true
                            },
                        )
                    }
                    if (notify != null) {
                        ConvoNotifyMenu(
                            store = notify,
                            convoID = chatVM.roomID,
                            expanded = notifyMenuOpen,
                            onDismiss = { notifyMenuOpen = false },
                        )
                    }
                },
            )
        },
    ) { padding ->
        // consumeWindowInsets stops imePadding double-counting the navigation
        // bar inset Scaffold already applied; without imePadding the keyboard
        // draws over the composer on Android 15+ (edge-to-edge is enforced).
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding(),
        ) {
            MatronTimelineBackground()
            Column(modifier = Modifier.fillMaxSize()) {
                // In-conversation search (armed by a grouped search-result
                // tap). Field text is local, seeded from the VM's query;
                // submit re-runs the room-scoped search (apple #172).
                chatSearch?.let { searchState ->
                    var chatSearchQuery by remember(searchState.query) { mutableStateOf(searchState.query) }
                    ChatSearchBar(
                        query = chatSearchQuery,
                        onQueryChange = { chatSearchQuery = it },
                        matchCount = searchState.matchSeqs.size,
                        matchIndex = searchState.index,
                        onSubmit = { chatSearchScope.launch { chatVM.beginChatSearch(chatSearchQuery) } },
                        onOlder = { chatSearchScope.launch { chatVM.stepChatSearch(older = true) } },
                        onNewer = { chatSearchScope.launch { chatVM.stepChatSearch(older = false) } },
                        onClose = { chatVM.endChatSearch() },
                    )
                }
                if (error != null) {
                    Text(
                        error!!,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
                if (isFetchingLatest) ChatFetchingStrip()
                if (shouldShowCompactHeader(sessionStatus?.context)) {
                    CompactContextBanner(
                        tokens = sessionStatus!!.context!!.tokens,
                        onCompact = { compactScope.launch { composerVM.sendCommand("/compact") } },
                    )
                }
                RunningSubagentStrip(runningChildren = runningChildren, onOpenChild = onOpenChild)
                TimelineList(
                    chatVM = chatVM,
                    stripVM = stripVM,
                    activityLabel = activityLabel,
                    isTurnRunning = isTurnRunning,
                    onStopTurn = { compactScope.launch { chatVM.sendCommand("!esc") } },
                    onJumpToLastOwnMessage = { compactScope.launch { chatVM.jumpToLastOwnMessage() } },
                    onOpenChild = onOpenChild,
                    onOpenConversation = onOpenConversation,
                    onPreviewImage = { previewModel = it },
                    modifier = Modifier.weight(1f),
                    onOpenItem = onOpenItem,
                    onOpenMission = onOpenMission,
                )
                ComposerView(viewModel = composerVM)
            }
        }
    }

    if (showSessionStatus) {
        val sheetState = rememberModalBottomSheetState()
        ModalBottomSheet(onDismissRequest = { showSessionStatus = false }, sheetState = sheetState) {
            // The sheet carries this chat's subagents (apple #189). It can't
            // navigate itself; a row tap dismisses it, then reports the
            // child's id here — the same dismiss-then-act handoff the
            // summaries sheet uses for its jump.
            SessionStatusSheet(
                viewModel = chatVM,
                onDismiss = { showSessionStatus = false },
                boxName = boxName,
                subagents = children,
                onOpenSubagent = onOpenChild,
            )
        }
    }
    if (showRoomsSheet && conversationRooms != null) {
        // Full height straight away: a room's timeline wants the room.
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = { showRoomsSheet = false }, sheetState = sheetState) {
            ConversationRoomsSheet(
                rooms = conversationRoomList,
                host = conversationRooms,
                onDone = { showRoomsSheet = false },
                // Close first, then open: the destination is under the sheet.
                onOpenConversation = { id ->
                    showRoomsSheet = false
                    onOpenConversation(id)
                },
            )
        }
    }
    if (showMediaBrowser && mediaBrowser != null) {
        // skipPartiallyExpanded: the media grid wants its full height straight
        // away (NewChatSheet precedent).
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = { showMediaBrowser = false }, sheetState = sheetState) {
            MediaBrowserSheet(chatVM = chatVM, viewModelFactory = mediaBrowser)
        }
    }
    previewGallery?.let { gallery ->
        // Both cleared together: the viewer must leave on the frame of the
        // dismiss, not after the effect above catches up (Bugbot).
        AttachmentFullscreenViewer(gallery = gallery, onDismiss = { previewModel = null; previewGallery = null })
    }
}

/// "box · ~/workdir" for the small line under the chat title. Either part can
/// be missing (single-box users get no box name; the workdir only arrives
/// with the first session-status frame) — show what's known, null hides the
/// line entirely. Pure so the composition is unit-testable without rendering
/// (ports matron-apple's `ChatView.contextLine`, pinned by
/// `ChatViewBindingTests.test_contextLine_composesBoxAndAbbreviatedWorkdir`).
fun chatContextLine(boxName: String?, workdir: String?): String? {
    val parts = listOfNotNull(boxName, workdir?.let(UsageMetersFormat::homeAbbreviated))
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}

/// The chat header's title: the tagged title, "box · ~/workdir" under it,
/// then the mission and project line. The title is a button to this
/// conversation's mission when it has one. Shared by [ChatScreen] and its
/// screen test.
@Composable
fun ChatHeaderTitle(
    chatTitle: String,
    boxName: String?,
    sessionShort: String?,
    boxShort: String?,
    roomBoxNames: List<String>,
    roomBoxShorts: List<String>,
    workdir: String?,
    missionID: String?,
    onOpenMission: ((String) -> Unit)?,
    missionLine: ChatMissionLine?,
    onOpenProject: ((String) -> Unit)?,
    /// How many agent-chat rooms the conversation is in: the "Rooms · n"
    /// chip after the mission line; 0 draws none.
    roomCount: Int = 0,
    onOpenRooms: () -> Unit = {},
) {
    val openMission = onOpenMission
    // The title opens the mission the line names, once the line is read,
    // so the two never disagree; before that, the cached mission.
    val titleMission = missionLine?.missionID ?: missionID
    Column(
        modifier = if (titleMission != null && openMission != null) {
            Modifier.clickable(onClickLabel = "Open this conversation's mission") { openMission(titleMission) }
        } else {
            Modifier
        },
    ) {
        // `A:bc Title` (or `A↔B:bc Title` for a multi-agent
        // room) as one styled line — same composition and
        // fallbacks as ChatRow's titleLine (apple #152). The
        // visible header leads with the styled tag, so the
        // accessibility label spells the same information
        // out — box name(s) and session short ahead of the
        // clean title.
        val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
        val titleText = SessionTagText.titleLine(
            // The room marker drops only when a room tag
            // will actually render in its place.
            title = if (roomBoxNames.size >= 2) {
                SessionTag.titleBesideRoomTag(chatTitle)
            } else {
                chatTitle
            },
            boxLetter = boxShort,
            boxName = boxName,
            sessionShort = sessionShort,
            roomBoxNames = roomBoxNames,
            roomBoxShorts = roomBoxShorts,
            darkTheme = darkTheme,
            secondary = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val a11yTitle = chatAccessibilityTitle(chatTitle, boxName, sessionShort, roomBoxNames)
        Text(
            titleText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { contentDescription = a11yTitle },
        )
        // "box · ~/workdir", then the mission and its project, sharing one
        // line so the header keeps the app bar's two-line height at any
        // font size; when space is short both truncate.
        val context = chatContextLine(boxName, workdir)
        if (context != null || missionLine != null || roomCount > 0) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                context?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        // The Apple original middle-truncates (the
                        // tail of a path is the part worth keeping);
                        // TextOverflow.MiddleEllipsis needs Compose
                        // 1.8, so tail ellipsis until the BOM moves.
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                missionLine?.let { line -> ChatMissionLineView(line, onOpenMission, onOpenProject, Modifier.weight(1.5f, fill = false)) }
                // The rooms chip keeps its size; the path and mission truncate first.
                RoomsChip(count = roomCount, onClick = onOpenRooms, modifier = Modifier.testTag("chat.roomsChip"))
            }
        }
    }
}

/// What TalkBack reads for the header title: the visible tag's meaning
/// spelled out (box names, session short), not just the clean title —
/// sighted users see the `A:bc` tag, so the label must carry it too.
/// Delegates to the shared `SessionTag.accessibilityTitle` (apple #154) so
/// the header can never drift from other tagged surfaces.
fun chatAccessibilityTitle(
    chatTitle: String,
    boxName: String?,
    sessionShort: String?,
    roomBoxNames: List<String>,
): String = SessionTag.accessibilityTitle(chatTitle, boxName, sessionShort, roomBoxNames)

/**
 * Shared timeline list used by both [ChatScreen] and the sub-chat viewer. Renders
 * [ChatViewModel.windowedRows], keeps the tail pinned while the user is at the
 * bottom, exposes a jump-to-latest button otherwise, and drives near-top backward
 * pagination + history-window growth.
 */
@Composable
fun TimelineList(
    chatVM: ChatViewModel,
    stripVM: SubChatStripViewModel,
    activityLabel: String?,
    onOpenChild: (String) -> Unit,
    /// Opens a spawned session's room from an agent-spawn card or its
    /// `SpawnOutcomeRow`. Threaded straight through to [TimelineItemView] via
    /// [TimelineRowView] — shared by both [ChatScreen] and [SubChatView], so
    /// the deep link works from a sub-chat's timeline too.
    onOpenConversation: (String) -> Unit,
    onPreviewImage: (Any) -> Unit,
    modifier: Modifier = Modifier,
    /// Opens a tracker item from an inline marker card. Supplied only by the
    /// main chat pane: a sub-chat pane has no items page of its own, so its
    /// cards render tap-inert — the same scope decision as apple's
    /// `SubChatView` (#186).
    onOpenItem: ((String) -> Unit)? = null,
    /// Opens a mission from a milestone card / mission notice. Main chat
    /// pane only, like [onOpenItem].
    onOpenMission: ((String) -> Unit)? = null,
    // Floating stop button — supplied only by the main chat pane (sub-chat
    // viewers are read-only, matching matron-apple). Visible while the durable
    // session_state says a turn is running, with the ephemeral activity label
    // OR-ed in as a fast path in case a session_state frame is missed.
    isTurnRunning: Boolean = false,
    onStopTurn: (() -> Unit)? = null,
    // Floating "jump to my last message" — also main-pane only. Sits under
    // Stop, or in its place when no turn is running, and shows on the same
    // signal as the bottom jump-to-latest pill (apple #211).
    onJumpToLastOwnMessage: (() -> Unit)? = null,
) {
    val rows by chatVM.windowedRows.collectAsStateWithLifecycle()
    val settledEmptyNow by chatVM.settledEmpty.collectAsStateWithLifecycle()
    // Not "No messages yet" while the opened chat's messages are on their way.
    val fetchingLatest by chatVM.isFetchingLatest.collectAsStateWithLifecycle()
    val settledEmpty = settledEmptyNow && !fetchingLatest
    val offline by chatVM.isOffline.collectAsStateWithLifecycle()
    val lastRenderableItemID by chatVM.lastRenderableItemID.collectAsStateWithLifecycle()
    val children by stripVM.children.collectAsStateWithLifecycle()
    val attachmentError by chatVM.attachmentError.collectAsStateWithLifecycle()

    // Tap on a file attachment: download → cache dir → hand to the system
    // (iOS: writeTempFile → QuickLook). Lives here rather than at the call
    // sites so the read-only SubChatView gets the behaviour too.
    val context = LocalContext.current
    val fileTapScope = rememberCoroutineScope()
    val downloadFile: (String, String) -> Unit = { url, filename ->
        fileTapScope.launch {
            chatVM.writeTempFile(url, filename, context.cacheDir)
                ?.let { openAttachment(context, it) }
        }
    }
    // Markdown files (≤ 2 MB) open in the in-app preview instead; it keeps a
    // Download button that runs the path above.
    val markdownPreview = remember { MarkdownPreviewState() }
    val onTapFile: (FileTap) -> Unit = { tap ->
        // An expired chip stays a no-op (the download path knows).
        if (tap.isPreviewableMarkdown && !chatVM.isMediaUnavailable(tap.url)) markdownPreview.open(MarkdownPreviewTarget(tap.url, tap.filename))
        else downloadFile(tap.url, tap.filename)
    }
    // The file chip's Save button: the original file, where the user picks.
    val fileSaver = rememberAttachmentSaver { attachmentMimeType(it) }
    val onSaveFile: (FileTap) -> Unit = { tap ->
        fileSaver.save(tap.url, tap.filename, tap.mime) {
            (chatVM.fetchAttachment(tap.url) as? MediaFetchOutcome.Data)?.bytes
        }
    }
    markdownPreview.target?.let { target ->
        MarkdownPreviewSheet(
            target = target,
            fetch = { chatVM.fetchAttachment(target.key) },
            onDownload = { downloadFile(target.key, target.name) },
            onDismiss = { markdownPreview.close() },
        )
    }

    val listState = rememberLazyListState()
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= info.totalItemsCount - 1
        }
    }
    var followTail by remember { mutableStateOf(true) }
    var paginating by remember { mutableStateOf(false) }

    // A user scroll away from the bottom drops follow-tail; returning re-arms
    // it — unless the window has slid up into history: the bottom of a
    // DETACHED window is phantom (rows exist below it), so no follow from
    // there. The near-bottom effect below owns the slide back down, and the
    // first settle after it reattaches re-arms here (apple #166). Keyed on
    // atBottom ONLY: the anchor is read as a guard, not a key, so a reset
    // (jump, own send) can't re-run this and clobber their explicit
    // follow with a still-false atBottom (Bugbot, #61).
    val windowTailAnchorID by chatVM.windowTailAnchorID.collectAsStateWithLifecycle()
    LaunchedEffect(atBottom) {
        if (!atBottom) followTail = false
        else if (chatVM.windowTailAnchorID.value == null) followTail = true
    }

    // Your own outgoing message always returns you to the bottom, even if
    // follow-tail was disarmed when you sent it (matron-apple ChatView.swift
    // ~530: `if lastRenderableItemIsOwn, !isFollowingTail { isFollowingTail =
    // true }`). Keyed on the tail id itself, not rows.size — streaming growth
    // and backward pagination don't change the newest item's identity, so
    // they can't trigger this, only a genuinely new tail row can.
    LaunchedEffect(lastRenderableItemID) {
        if (lastRenderableItemID != null && chatVM.lastRenderableItemIsOwn) {
            // The tail row isn't mounted while the window is detached —
            // re-anchor first, or the pin lands on the slid edge (Bugbot, #61).
            if (chatVM.windowTailAnchorID.value != null) chatVM.resetHistoryWindow()
            followTail = true
        }
    }

    // Keep the tail pinned while following: a new tail id, a row-count change, or
    // the jump button re-arming scrolls to the true last item. Index 0 is the
    // always-present "paginating" item, so row i sits at index i + 1; the
    // optional activity footer sits one further past the last row.
    LaunchedEffect(followTail, lastRenderableItemID, rows.size, activityLabel) {
        if (followTail && rows.isNotEmpty()) {
            // Following implies the window contains the tail; a slid window
            // reattaches (the size change re-runs this effect on the new rows).
            if (chatVM.windowTailAnchorID.value != null) chatVM.resetHistoryWindow()
            val lastIndex = rows.size + if (activityLabel != null) 1 else 0
            listState.scrollToItem(lastIndex)
        }
    }

    // Focus jump target (a milestone tap, an in-chat search hit) — same
    // consumer shape as iOS ChatView's `pendingFocusID` observer (apple #124): disengage tail-follow (or the
    // pin-to-tail effect would yank the viewport straight back), widen the
    // window so the target is composed, scroll it to the top, clear. The
    // 200ms re-assert covers the widened window's layout pass, guarded on
    // still being the newest jump so a superseded jump's re-assert can't
    // yank the viewport back to its old target.
    var latestFocusTarget by remember { mutableStateOf<String?>(null) }
    val reassertScope = rememberCoroutineScope()
    LaunchedEffect(chatVM) {
        chatVM.pendingFocusID.collect { target ->
            if (target == null) return@collect
            followTail = false
            latestFocusTarget = target
            chatVM.ensureWindowContains(target)
            focusScrollIndex(chatVM.windowedRows.value, target)?.let { listState.scrollToItem(it) }
            chatVM.clearPendingFocus()
            reassertScope.launch {
                delay(200)
                if (!followTail && latestFocusTarget == target) {
                    focusScrollIndex(chatVM.windowedRows.value, target)?.let { listState.scrollToItem(it) }
                }
            }
        }
    }

    // Near-bottom of a window that has slid up into history → slide it back
    // down toward the tail (apple #166). The pin-to-tail effect never runs
    // while the window is detached, so this is the only way back.
    LaunchedEffect(listState, windowTailAnchorID) {
        if (windowTailAnchorID == null) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index }
            .distinctUntilChanged()
            .collect { last ->
                val total = listState.layoutInfo.totalItemsCount
                if (last != null && total > 0 && last >= total - 3) chatVM.revealNewerHistory()
            }
    }

    // Near-top → grow the history window and paginate backward over HTTP.
    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex }
            .distinctUntilChanged()
            .collect { first ->
                if (first <= 2 && rows.isNotEmpty() && !paginating) {
                    paginating = true
                    chatVM.extendHistoryWindow()
                    chatVM.paginateBackward()
                    paginating = false
                }
            }
    }

    Column(modifier = modifier.fillMaxSize()) {
    // No connection: say so here too, not only on the chat list. An empty
    // chat carries the same news in its placeholder.
    if (offline && !settledEmpty) {
        androidx.compose.material3.Text(
            chat.matron.android.designsystem.CHAT_OFFLINE_NOTICE,
            style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
            color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .background(androidx.compose.material3.MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
        when {
            settledEmpty -> EmptyChatPlaceholder(
                botName = "",
                modifier = Modifier.fillMaxSize(),
                offline = offline,
            )
            rows.isEmpty() -> TimelineLoadingIndicator(modifier = Modifier.align(Alignment.Center))
            else -> LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(vertical = 8.dp),
                // Matches ChatView.swift's `VStack(spacing: 8)` between rows.
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
            ) {
                item(key = "paginating") {
                    if (paginating) PaginatingHeader()
                }
                items(rows, key = { it.id }) { row ->
                    TimelineRowView(
                        row = row,
                        chatVM = chatVM,
                        children = children,
                        onOpenChild = onOpenChild,
                        onOpenConversation = onOpenConversation,
                        onPreviewImage = onPreviewImage,
                        onTapFile = onTapFile,
                        onSaveFile = onSaveFile,
                        isSavingFile = fileSaver::isSaving,
                        onOpenItem = onOpenItem,
                        onOpenMission = onOpenMission,
                    )
                }
                if (activityLabel != null) {
                    item(key = "activity-footer") { ActivityIndicatorRow(label = activityLabel) }
                }
            }
        }

        if (!followTail) {
            JumpToBottomButton(
                onClick = {
                    // A detached window has no tail row to scroll to — re-anchor first.
                    if (chatVM.windowTailAnchorID.value != null) chatVM.resetHistoryWindow()
                    followTail = true
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp),
            )
        }

        // Floating top-trailing controls: Stop above "jump to my last
        // message" — or jump alone, in Stop's slot, once no turn is running.
        // Stop is solid for the whole turn: `isTurnRunning` (durable
        // session_state, flipped at turn start/end) carries it; the ephemeral
        // activity label is OR-ed in as a fast path in case a session_state
        // frame is missed. Jump is "the one thing scrolling can't find"
        // (item #60) — agent-independent, needs no mission, no milestone, no
        // summary model, only the local mirror.
        if (onStopTurn != null || onJumpToLastOwnMessage != null) {
            ChatTopTrailingControls(
                showsStop = onStopTurn != null && (isTurnRunning || activityLabel != null),
                showsJump = onJumpToLastOwnMessage != null && chatTopTrailingShowsJump(isFollowingTail = followTail),
                onStop = onStopTurn ?: {},
                onJump = onJumpToLastOwnMessage ?: {},
                modifier = Modifier.align(Alignment.TopEnd),
            )
        }

        attachmentError?.let { message ->
            AttachmentErrorBanner(
                message = message,
                onDismiss = { chatVM.dismissAttachmentError() },
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }
    }
    }
}

/**
 * Dismissible banner for [ChatViewModel.attachmentError]: a file-attachment tap
 * that failed to download/write had no user-visible feedback (a dead button) —
 * this surfaces it, playing the analogous role to [ComposerView]'s
 * `ComposerErrorBanner` (its own Surface/errorContainer styling, not a copy).
 * `internal` so [MediaBrowserSheet] shows the same banner (same package) for
 * its attachment errors instead of a dismissless copy.
 */
@Composable
internal fun AttachmentErrorBanner(message: String, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.errorContainer,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                message,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onDismiss) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "Dismiss error",
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

@Composable
private fun TimelineRowView(
    row: TimelineRow,
    chatVM: ChatViewModel,
    children: List<chat.matron.android.chat.SubChatSummary>,
    onOpenChild: (String) -> Unit,
    onOpenConversation: (String) -> Unit,
    onPreviewImage: (Any) -> Unit,
    onTapFile: (FileTap) -> Unit,
    onSaveFile: (FileTap) -> Unit,
    isSavingFile: (String) -> Boolean,
    onOpenItem: ((String) -> Unit)?,
    onOpenMission: ((String) -> Unit)?,
) {
    // Local HTTP answers and durable journal decisions both redraw a card.
    val agentChatStates by chatVM.agentChatStates.collectAsStateWithLifecycle()
    val agentChatResolutions by chatVM.agentChatResolutions.collectAsStateWithLifecycle()
    // Collected so a file chip's spinner appears on tap and clears when the
    // open/share fires — the download flips no timeline snapshot either
    // (port of apple #138).
    val downloadingFiles by chatVM.downloadingFiles.collectAsStateWithLifecycle()
    // Collected so a 404 discovered at fetch time flips the chip/image to its
    // Expired presentation without a timeline change (port of apple #139).
    val unavailableMedia by chatVM.unavailableMedia.collectAsStateWithLifecycle()
    // Same idea for agent-spawn cards, but two sources: the durable
    // resolution (a `spawn_outcome` event arriving IS a snapshot change, but
    // the card is a different row than the outcome row it resolves) and the
    // transient in-flight/failed state (an HTTP call, no journal event).
    val spawnOutcomes by chatVM.spawnOutcomes.collectAsStateWithLifecycle()
    val agentSpawnStates by chatVM.agentSpawnStates.collectAsStateWithLifecycle()
    // The Coordinator's answers and Stop session taps redraw the cards'
    // badges; neither is a change to the card's own row.
    val coordinatorDecisions by chatVM.coordinatorDecisions.collectAsStateWithLifecycle()
    val sessionStopStates by chatVM.sessionStopStates.collectAsStateWithLifecycle()
    // Grant cards answer over HTTP, not with a timeline event: the transient
    // states are what redraw the card while an answer is in flight.
    val grantStates by chatVM.grantStates.collectAsStateWithLifecycle()
    // The owner's "Keep contributing" switches live in the view model; a
    // flip redraws the card through this.
    val grantKeepLevels by chatVM.grantKeepLevels.collectAsStateWithLifecycle()
    val inviteAskStates by chatVM.inviteAskStates.collectAsStateWithLifecycle()
    val inviteAskResolutions by chatVM.inviteAskResolutions.collectAsStateWithLifecycle()
    val inviteAsksApprovedHere by chatVM.inviteAsksApprovedHere.collectAsStateWithLifecycle()
    // A bridge queued_release lands as a hidden row, so no visible row changes;
    // collecting the memo is what recomposes the sibling queue cards' buttons
    // (apple #162; Bugbot #48).
    val releaseResolvedAnswers by chatVM.releaseResolvedAnswers.collectAsStateWithLifecycle()
    val pendingPromptReplies by chatVM.pendingPromptReplies.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    // Memoised in the VM's derived-recompute pass (apple #141) — reading the
    // flag here is a plain state read, never an O(N) timeline scan per row.
    val hasMultipleSenders by chatVM.hasMultipleSenders.collectAsStateWithLifecycle()
    when (row) {
        is TimelineRow.Separator -> DateSeparator(label = DateSeparatorLabel.format(row.date))
        is TimelineRow.Message -> {
            val item = row.item
            val child = subtaskChild(item, children)
            if (child != null) {
                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    SubtaskLinkCard(
                        title = child.title,
                        isRunning = child.isRunning,
                        onClick = { onOpenChild(child.id) },
                    )
                }
            } else {
                TimelineItemView(
                    item = item,
                    resolveImage = { url -> chatVM.image(url) },
                    onRetry = { id -> chatVM.retrySend(id) },
                    onDiscard = { id -> chatVM.discardSend(id) },
                    onTapImage = { model -> onPreviewImage(model) },
                    onTapFile = onTapFile,
                    onSaveFile = onSaveFile,
                    isDownloadingFile = { url -> url in downloadingFiles || isSavingFile(url) },
                    isMediaUnavailable = { url -> url in unavailableMedia },
                    askViewModel = { id -> chatVM.askViewModel(id) },
                    // Read through the view model; releaseResolvedAnswers above
                    // is what makes these recompose when a release lands.
                    isPromptAnswered = { id -> releaseResolvedAnswers.let { chatVM.isPromptAnswered(id) } },
                    answerSummary = { id -> releaseResolvedAnswers.let { pendingPromptReplies.let { chatVM.answerSummary(id) } } },
                    agentChatState = { id ->
                        // Both local answers and decisions from journal history
                        // must redraw the existing request row.
                        agentChatResolutions[id] ?: agentChatStates.let { chatVM.agentChatState(id) }
                    },
                    onAnswerAgentChat = { eventID, request, approve ->
                        // Deliberately NOT wrapped in this row's coroutine
                        // scope — the view model owns the call so scrolling the
                        // card away can't cancel an answer in flight.
                        chatVM.answerAgentChat(
                            eventID = eventID,
                            request = request,
                            decision = if (approve) AgentChatDecision.APPROVE else AgentChatDecision.DENY,
                        )
                    },
                    agentSpawnState = { eventID, request ->
                        // Read through the view model (derived-outcome
                        // precedence wins); spawnOutcomes/agentSpawnStates
                        // above are what make this recompose.
                        spawnOutcomes.let { agentSpawnStates }.let { chatVM.agentSpawnState(eventID, request) }
                    },
                    onAnswerAgentSpawn = { eventID, request, decision ->
                        // Same VM-scope rationale as onAnswerAgentChat above:
                        // NOT this row's coroutine scope, so scrolling the
                        // card away can't cancel an answer in flight.
                        chatVM.answerAgentSpawn(eventID = eventID, request = request, decision = decision)
                    },
                    onOpenSpawnedRoom = onOpenConversation,
                    coordinatorBadge = { eventID, request ->
                        // Read through the view model; the flows above are
                        // what make this recompose.
                        coordinatorDecisions.let { sessionStopStates }.let { spawnOutcomes }
                            .let { chatVM.coordinatorBadge(eventID, request) }
                    },
                    onStopSession = { convoID -> chatVM.stopSpawnedSession(convoID) },
                    onOpenItem = onOpenItem,
                    onOpenMission = onOpenMission,
                    hasMultipleSenders = hasMultipleSenders,
                    grantState = { eventID -> grantStates.let { chatVM.grantState(eventID) } },
                    onAnswerGrant = { eventID, request, decision, excludeMedia ->
                        // The view model's scope, so scrolling away can't cancel it.
                        chatVM.answerGrant(eventID, request, decision, excludeMedia)
                    },
                    grantKeepLevel = { eventID, request -> grantKeepLevels.let { chatVM.grantKeepLevel(eventID, request) } },
                    onGrantKeepLevelChange = { eventID, level -> chatVM.setGrantKeepLevel(eventID, level) },
                    inviteAsks = InviteAskHost(
                        // The flows read here are what make the card recompose.
                        state = { eventID, ask ->
                            inviteAskStates.let { inviteAskResolutions }.let { inviteAsksApprovedHere }
                                .let { chatVM.inviteAskState(eventID, ask) }
                        },
                        answer = { eventID, ask, approve -> chatVM.answerInviteAsk(eventID, ask, approve) },
                    ),
                )
            }
        }
    }
}

/**
 * Index of [targetItemID]'s row in the LazyColumn [TimelineList] renders, or
 * `null` when it isn't in the window. Row i of [rows] sits at list index
 * i + 1 — index 0 is the always-present "paginating" item.
 */
internal fun focusScrollIndex(rows: List<TimelineRow>, targetItemID: String): Int? {
    val index = rows.indexOfFirst { it is TimelineRow.Message && it.item.id == targetItemID }
    return if (index >= 0) index + 1 else null
}

/**
 * Resolves the sub-chat a bridge "🔀 Subtask: …" indicator message refers to, or
 * `null` when [item] isn't such an indicator. Port of `TimelineListContent
 * .subtaskChild(for:)`.
 */
private fun subtaskChild(
    item: TimelineItem,
    children: List<chat.matron.android.chat.SubChatSummary>,
): chat.matron.android.chat.SubChatSummary? {
    val kind = item.kind as? TimelineItem.Kind.Text ?: return null
    if (item.isOwn) return null
    val description = SubChatStripViewModel.subtaskDescription(fromMessageBody = kind.body) ?: return null
    return SubChatStripViewModel.resolveSubtaskTarget(description = description, among = children)
}

/** Drives the chat/strip VM lifecycle: start on enter, generation-guarded stop on exit. */
@Composable
private fun ChatLifecycle(chatVM: ChatViewModel, stripVM: SubChatStripViewModel) {
    DisposableEffect(chatVM, stripVM) {
        val chatGeneration = chatVM.observationGeneration + 1
        stripVM.start()
        val stripGeneration = stripVM.observationGeneration
        onDispose {
            chatVM.stop(chatGeneration)
            // Trim a slid/widened window on a genuine leave so re-entry opens
            // at the tail. Same generation guard as the stop: on a same-room
            // remount the successor may already own the window (apple #166).
            chatVM.resetHistoryWindow(chatGeneration)
            stripVM.stop(stripGeneration)
        }
    }
    // start()/paginateBackward()/markAsRead() sequenced on enter.
    LaunchedEffect(chatVM) {
        chatVM.start()
        chatVM.paginateBackward()
        chatVM.markAsRead()
    }
}

/**
 * Sticky horizontal strip of a parent chat's RUNNING subagents. Ports
 * `RunningSubagentStrip`. Renders nothing when none are running.
 */
@Composable
fun RunningSubagentStrip(
    runningChildren: List<chat.matron.android.chat.SubChatSummary>,
    onOpenChild: (String) -> Unit,
) {
    if (runningChildren.isEmpty()) return
    androidx.compose.foundation.lazy.LazyRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
    ) {
        items(runningChildren, key = { it.id }) { child ->
            androidx.compose.material3.AssistChip(
                onClick = { onOpenChild(child.id) },
                label = { Text(child.title, maxLines = 1) },
            )
        }
    }
}
