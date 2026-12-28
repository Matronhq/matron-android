package chat.matron.android.features.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import chat.matron.android.chat.VoiceNoteTranscript
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import java.time.Instant
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.matron.android.chat.TimelineItem
import chat.matron.android.events.AgentChatCardState
import chat.matron.android.events.AgentChatRequest
import chat.matron.android.events.AgentSpawnCardState
import chat.matron.android.events.AgentSpawnRequest
import chat.matron.android.events.CoordinatorConsentBadge
import chat.matron.android.events.SpawnOutcome
import chat.matron.android.journal.AgentSpawnDecision
import chat.matron.android.designsystem.ActivityIndicatorRow
import chat.matron.android.designsystem.AgentChatRequestCard
import chat.matron.android.designsystem.AgentSpawnRequestCard
import chat.matron.android.designsystem.PersonGrantCard
import chat.matron.android.events.GrantCardState
import chat.matron.android.events.GrantDecision
import chat.matron.android.events.KeepLevel
import chat.matron.android.designsystem.ContactInviteAskCard
import chat.matron.android.events.ContactInviteAsk
import chat.matron.android.events.InviteAskState
import chat.matron.android.events.PersonGrantRequest
import chat.matron.android.designsystem.AskUserCard
import chat.matron.android.designsystem.AttachmentFile
import chat.matron.android.designsystem.AttachmentImage
import chat.matron.android.designsystem.DiffCard
import chat.matron.android.designsystem.ItemInlineCard
import chat.matron.android.designsystem.MilestoneCard
import chat.matron.android.designsystem.MissionNotice
import chat.matron.android.designsystem.SystemNoticeRow
import chat.matron.android.designsystem.LiveOutputCard
import chat.matron.android.designsystem.LiveOutputSessionStore
import chat.matron.android.designsystem.MarkdownText
import chat.matron.android.designsystem.MessageAuthorStyle
import chat.matron.android.designsystem.MessageBubble
import chat.matron.android.designsystem.SendStateIndicator
import chat.matron.android.designsystem.ToolCallCard
import chat.matron.android.designsystem.ToolStreamCard
import chat.matron.android.designsystem.sendStateGlyphFrom
import chat.matron.android.events.AskUserEvent
import chat.matron.android.events.isReminderCard
import chat.matron.android.models.TimelineSendState
import chat.matron.android.viewmodels.AskUserSheetViewModel
import kotlinx.coroutines.launch

/** Width cap for tool/diff/live cards — terminal output wants columns. */
private val CardMaxWidth = 480.dp

/**
 * Renders a single [TimelineItem] row. Ports Features/Chat/Rendering/
 * TimelineItemView.swift: text/image/file kinds wrap in a [MessageBubble];
 * tool/diff/live/stream cards and ambient notices dispatch to their design-system
 * composables. Resolver lambdas are `null`-tolerant for previews.
 */
