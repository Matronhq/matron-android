package chat.matron.android.designsystem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/// Settled-empty placeholder for the chat timeline. Shown only after the
/// timeline has definitively yielded an empty snapshot — never while still
/// waiting for the first snapshot to arrive, otherwise a slow first sync would
/// flash this on every chat open.
///
/// Mirrors iOS's `ContentUnavailableView` "intentionally empty" convention:
/// a large muted icon over a title and a call-to-action line.
@Composable
fun EmptyChatPlaceholder(botName: String, modifier: Modifier = Modifier, offline: Boolean = false) {
    val (title, detail) = emptyChatText(botName, offline)
    val label = "$title $detail"
    Column(
        modifier
            .fillMaxSize()
            .padding(32.dp)
            .semantics(mergeDescendants = true) { contentDescription = label },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.AutoMirrored.Outlined.Chat,
            contentDescription = null,
            modifier = Modifier.size(52.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            title.removeSuffix("."),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(top = 12.dp),
        )
        Text(
            detail,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/// The empty chat's two lines. With no connection an empty chat is far
/// more likely one this phone never loaded than one with nothing in it, so
/// it says that instead of inviting a first message.
fun emptyChatText(botName: String, offline: Boolean): Pair<String, String> =
    if (offline) "You're offline." to "This chat hasn't been loaded on this phone yet."
    else "No messages yet." to "Say hi to $botName below."

/// The line a chat shows above its messages while there is no connection.
const val CHAT_OFFLINE_NOTICE = "You're offline. Showing what's saved on this phone."
