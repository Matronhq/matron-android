package chat.matron.android.designsystem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.matron.android.models.ItemAwaiting
import chat.matron.android.models.ItemKind
import chat.matron.android.models.ItemResolution
import chat.matron.android.models.ItemState
import chat.matron.android.models.TrackerItem
import chat.matron.android.models.inlineAttachmentRefsAsCaptions
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage

/// `#61` when the item belongs to a mission, else `null`. Deliberately bare:
/// `#61` may name an item, a mission or a milestone, and an item can carry a
/// `missionNum` for a mission this device cannot read, so the chip never
/// tries to resolve a title.
fun itemMissionChipText(item: TrackerItem): String? = item.missionNum?.let { "#$it" }

/// The row's one-line state caption, or `null` for a plain open item. A
/// notice waiting on the user is "To read", and one closed by its Seen tap
/// (the journal closes it as done) is "Seen".
fun itemRowStatusCaption(item: TrackerItem): String? = when {
    item.needsUser && item.kind == ItemKind.NOTICE -> "To read"
    item.needsUser -> "Needs you"
    item.kind == ItemKind.NOTICE && item.state == ItemState.CLOSED && item.resolution == ItemResolution.DONE -> "Seen"
    item.state == ItemState.CLOSED && item.resolution != null -> ItemGlyph.label(item.resolution)
    item.awaiting == ItemAwaiting.AGENT -> "With the agent"
    else -> null
}

/// Whether the row's title is drawn in the lighter, secondary style: a
/// notice is something to read, not to act on, so it must not shout like the
/// questions and decisions beside it.
fun itemRowTitleIsSecondary(item: TrackerItem): Boolean = item.kind == ItemKind.NOTICE

/// The row's full TalkBack announcement. Pure so the rule is pinned without
/// rendering: `semantics(mergeDescendants)` with an explicit
/// `contentDescription` REPLACES the merged children, so every fact the
/// reader should hear — the mission chip included — is folded in here.
fun itemRowAccessibilityLabel(item: TrackerItem, closedCaption: String? = null): String =
    "${ItemGlyph.label(item.kind)} ${item.num}, ${item.title}" +
        (if (item.needsUser) (if (item.kind == ItemKind.NOTICE) ", to read" else ", needs you") else "") +
        (closedCaption?.let { ", ${it.replace(" · ", ", ")}" } ?: "") +
        (itemMissionChipText(item)?.let { ", mission $it" } ?: "") +
        (item.attributionText?.let { ", $it" } ?: "")

/// One tracker item in the list: kind glyph, `#num`, title, a one-line body
/// preview, origin (All scope), state caption, comment count, and a thumbnail
/// of the first image attachment. Ported from matron-apple's `ItemRow`.
/// [thumbnail] is a Coil model (bytes, URL, file) or `null`. [closedCaption]
/// replaces the state caption — For you's Done tab passes
/// [ItemGlyph.closedCaption] so the row also says when.
@Composable
fun ItemRow(
    item: TrackerItem,
    modifier: Modifier = Modifier,
    origin: String? = null,
    thumbnail: Any? = null,
    closedCaption: String? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { contentDescription = itemRowAccessibilityLabel(item, closedCaption) },
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            ItemGlyph.icon(item.kind),
            contentDescription = null,
            tint = ItemGlyph.tint(item.kind),
            modifier = Modifier.padding(top = 2.dp).size(20.dp),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
                Text(
                    "#${item.num}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 3.dp),
                )
                // A notice reads lighter than the asks around it: regular
                // weight, secondary colour (see `itemRowTitleIsSecondary`).
                val secondaryTitle = itemRowTitleIsSecondary(item)
                Text(
                    item.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (secondaryTitle) FontWeight.Normal else FontWeight.Medium,
                    color = if (secondaryTitle) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // Decided on the caption form: a body that is only an
            // empty-caption ref has no preview line at all.
            val preview = inlineAttachmentRefsAsCaptions(item.body)
            if (preview.isNotBlank()) {
                Text(
                    preview.replace("\n", " "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val tertiary = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
                if (origin != null) {
                    Text(
                        origin, style = MaterialTheme.typography.labelSmall, color = tertiary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                    )
                }
                itemMissionChipText(item)?.let { chip ->
                    Text(chip, style = MaterialTheme.typography.labelSmall, color = tertiary)
                }
                item.attributionText?.let { by ->
                    Text(by, style = MaterialTheme.typography.labelSmall, color = tertiary, maxLines = 1)
                }
                (closedCaption ?: itemRowStatusCaption(item))?.let { caption ->
                    Text(
                        caption,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (item.needsUser) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (item.needsUser && item.kind != ItemKind.NOTICE) MatronOrange else tertiary,
                    )
                }
                if (item.commentCount > 0) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.ChatBubbleOutline, contentDescription = null, tint = tertiary, modifier = Modifier.size(12.dp))
                        Spacer(Modifier.width(3.dp))
                        Text("${item.commentCount}", style = MaterialTheme.typography.labelSmall, color = tertiary)
                    }
                }
            }
        }
        if (thumbnail != null) {
            AsyncImage(
                // A list-row thumbnail stays still.
                model = AnimatedImages.still(LocalContext.current, thumbnail),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(40.dp).clip(RoundedCornerShape(6.dp)),
            )
        } else if (item.hasImage) {
            Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Image, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/// A single "Pending" row: muted kind glyph + title + a "Sending…" /
/// "Failed — will retry" caption. Deliberately not [ItemRow]-based — the row
/// has no `#num` (the server hasn't minted one yet) and needs a send-state
/// caption [ItemRow] has no slot for.
@Composable
fun PendingItemRow(
    kind: ItemKind,
    title: String,
    isFailed: Boolean,
    modifier: Modifier = Modifier,
    refusedReason: String? = null,
    onRetry: () -> Unit = {},
    onDiscard: () -> Unit = {},
) {
    Column(modifier = modifier.fillMaxWidth()) {
        // The item's own line reads as one thing; Retry and Discard sit
        // outside it so a screen reader reaches each as its own button.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) { contentDescription = pendingItemRowLabel(title, isFailed, refusedReason) },
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                ItemGlyph.icon(kind), contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp).size(20.dp),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    pendingItemRowCaption(isFailed, refusedReason),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (refusedReason != null) MatronRed else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (refusedReason != null) {
            Row(Modifier.padding(start = 30.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.TextButton(onClick = onRetry) { Text("Retry") }
                androidx.compose.material3.TextButton(onClick = onDiscard) { Text("Discard") }
            }
        }
    }
}

/// A new item still on its way says it is sending, or waiting when an
/// earlier try did not get through; only one the journal refused says
/// failed, with the journal's reason.
fun pendingItemRowCaption(isFailed: Boolean, refusedReason: String? = null): String = when {
    refusedReason != null -> "Failed: $refusedReason"
    isFailed -> "Waiting to send"
    else -> "Sending…"
}

fun pendingItemRowLabel(title: String, isFailed: Boolean, refusedReason: String? = null): String = when {
    refusedReason != null -> "$title, failed: $refusedReason"
    isFailed -> "$title, waiting to send"
    else -> "$title, sending"
}