@Composable
fun TimelineItemView(
    item: TimelineItem,
    resolveImage: ((String) -> ByteArray?)? = null,
    onRetry: ((String) -> Unit)? = null,
    /// Discards an unsent own-message (offered on a failed send).
    onDiscard: ((String) -> Unit)? = null,
    onTapImage: ((Any) -> Unit)? = null,
    onTapFile: ((FileTap) -> Unit)? = null,
    /// Save for a file attachment (the chip's Save button). `null` draws the
    /// chip without one.
    onSaveFile: ((FileTap) -> Unit)? = null,
    /// Whether a file attachment's blob download is in flight — drives the
    /// chip's spinner ([ChatViewModel.isDownloadingFile]). `null` keeps
    /// previews/tests compiling (port of apple #138).
    isDownloadingFile: ((String) -> Boolean)? = null,
    /// Whether an attachment's blob came back 404 (reaped server-side) —
    /// same lambda pattern as [isDownloadingFile], same recomposition channel
    /// (port of apple #139).
    isMediaUnavailable: ((String) -> Boolean)? = null,
    askViewModel: ((String) -> AskUserSheetViewModel?)? = null,
    isPromptAnswered: ((String) -> Boolean)? = null,
    answerSummary: ((String) -> String?)? = null,
    /// Render state for an agent-chat consent card. `null` (previews, tests)
    /// renders the card read-only rather than offering buttons with nothing
    /// behind them.
    agentChatState: ((String) -> AgentChatCardState)? = null,
    /// Answers a consent card: approve or decline, for this request only.
    /// Goes to `POST /agent-chat/answer`, not into the timeline.
    onAnswerAgentChat: ((
        eventID: String,
        request: AgentChatRequest,
        approve: Boolean,
    ) -> Unit)? = null,
    /// Render state for an agent-spawn consent card. `null` (previews, tests)
    /// renders the card read-only, same convention as [agentChatState].
    agentSpawnState: ((eventID: String, request: AgentSpawnRequest) -> AgentSpawnCardState)? = null,
    /// Answers a spawn consent card. Goes to `POST /agent-spawn/answer`, not
    /// into the timeline.
    onAnswerAgentSpawn: ((
        eventID: String,
        request: AgentSpawnRequest,
        decision: AgentSpawnDecision,
    ) -> Unit)? = null,
    /// Jumps to a spawned session's room, from either the card's own
    /// resolved state or a later [TimelineItem.Kind.SpawnOutcomeRow] — the
    /// nav host's `prepareConversation` → `navigate` callback, threaded down
    /// as `onOpenConversation` from [chat.matron.android.features.chat.ChatScreen]
    /// (agent-spawn-card plan Task 3). Required, not defaulted: a caller that
    /// forgets to wire it should fail to compile, not fail silently.
    onOpenSpawnedRoom: (roomId: String) -> Unit,
    /// The "Approved by the Coordinator" badge for a consent card, null when
    /// the Coordinator did not answer it. The spawn request rides along for
    /// the spawn card's Stop session. Null (previews, tests) draws no badge.
    coordinatorBadge: ((eventID: String, spawnRequest: AgentSpawnRequest?) -> CoordinatorConsentBadge?)? = null,
    /// The badge's Stop session: stops the named spawned conversation.
    onStopSession: ((convoID: String) -> Unit)? = null,
    /// Opens the tracker item a tapped [TimelineItem.Kind.ItemMarker] card
    /// names (the `item/{itemID}` route) — same "fixed per screen, `null`
    /// where there's nowhere to navigate" convention as [onOpenSpawnedRoom]
    /// except defaulted: `null` (previews, tests, the sub-chat pane) leaves
    /// the card drawn but tap-inert (apple #186).
    onOpenItem: ((itemID: String) -> Unit)? = null,
    /// Opens the mission page for a tapped [TimelineItem.Kind.MilestoneMarker]
    /// / [TimelineItem.Kind.MissionMarker] — same "fixed per screen, `null`
    /// where there is nowhere to navigate" convention as [onOpenItem]
    /// (apple #209).
    onOpenMission: ((missionID: String) -> Unit)? = null,
    /// `ChatViewModel.hasMultipleSenders` — whether this room has ≥2
    /// distinct non-own senders. Gates [timelineAvatarSender]: default
    /// `false` keeps every existing preview/test/1:1-chat call site
    /// rendering exactly as before (no avatar).
    hasMultipleSenders: Boolean = false,
    /// Render state for a mission share or hand-over card. `null` (previews,
    /// tests) renders it read-only.
    grantState: ((eventID: String) -> GrantCardState)? = null,
    /// Answers a grant card over `POST /grants/:id/answer`; `excludeMedia`
    /// is the files the owner unticked (empty unless approving a hand-over).
    onAnswerGrant: ((
        eventID: String,
        request: PersonGrantRequest,
        decision: GrantDecision,
        excludeMedia: List<String>,
    ) -> Unit)? = null,
    /// The owner's "Keep contributing" switch on a hand-over card, held by
    /// the view model so a rebuilt row keeps it. `null` (previews, tests)
    /// shows the payload's value.
    grantKeepLevel: ((eventID: String, request: PersonGrantRequest) -> KeepLevel)? = null,
    onGrantKeepLevelChange: ((eventID: String, level: KeepLevel) -> Unit)? = null,
    /// An agent's invite-link ask card. `null` (previews, tests) renders
    /// it read-only.
    inviteAsks: InviteAskHost? = null,
) {
    if (item.isOwn && item.sendState != TimelineSendState.Sent) {
        Column(horizontalAlignment = Alignment.End) {
            RenderedBody(
                item, resolveImage, onTapImage, onTapFile, isDownloadingFile, isMediaUnavailable,
                askViewModel, isPromptAnswered, answerSummary, agentChatState, onAnswerAgentChat,
                agentSpawnState, onAnswerAgentSpawn, onOpenSpawnedRoom, coordinatorBadge, onStopSession,
                onOpenItem, onOpenMission, hasMultipleSenders, grantState, onAnswerGrant,
                grantKeepLevel, onGrantKeepLevelChange, inviteAsks, onSaveFile,
            )
            SendStateIndicator(
                state = sendStateGlyphFrom(item.sendState),
                onRetry = onRetry?.let { handler -> { handler(item.id) } },
                onDiscard = onDiscard?.let { handler -> { handler(item.id) } },
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
    } else {
        RenderedBody(
            item, resolveImage, onTapImage, onTapFile, isDownloadingFile, isMediaUnavailable,
            askViewModel, isPromptAnswered, answerSummary, agentChatState, onAnswerAgentChat,
            agentSpawnState, onAnswerAgentSpawn, onOpenSpawnedRoom, coordinatorBadge, onStopSession,
                onOpenItem, onOpenMission, hasMultipleSenders, grantState, onAnswerGrant,
                grantKeepLevel, onGrantKeepLevelChange, inviteAsks, onSaveFile,
        )
    }
}

@Composable
private fun RenderedBody(
    item: TimelineItem,
    resolveImage: ((String) -> ByteArray?)?,
    onTapImage: ((Any) -> Unit)?,
    onTapFile: ((FileTap) -> Unit)?,
    isDownloadingFile: ((String) -> Boolean)?,
    isMediaUnavailable: ((String) -> Boolean)?,
    askViewModel: ((String) -> AskUserSheetViewModel?)?,
    isPromptAnswered: ((String) -> Boolean)?,
    answerSummary: ((String) -> String?)?,
    agentChatState: ((String) -> AgentChatCardState)?,
    onAnswerAgentChat: ((
        eventID: String,
        request: AgentChatRequest,
        approve: Boolean,
    ) -> Unit)?,
    agentSpawnState: ((eventID: String, request: AgentSpawnRequest) -> AgentSpawnCardState)?,
    onAnswerAgentSpawn: ((
        eventID: String,
        request: AgentSpawnRequest,
        decision: AgentSpawnDecision,
    ) -> Unit)?,
    onOpenSpawnedRoom: (roomId: String) -> Unit,
    coordinatorBadge: ((eventID: String, spawnRequest: AgentSpawnRequest?) -> CoordinatorConsentBadge?)?,
    onStopSession: ((convoID: String) -> Unit)?,
    onOpenItem: ((itemID: String) -> Unit)?,
    onOpenMission: ((missionID: String) -> Unit)?,
    hasMultipleSenders: Boolean,
    grantState: ((eventID: String) -> GrantCardState)?,
    onAnswerGrant: ((
        eventID: String,
        request: PersonGrantRequest,
        decision: GrantDecision,
        excludeMedia: List<String>,
    ) -> Unit)?,
    grantKeepLevel: ((eventID: String, request: PersonGrantRequest) -> KeepLevel)?,
    onGrantKeepLevelChange: ((eventID: String, level: KeepLevel) -> Unit)?,
    inviteAsks: InviteAskHost?,
    onSaveFile: ((FileTap) -> Unit)?,
) {
    val style = if (item.isOwn) MessageAuthorStyle.Me else MessageAuthorStyle.Bot
    val avatarSender = timelineAvatarSender(item, hasMultipleSenders)
    when (val kind = item.kind) {
        is TimelineItem.Kind.Text ->
            // copyText carries the raw markdown body — what the sender actually
            // wrote — so a copied message pastes as text, not styled spans.
            MessageBubble(style = style, timestamp = item.timestamp, sender = avatarSender, copyText = kind.body) {
                MarkdownText(kind.body)
            }

        is TimelineItem.Kind.Image -> {
            // Tombstone flag (fresh syncs) OR a 404 discovered at fetch time
            // (already-synced clients never re-fetch the rewritten event) —
            // apple #139.
            val isExpired = attachmentIsExpired(kind.expired, kind.url, isMediaUnavailable)
            // A reaped image never resolves — don't kick off fetches for it,
            // and say so instead of showing a forever-loading placeholder.
            // A queued image is drawn from the device's own copy; there is
            // nothing to fetch, and nothing in the gallery to open yet.
            val localFile = queuedImageFile(kind.url)
            val model = when {
                localFile != null -> localFile
                isExpired -> null
                else -> kind.url?.let { url -> resolveImage?.invoke(url) }
            }
            MessageBubble(style = style, timestamp = item.timestamp, sender = avatarSender) {
                AttachmentImage(
                    model = model,
                    placeholder = if (isExpired) "Image expired" else "Image",
                    caption = kind.caption,
                    // The URL rides along so the viewer can find this image in
                    // the conversation's gallery (apple #175).
                    onTap = if (localFile == null && model != null && onTapImage != null) ({ onTapImage(TappedImage(kind.url, model, kind.name)) }) else null,
                )
            }
        }

        is TimelineItem.Kind.File -> {
            // Read inside the row body so the collected downloadingFiles /
            // unavailableMedia flows recompose the row when a flag flips
            // (apple #138/#139).
            val isExpired = attachmentIsExpired(kind.expired, kind.url, isMediaUnavailable)
            val isLoading = attachmentIsLoading(isExpired, kind.url, isDownloadingFile)
            val fileURL = kind.url
            MessageBubble(
                style = style, timestamp = item.timestamp, sender = avatarSender,
                keepTimestampRoom = item.voiceNote != null,
                // Long-press Copy, as on a text bubble: a voice note's words
                // (and anything typed with it) are what the copy bubble used
                // to offer before it was folded in here.
                copyText = voiceNoteCopyText(item.voiceNote, kind.caption),
            ) {
                AttachmentFile(
                    filename = kind.filename,
                    sizeBytes = kind.sizeBytes,
                    caption = kind.caption,
                    isLoading = isLoading,
                    isExpired = isExpired,
                    onTap = if (fileURL != null && onTapFile != null) ({ onTapFile(FileTap(fileURL, kind.filename, kind.mime, kind.sizeBytes)) }) else null,
                    onSave = if (fileURL != null && onSaveFile != null) ({ onSaveFile(FileTap(fileURL, kind.filename, kind.mime, kind.sizeBytes)) }) else null,
                    isVoiceNote = item.voiceNote != null,
                    // A voice note's words sit under its chip, above anything
                    // typed with it.
                    belowChip = item.voiceNote?.let { note -> { VoiceNoteWords(note) } },
                )
            }
        }

        is TimelineItem.Kind.StateChange -> AmbientNotice(kind.text)

        is TimelineItem.Kind.ToolCall -> CappedCard { ToolCallCard(event = kind.event) }

        is TimelineItem.Kind.Diff -> CappedCard { DiffCard(event = kind.event) }

        is TimelineItem.Kind.LiveOutput -> CappedCard {
            LiveOutputCard(
                session = LiveOutputSessionStore.shared.session(kind.event),
                eventTimestamp = item.timestamp,
            )
        }

        is TimelineItem.Kind.ToolStreamLive -> CappedCard {
            ToolStreamCard(command = kind.command, text = kind.text, headTruncated = kind.headTruncated)
        }

        // A reminder folds to one line as wide as the timeline's notices; any
        // other ask keeps the card width.
        is TimelineItem.Kind.AskUser ->
            CappedCard(maxWidth = if (kind.event.isReminderCard) Dp.Infinity else 360.dp) {
                AskCard(
                    eventID = kind.eventID,
                    event = kind.event,
                    askViewModel = askViewModel,
                    isPromptAnswered = isPromptAnswered,
                    answerSummary = answerSummary,
                    timestamp = item.timestamp,
                )
            }

        // A consent card folds to one line as wide as the timeline's notices
        // once it is answered; until then it keeps the card width itself.
        is TimelineItem.Kind.AgentChatRequestCard ->
            CappedCard(maxWidth = Dp.Infinity) {
                AgentChatRequestCard(
                    request = kind.request,
                    state = agentChatState?.invoke(kind.eventID) ?: AgentChatCardState.Expired,
                    onApprove = { onAnswerAgentChat?.invoke(kind.eventID, kind.request, true) },
                    onDeny = { onAnswerAgentChat?.invoke(kind.eventID, kind.request, false) },
                    coordinatorBadge = coordinatorBadge?.invoke(kind.eventID, null),
                    foldsWhenSettled = true,
                    timestamp = item.timestamp,
                )
            }

        is TimelineItem.Kind.AskUserAnswer -> Unit // bookkeeping, never rendered

        is TimelineItem.Kind.AgentSpawnRequestCard ->
            CappedCard(maxWidth = Dp.Infinity) {
                AgentSpawnRequestCard(
                    request = kind.request,
                    state = agentSpawnState?.invoke(kind.eventID, kind.request) ?: AgentSpawnCardState.Unavailable,
                    onApprove = { onAnswerAgentSpawn?.invoke(kind.eventID, kind.request, AgentSpawnDecision.APPROVE) },
                    onDeny = { onAnswerAgentSpawn?.invoke(kind.eventID, kind.request, AgentSpawnDecision.DENY) },
                    onOpen = onOpenSpawnedRoom,
                    coordinatorBadge = coordinatorBadge?.invoke(kind.eventID, kind.request),
                    onStopSession = onStopSession,
                    foldsWhenSettled = true,
                    timestamp = item.timestamp,
                )
            }

        is TimelineItem.Kind.PersonGrantCard ->
            CappedCard(maxWidth = 360.dp) {
                PersonGrantCard(
                    request = kind.request,
                    state = grantState?.invoke(kind.eventID) ?: GrantCardState.Unavailable,
                    onApprove = { excluded ->
                        onAnswerGrant?.invoke(kind.eventID, kind.request, GrantDecision.APPROVE, excluded)
                    },
                    onDecline = { onAnswerGrant?.invoke(kind.eventID, kind.request, GrantDecision.DECLINE, emptyList()) },
                    keepLevel = grantKeepLevel?.invoke(kind.eventID, kind.request) ?: kind.request.keepLevel,
                    onKeepLevelChange = { level -> onGrantKeepLevelChange?.invoke(kind.eventID, level) },
                )
            }

        is TimelineItem.Kind.ContactInviteAskCard ->
            CappedCard(maxWidth = 360.dp) {
                ContactInviteAskCard(
                    ask = kind.ask,
                    state = inviteAsks?.state?.invoke(kind.eventID, kind.ask) ?: InviteAskState.Unavailable,
                    onApprove = { inviteAsks?.answer?.invoke(kind.eventID, kind.ask, true) },
                    onDecline = { inviteAsks?.answer?.invoke(kind.eventID, kind.ask, false) },
                )
            }

        // A modest, centered status line — the same ambient-notice treatment
        // as a state-change row, not a card: the durable resolution is
        // rendered inline on the card itself (above) via agentSpawnState;
        // this row exists so the outcome — and, for a `started` outcome, the
        // Open action — is still visible after its card has scrolled out of
        // the visible window.
        is TimelineItem.Kind.SpawnOutcomeRow -> SpawnOutcomeNotice(
            outcome = kind.outcome,
            onOpen = onOpenSpawnedRoom,
        )

        // Tracker marker (apple #186 / #210): a compact card or a one-line
        // note, capped like the ask-user card. Deliberately no bubble and no
        // images — the row costs no more than a text row.
        is TimelineItem.Kind.ItemMarker ->
            CappedCard(maxWidth = 360.dp) {
                ItemInlineCard(
                    marker = kind.marker,
                    onOpen = onOpenItem?.let { open -> { open(kind.marker.itemID) } },
                )
            }

        // Mission markers (apple #209): a milestone card, capped like the
        // item card, and a one-line mission notice. Both open the mission.
        is TimelineItem.Kind.MilestoneMarker ->
            CappedCard(maxWidth = 360.dp) {
                MilestoneCard(
                    marker = kind.marker,
                    onOpen = onOpenMission?.let { open -> { open(kind.marker.missionID) } },
                )
            }

        is TimelineItem.Kind.MissionMarker ->
            MissionNotice(
                marker = kind.marker,
                onOpen = onOpenMission?.let { open -> { open(kind.marker.missionID) } },
                modifier = Modifier.padding(horizontal = 16.dp),
            )

        is TimelineItem.Kind.RoutineMarker -> AmbientNotice(kind.marker.text)

        is TimelineItem.Kind.CoordinatorMarker -> AmbientNotice(kind.marker.text)

        is TimelineItem.Kind.ConsentDecision -> AmbientNotice(kind.decision.text)

        is TimelineItem.Kind.SystemNotice -> SystemNoticeRow(
            notice = kind.notice,
            timestamp = item.timestamp,
            modifier = Modifier.padding(horizontal = 16.dp),
        )

        is TimelineItem.Kind.ActivityIndicator -> ActivityIndicatorRow(label = kind.label)

        is TimelineItem.Kind.Unknown -> AmbientNotice(
            if (kind.eventType == "m.room.encrypted") "Encrypted message — waiting for key"
            else "[unsupported event: ${kind.eventType}]",
        )
    }
}

@Composable
private fun CappedCard(maxWidth: androidx.compose.ui.unit.Dp = CardMaxWidth, content: @Composable () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Column(modifier = Modifier.widthIn(max = maxWidth)) { content() }
    }
}

@Composable
private fun AmbientNotice(text: String) {
    if (text.isEmpty()) return
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    )
}

