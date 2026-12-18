package chat.matron.android.push

import chat.matron.android.journal.ItemsProviding
import chat.matron.android.models.ItemState
import chat.matron.android.models.TrackerComment
import chat.matron.android.models.TrackerItem
import java.util.UUID
import kotlinx.coroutines.CancellationException

/// Decides whether a button tapped on an item's notification may be sent as
/// it is, judged from the item as the journal has it now. Port of
/// matron-apple's `NotificationAnswerCheck`.
///
/// A notification shows only a title and a short body. Some questions must
/// be answered where the user can see all of them, so a tap on the
/// notification opens the item instead of answering:
/// - a consent card (an agent asking to start a session, a room, a contact
///   or a share), whose card shows the full request;
/// - a question whose answer must be signed with the approval key;
/// - a question that takes several answers at once.
///
/// A button the item no longer offers (already answered, replaced, or the
/// item is closed or gone) is never sent either.
object NotificationAnswerCheck {
    enum class Verdict {
        /// Send the label as the answer.
        SEND,
        /// Don't answer from the notification: open the item to answer it.
        OPEN_IN_APP,
        /// The button no longer matches the item: open it to see where it stands.
        STALE,
    }

    fun verdict(label: String, replyTo: String?, item: TrackerItem, comments: List<TrackerComment>): Verdict {
        if (item.state != ItemState.OPEN) return Verdict.STALE
        if (item.isConsentAsk || item.consentKind != null) return Verdict.OPEN_IN_APP
        if (item.stepUp) return Verdict.OPEN_IN_APP
        if (replyTo != null) {
            val asked = comments.firstOrNull { it.id == replyTo } ?: return Verdict.STALE
            if (asked.stepUp || asked.multiSelect) return Verdict.OPEN_IN_APP
            if (asked.chosenAction != null || label !in asked.actions) return Verdict.STALE
            return Verdict.SEND
        }
        if (item.multiSelect) return Verdict.OPEN_IN_APP
        if (item.chosenAction != null || label !in item.actions) return Verdict.STALE
        return Verdict.SEND
    }

    /// Answers [answer] if [verdict] lets it: reads the item fresh from
    /// [api] first, and sends nothing when it can't be read (gone, another
    /// account's item, no connection) or must be answered in the app.
    suspend fun answer(answer: PushNotificationActions.Answer, api: ItemsProviding): NotificationAnswerOutcome {
        val current = try {
            api.item(answer.itemID)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return NotificationAnswerOutcome.OPEN_IN_APP
        }
        if (verdict(answer.label, answer.replyTo, current.item, current.comments) != Verdict.SEND) {
            return NotificationAnswerOutcome.OPEN_IN_APP
        }
        return try {
            api.commentItem(
                id = answer.itemID, body = answer.label, attachments = emptyList(),
                idempotencyKey = UUID.randomUUID().toString(), action = answer.label,
                replyTo = answer.replyTo, replaces = null, selected = null,
            )
            NotificationAnswerOutcome.SENT
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NotificationAnswerOutcome.UNCONFIRMED
        }
    }
}

/// What became of a button tapped on an item's notification.
enum class NotificationAnswerOutcome {
    /// The journal took it.
    SENT,
    /// It may or may not have arrived.
    UNCONFIRMED,
    /// It wasn't sent: the question has to be answered in the app (or the
    /// item couldn't be read to check it).
    OPEN_IN_APP,
}
