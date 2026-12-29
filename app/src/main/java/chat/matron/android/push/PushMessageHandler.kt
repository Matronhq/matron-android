package chat.matron.android.push

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/// Turns one FCM data message into what the shade shows. Separate from the
/// FirebaseMessagingService so tests (and the screenshot test) can drive it
/// with a plain map.
class PushMessageHandler(
    private val notifier: PushNotifier,
    /// This device's private key, or null when it has none.
    private val privateKey: () -> ByteArray?,
    /// Whether an account is signed in: a message that lands after sign-out
    /// (sent before the journal heard of it) is dropped.
    private val signedIn: () -> Boolean,
    /// Changes at every sign-out. A post is dropped if it changed since the
    /// message arrived (checked under the notifier's lock: see endSession).
    private val generation: () -> Long = { 0L },
    /// Whether an item is still open and awaiting the user, as the journal
    /// has it now; null when that can't be read.
    private val itemNeedsUser: suspend (itemID: String) -> Boolean? = { null },
    /// How long a badge message may spend asking. The service handles one
    /// message at a time, so the next alert waits behind it.
    private val askLimit: Duration = 5.seconds,
) {
    /// What was done with [data]; for tests and logs.
    enum class Outcome { SHOWN, NOT_SHOWN, CLEARED, UPDATED, IGNORED }

    fun handle(data: Map<String, String>): Outcome {
        val message = PushMessage.parse(data) ?: return Outcome.IGNORED
        val started = generation()
        if (!signedIn()) return Outcome.IGNORED
        return when (message) {
            is PushMessage.Read -> {
                notifier.cancelConversation(message.convoID)
                Outcome.CLEARED
            }
            is PushMessage.Badge -> {
                clearSettledItems { generation() == started }
                notifier.updateNumber(message.badge) { generation() == started }
                Outcome.UPDATED
            }
            is PushMessage.Alert -> {
                // Anything that goes wrong opening the box leaves the fixed
                // text: a notification is never dropped for want of content.
                val content = message.box?.let { box -> privateKey()?.let { PushBox.content(box, it) } }
                val posted = notifier.show(PushDisplay.of(message, content)) { generation() == started }
                if (posted) Outcome.SHOWN else Outcome.NOT_SHOWN
            }
        }
    }

    /// Takes off the shade the notifications of items that no longer await
    /// the user. The journal is asked about each one, even when the count is
    /// 0: messages can arrive out of order, and an old count must not take
    /// away a newer question. One it can't answer for stays.
    private fun clearSettledItems(stillValid: () -> Boolean) {
        val shown = notifier.shownItems()
        if (shown.isEmpty()) return
        runBlocking {
            withTimeoutOrNull(askLimit) {
                for (item in shown) launch {
                    if (itemNeedsUser(item.itemID) == false) notifier.cancelItem(item, stillValid)
                }
            }
        }
    }
}