/**
 * The [TimelineItem.Kind.SpawnOutcomeRow] treatment: [AmbientNotice]'s status
 * line, plus an "Open" action underneath when [SpawnOutcome.openRoomId] says
 * this outcome carries one — the one place besides the card's own
 * `ResolvedRow` ([chat.matron.android.designsystem.AgentSpawnRequestCard])
 * that a `started` outcome's room id is reachable from.
 */
@Composable
private fun SpawnOutcomeNotice(outcome: SpawnOutcome, onOpen: (roomId: String) -> Unit) {
    val text = outcome.displayLine
    if (text.isEmpty()) return
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        outcome.openRoomId?.let { roomId ->
            TextButton(onClick = { onOpen(roomId) }) { Text("Open") }
        }
    }
}

/**
 * Inline ask-user card. Binds the cached per-prompt [AskUserSheetViewModel] when
 * the resolvers are wired (production); otherwise renders a static, non-
 * interactive card (previews/tests).
 */
@Composable
private fun AskCard(
    eventID: String,
    event: AskUserEvent,
    askViewModel: ((String) -> AskUserSheetViewModel?)?,
    isPromptAnswered: ((String) -> Boolean)?,
    answerSummary: ((String) -> String?)?,
    timestamp: Instant?,
) {
    val vm = askViewModel?.invoke(eventID)
    if (vm == null || isPromptAnswered == null || answerSummary == null) {
        AskUserCard(
            event = event,
            isAnswered = false,
            answerSummary = null,
            textInput = "",
            onTextChange = {},
            selectedChoiceIDs = emptySet(),
            onToggleChoice = {},
            onPickChoice = {},
            onPickBoolean = {},
            isSending = false,
            isExpired = false,
            onSend = {},
            foldsReminder = true,
            timestamp = timestamp,
        )
        return
    }
    AskUserCardHost(
        viewModel = vm,
        isAnswered = isPromptAnswered(eventID),
        answerSummary = answerSummary(eventID),
        timestamp = timestamp,
    )
}

