package chat.matron.android.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.unit.dp
import chat.matron.android.events.AgentSpawnCardState
import chat.matron.android.events.AgentSpawnRequest
import chat.matron.android.events.CoordinatorConsentBadge
import chat.matron.android.events.SpawnOutcome
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import chat.matron.android.events.compactLine
import java.time.Instant

/// The agent-spawn consent card, inline in the timeline — one agent asking
/// to spawn a child session on another of the user's devices, and the two
/// buttons that answer it.
///
/// Mirrors [AgentChatRequestCard] with one difference downstream of
/// [AgentSpawnCardState]'s own doc: [state]'s `Resolved` case is never a
/// locally-remembered decision, only the journal's own `spawn_outcome` event
/// — so a `started` outcome carries the spawned
/// room's id, and the resolved row offers an [onOpen] deep link to it.
@Composable
fun AgentSpawnRequestCard(
    request: AgentSpawnRequest,
    state: AgentSpawnCardState,
    /// Answers this one request. There is no standing consent to grant: the
    /// next ask from the same pair gets its own card.
    onApprove: () -> Unit,
    onDeny: () -> Unit,
    /// Jumps to the spawned session's room — `prepareConversation` then
    /// `navigate`, wired all the way from the nav host (agent-spawn-card
    /// plan Task 3; see `MainActivity.openConversationCallback`).
    onOpen: (roomId: String) -> Unit,
    modifier: Modifier = Modifier,
    /// The Coordinator's answer, when it gave one, and its Stop session.
    coordinatorBadge: CoordinatorConsentBadge? = null,
    /// Stops the spawned session the badge names. Null omits the button.
    onStopSession: ((convoID: String) -> Unit)? = null,
    /// In a timeline: once settled, the card folds to one line
    /// ([CompactCardRow]) that opens it again, with Open on the line when the
    /// session started; the full card keeps to [CONSENT_CARD_TIMELINE_WIDTH]
    /// itself. Off elsewhere (item detail).
    foldsWhenSettled: Boolean = false,
    /// The line's time, when folded.
    timestamp: Instant? = null,
    initiallyExpanded: Boolean = false,
) {
    if (!foldsWhenSettled) {
        AgentSpawnRequestCardBody(request, state, onApprove, onDeny, onOpen, modifier, coordinatorBadge, onStopSession)
        return
    }
    val line = request.compactLine(state)
    if (line == null) {
        AgentSpawnRequestCardBody(
            request, state, onApprove, onDeny, onOpen, modifier.widthIn(max = CONSENT_CARD_TIMELINE_WIDTH), coordinatorBadge, onStopSession,
        )
        return
    }
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    val roomId = (state as? AgentSpawnCardState.Resolved)?.outcome?.openRoomId
    CompactCardRow(
        line = line,
        timestamp = timestamp,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        modifier = modifier,
        trailing = {
            if (roomId != null) {
                TextButton(onClick = { onOpen(roomId) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                    Text("Open", style = MaterialTheme.typography.labelMedium)
                }
            }
        },
    ) {
        AgentSpawnRequestCardBody(
            request, state, onApprove, onDeny, onOpen, Modifier.widthIn(max = CONSENT_CARD_TIMELINE_WIDTH), coordinatorBadge, onStopSession,
        )
    }
}

/// The width a consent card keeps to in a timeline.
val CONSENT_CARD_TIMELINE_WIDTH = 360.dp

@Composable
private fun AgentSpawnRequestCardBody(
    request: AgentSpawnRequest,
    state: AgentSpawnCardState,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
    onOpen: (roomId: String) -> Unit,
    modifier: Modifier,
    coordinatorBadge: CoordinatorConsentBadge?,
    onStopSession: ((convoID: String) -> Unit)?,
) {
    val busy = state is AgentSpawnCardState.Sending

    Column(
        modifier
            .shadow(2.dp, RoundedCornerShape(12.dp))
            .clip(RoundedCornerShape(12.dp))
            .background(MatronThemeColors.current.bubbleBot)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            "Agent spawn request",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            request.headline,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        // From/Target spelled out. The headline may just be the topic, and a
        // device can be running many sessions — these say which one asked
        // and which one is being asked to run the child.
        Detail("From", request.fromLabel)
        Detail("Target", request.targetLabel)
        // workdir defaults to "" when the journal had no value — omit the row
        // rather than render a label with nothing after it.
        if (request.workdir.isNotBlank()) Detail("Folder", request.workdir)
        // What the child will run, when the journal says (only newer cards
        // carry it — older ones draw exactly as before).
        RunsDetail(request)
        // The full, unapproved seed prompt — the whole point of asking first.
        Text(
            request.task,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )

        coordinatorBadge?.let { CoordinatorConsentBadgeView(badge = it, onStopSession = onStopSession) }

        when (state) {
            // The badge above says who decided and why; until the journal
            // reports the outcome there is nothing left to press.
            is AgentSpawnCardState.AnsweredByCoordinator -> if (state.approved) Text(
                "Waiting for the session to start…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            is AgentSpawnCardState.Resolved -> ResolvedRow(outcome = state.outcome, onOpen = onOpen)

            // Stopped waiting with no durable outcome behind it (a 409, or no
            // answerer wired) — never the journal's own "expired" copy, which
            // is reserved for a real spawn_outcome event.
            AgentSpawnCardState.Unavailable -> Text(
                "This request is no longer waiting for an answer.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            else -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = onDeny, enabled = !busy) { Text("Decline") }
                    Button(onClick = onApprove, enabled = !busy) { Text("Approve") }
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp))
                }
            }
        }

        (state as? AgentSpawnCardState.Failed)?.let {
            Text(
                it.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/// Icon + copy for a resolved card, with the "Open" deep link a `started`
/// outcome (and only that one) carries a room id for.
@Composable
private fun ResolvedRow(outcome: SpawnOutcome, onOpen: (roomId: String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                resolvedIcon(outcome.outcome),
                contentDescription = null,
                tint = if (outcome.outcome == "started") MatronGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Text(
                outcome.displayLine,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        outcome.openRoomId?.let { roomId ->
            TextButton(onClick = { onOpen(roomId) }) { Text("Open") }
        }
    }
}

private fun resolvedIcon(outcome: String) = when (outcome) {
    "started" -> Icons.Filled.RocketLaunch
    "declined" -> Icons.Filled.Cancel
    "expired" -> Icons.Filled.HourglassEmpty
    "failed" -> Icons.Filled.Error
    else -> Icons.Filled.CheckCircle
}

/// What the child will run. A fallback model is a chip of its own rather than
/// one more word in the line: it is not what the ask or the box chose, and the
/// user should see that before approving.
@Composable
private fun RunsDetail(request: AgentSpawnRequest) {
    val runs = request.runsLine
    val fallback = request.fallbackLine
    if (runs == null && fallback == null) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (runs != null) Detail("Runs", runs) else DetailLabel("Runs")
        fallback?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .background(MatronOrange.copy(alpha = 0.18f), CircleShape)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}

@Composable
private fun DetailLabel(label: String) {
    Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Detail(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        DetailLabel(label)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}