@Composable
private fun AskUserCardHost(
    viewModel: AskUserSheetViewModel,
    isAnswered: Boolean,
    answerSummary: String?,
    timestamp: Instant?,
) {
    val scope = rememberCoroutineScope()
    val isSending by viewModel.isSending.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()

    var text by remember { mutableStateOf(viewModel.textInput) }
    var selected by remember { mutableStateOf(viewModel.selectedChoiceIDs) }
    // Re-render the card into its expired state when the deadline passes:
    // isExpired reads the clock, so an explicit tick forces a re-read.
    var expiryTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(viewModel.promptEventID) {
        viewModel.awaitExpiry { expiryTick++ }
    }
    val isExpired = remember(expiryTick) { viewModel.isExpired }
    val isEditing by viewModel.isEditing.collectAsStateWithLifecycle()
    val isSendingEdit by viewModel.isSendingEdit.collectAsStateWithLifecycle()
    val editError by viewModel.editError.collectAsStateWithLifecycle()
    var editText by remember(isEditing) { mutableStateOf(viewModel.editText) }

    AskUserCard(
        event = viewModel.event,
        isAnswered = isAnswered,
        answerSummary = answerSummary,
        textInput = text,
        onTextChange = { text = it; viewModel.textInput = it },
        selectedChoiceIDs = selected,
        onToggleChoice = { id ->
            val next = if (id in selected) selected - id else selected + id
            selected = next
            viewModel.selectedChoiceIDs = next
        },
        onPickChoice = { id ->
            viewModel.selectedChoiceIDs = setOf(id)
            scope.launch { viewModel.send() }
        },
        onPickBoolean = { value ->
            viewModel.booleanAnswer = value
            scope.launch { viewModel.send() }
        },
        isSending = isSending,
        isExpired = isExpired,
        onSend = { scope.launch { viewModel.send() } },
        error = error,
        edit = if (viewModel.offersEdit || isEditing) {
            chat.matron.android.designsystem.QueuedEditControls(
                text = editText,
                onTextChange = { editText = it; viewModel.editText = it },
                isEditing = isEditing,
                isBusy = isSendingEdit,
                canSave = editText.isNotBlank(),
                error = editError,
                holdMinutes = viewModel.holdMinutes,
                onEdit = { scope.launch { viewModel.beginEdit() } },
                onSave = { scope.launch { viewModel.saveEdit() } },
                onCancel = { scope.launch { viewModel.cancelEdit() } },
            )
        } else {
            null
        },
        foldsReminder = true,
        timestamp = timestamp,
    )
}

/**
 * Whether an attachment renders as Expired — the port of TimelineItemView.swift's
 * per-row derivation (apple #139): the payload tombstone (fresh syncs) OR a 404
 * discovered at fetch time ([ChatViewModel.isMediaUnavailable]; already-synced
 * clients never re-fetch the rewritten event). Pure for testability.
 */
internal fun attachmentIsExpired(
    tombstoned: Boolean,
    url: String?,
    isMediaUnavailable: ((String) -> Boolean)?,
): Boolean = tombstoned || (url?.let { isMediaUnavailable?.invoke(it) } ?: false)

/**
 * Whether the file chip shows its downloading spinner — only while genuinely
 * downloadable: an expired chip never spins (apple #139 tightened #138's rule).
 */
internal fun attachmentIsLoading(
    isExpired: Boolean,
    url: String?,
    isDownloadingFile: ((String) -> Boolean)?,
): Boolean = !isExpired && (url?.let { isDownloadingFile?.invoke(it) } ?: false)

/**
 * Whether a [TimelineItem] should render at all — the port of
 * `TimelineItemView.shouldRender(_:)`. Hides state-change rows (meta-noise in a
 * bot chat) and button-response answers (pendingAsk bookkeeping).
 */
fun timelineItemShouldRender(item: TimelineItem): Boolean = when (item.kind) {
    is TimelineItem.Kind.StateChange -> false
    is TimelineItem.Kind.AskUserAnswer -> false
    else -> true
}

/**
 * Sender name to pass into `MessageBubble`'s `sender` param for this row, or
 * `null` for no avatar — the port of `TimelineItemView.avatarSender(for:
 * hasMultipleSenders:)` (apple #141). Own messages never get one; non-own
 * messages only get one in a multi-sender room
 * (`ChatViewModel.hasMultipleSenders`) — 1:1 chats render unchanged.
 * `item.sender` is already the clean display name by this point
 * (`JournalTimelineMapper.displayName(sender)` stripped the `agent:`/`user:`
 * prefix), so no further processing is needed here.
 *
 * Also excludes the mid-turn streaming placeholder row
 * (`TimelineItem.isEphemeralStreamingPlaceholder`) even when
 * [hasMultipleSenders] is true — it hardcodes `sender = "agent"`, which is
 * not a real sender identity, so drawing an avatar for it would flash the
 * wrong-coloured circle on the in-flight bubble before the durable row lands
 * and it jumps to the real one (Cursor Bugbot on apple #141 — the
 * render-side twin of the `hasMultipleSenders` count fix; both read the same
 * `TimelineItem` property so they can't drift apart again).
 */
fun timelineAvatarSender(item: TimelineItem, hasMultipleSenders: Boolean): String? {
    if (item.isOwn || !hasMultipleSenders || item.isEphemeralStreamingPlaceholder) return null
    return item.sender
}

/**
 * Display name for a sender id — the port of `TimelineItemView.displayName(for:)`.
 * Takes the local part without the leading `@` sigil, falling back to the input
 * for genuinely malformed ids.
 */
fun timelineDisplayName(senderID: String): String {
    val withoutSigil = if (senderID.startsWith("@")) senderID.drop(1) else senderID
    return withoutSigil.split(":").firstOrNull()?.takeIf { it.isNotEmpty() } ?: senderID
}

/// The file behind a queued image's `file:` URL (see
/// `JournalTimelineService.pendingMediaItem`), or null for any other URL.
internal fun queuedImageFile(url: String?): java.io.File? {
    if (url == null || !url.startsWith("file:")) return null
    return runCatching { java.io.File(java.net.URI(url)) }.getOrNull()
}

/// What a timeline image tap hands up: the resolved Coil model plus the
/// media URL it came from, so the fullscreen viewer can locate the image in
/// the conversation's gallery and step to its neighbours (apple #175).
data class TappedImage(val url: String?, val model: Any, val name: String? = null)

/// What an invite ask card in the timeline reads and calls: its state and
/// the answer. An approved link is shown by the shell, not the card.
class InviteAskHost(
    val state: (eventID: String, ask: ContactInviteAsk) -> InviteAskState,
    val answer: (eventID: String, ask: ContactInviteAsk, approve: Boolean) -> Unit,
)

/// A voice note's words, under its chip: what was said, marked off by a bar
/// at the leading edge so it reads apart from anything typed with it.
/// "Transcribing…" while the journal is still working on them; nothing when
/// no words are known.
@Composable
internal fun VoiceNoteWords(note: VoiceNoteTranscript) {
    when (note) {
        is VoiceNoteTranscript.Words -> Row(
            Modifier
                .height(IntrinsicSize.Min)
                .semantics(mergeDescendants = true) {}
                .testTag("voice-note-transcript"),
        ) {
            Box(
                Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(1.5.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
            )
            Spacer(Modifier.width(8.dp))
            Text(note.words, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
        VoiceNoteTranscript.Transcribing -> Text(
            "Transcribing…",
            style = MaterialTheme.typography.bodyMedium,
            fontStyle = FontStyle.Italic,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        VoiceNoteTranscript.None -> {}
    }
}

/// What long-press Copy puts on the clipboard for a voice note: its words,
/// then the caption typed with it. `null` (no menu) for any other file, or a
/// note whose words are not known.
internal fun voiceNoteCopyText(note: VoiceNoteTranscript?, caption: String?): String? {
    val words = (note as? VoiceNoteTranscript.Words)?.words ?: return null
    return if (caption.isNullOrEmpty()) words else "$words\n\n$caption"
}
