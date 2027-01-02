package chat.matron.android.push

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import chat.matron.android.MainActivity
import chat.matron.android.R
import kotlin.random.Random

/// What one notification shows, once its box (if any) is opened.
data class PushDisplay(
    val title: String,
    val subtitle: String?,
    val body: String,
    val convoID: String,
    val seq: Long?,
    val kind: String,
    val itemID: String?,
    val actions: List<String>,
    val replyTo: String?,
    val badge: Int?,
) {
    /// One notification per item, else one per conversation: a second
    /// question in a chat does not replace the first, and a follow-up on
    /// the same item replaces what it follows (the journal's collapse rule).
    val tag: String get() = itemID?.let { ITEM_TAG + it } ?: "convo:$convoID"

    companion object {
        const val ITEM_TAG = "item:"

        /// The fixed text for a kind, as the push relay words it for iOS.
        fun fallbackBody(kind: String): String = when (kind) {
            "attention" -> "Your agent needs you"
            "done" -> "Your agent finished its turn"
            else -> "New activity from your agent"
        }

        /// The alert as it will show: the opened box when there is one,
        /// else the text sent in the clear, else the fixed text.
        fun of(alert: PushMessage.Alert, content: PushContent?): PushDisplay =
            if (content != null) {
                PushDisplay(
                    title = content.title.ifEmpty { "Matron" },
                    subtitle = content.subtitle,
                    body = content.body,
                    convoID = content.convoID,
                    seq = content.seq ?: alert.seq,
                    kind = content.kind.ifEmpty { alert.kind },
                    itemID = content.item?.id ?: alert.itemID,
                    actions = content.item?.actions.orEmpty(),
                    replyTo = content.item?.replyTo,
                    badge = alert.badge,
                )
            } else {
                // With a box that could not be opened, the clear text is
                // ignored even if present: the journal never sends both.
                val clear = alert.box == null && !alert.title.isNullOrEmpty()
                PushDisplay(
                    title = if (clear) alert.title!! else "Matron",
                    subtitle = null,
                    body = if (clear) alert.body.orEmpty() else fallbackBody(alert.kind),
                    convoID = alert.convoID,
                    seq = alert.seq,
                    kind = alert.kind,
                    itemID = alert.itemID,
                    actions = emptyList(),
                    replyTo = null,
                    badge = alert.badge,
                )
            }
    }
}

/// Builds and posts Matron's notifications: a channel per kind, a tap that
/// opens the chat or the item, and the item's buttons.
class PushNotifier(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val system = context.getSystemService(NotificationManager::class.java) ?: return
        for (channel in Channel.entries) {
            if (system.getNotificationChannel(channel.id) != null) continue
            system.createNotificationChannel(
                NotificationChannel(channel.id, channel.title, channel.importance).apply {
                    description = channel.description
                    setShowBadge(true)
                },
            )
        }
    }

    /// Posts [display], replacing any notification with the same tag.
    /// [stillValid] is checked under the same lock as [endSession], just
    /// before posting. Returns false when nothing was posted.
    @SuppressLint("MissingPermission") // checked: areNotificationsEnabled
    fun show(display: PushDisplay, stillValid: () -> Boolean = { true }): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        ensureChannels()
        val channel = Channel.forKind(display.kind)
        val builder = NotificationCompat.Builder(context, channel.id)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(display.title)
            .setContentText(display.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(display.body))
            .setSubText(display.subtitle)
            .setPriority(channel.priority)
            .setCategory(if (display.kind == "activity") NotificationCompat.CATEGORY_MESSAGE else NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setOnlyAlertOnce(display.kind == "activity")
            .setContentIntent(openIntent(display))
            .addExtras(Bundle().apply { putString(PushNotificationActions.Key.CONVO_ID, display.convoID) })
        display.badge?.let { builder.setNumber(it) }
        val itemID = display.itemID
        // Buttons only where Android can insist on an unlock first (API 31+):
        // nobody answers from someone else's lock screen. Below that, a tap
        // on the notification opens the item to answer there.
        if (itemID != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            display.actions.forEachIndexed { index, label ->
                val intent = PushNotificationActions.fill(
                    Intent(context, PushActionReceiver::class.java).setData(intentUri(display.tag, index + 1)),
                    itemID = itemID, labels = display.actions, index = index,
                    replyTo = display.replyTo, tag = display.tag, title = display.title, convoID = display.convoID,
                )
                val pending = PendingIntent.getBroadcast(
                    context, requestCode(display.tag, index + 1), intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                // Answering is a decision: never from someone else's lock
                // screen (iOS asks for authentication on the same buttons).
                builder.addAction(
                    NotificationCompat.Action.Builder(0, label, pending)
                        .setAuthenticationRequired(true)
                        .build(),
                )
            }
        }
        return synchronized(lock) {
            stillValid() && post(display.tag, builder)
        }
    }

    /// Sign-out: runs [end] (which makes every [show] check fail from then
    /// on) and clears the shade, under the posting lock.
    fun endSession(end: () -> Unit) = synchronized(lock) {
        end()
        cancelAll()
    }

    /// Takes a conversation's notifications off the shade: it was read on
    /// another device.
    fun cancelConversation(convoID: String) = synchronized(lock) {
        for (n in listed()) {
            if (n.notification.extras?.getString(PushNotificationActions.Key.CONVO_ID) == convoID) cancel(n.tag)
        }
    }

    fun cancel(tag: String) = synchronized(lock) {
        latest[tag] = GONE
        manager.cancel(tag, NOTIFICATION_ID)
    }

    /// An item's notification on the shade; [posting] tells it from a later
    /// one about the same item.
    data class ShownItem(val itemID: String, val posting: Long)

    fun shownItems(): List<ShownItem> = synchronized(lock) {
        listed().filter { isLatest(it) && it.tag.startsWith(PushDisplay.ITEM_TAG) }
            .map { ShownItem(it.tag.removePrefix(PushDisplay.ITEM_TAG), posting(it)) }
    }

    /// Takes [item]'s notification away, unless it was posted again since:
    /// then it is a newer question on the same item.
    fun cancelItem(item: ShownItem, stillValid: () -> Boolean = { true }) = synchronized(lock) {
        if (stillValid() && item in shownItems()) cancel(PushDisplay.ITEM_TAG + item.itemID)
    }

    /// Gives the notifications already on the shade the number [count], which
    /// a launcher may show on the app's icon. Silent, and it posts nothing
    /// new: with an empty shade it does nothing.
    @SuppressLint("MissingPermission") // only what is already showing
    fun updateNumber(count: Int, stillValid: () -> Boolean = { true }) = synchronized(lock) {
        if (!stillValid()) return@synchronized
        for (n in listed().filter(::isLatest)) {
            val notification = n.notification
            if (notification.number == count) continue
            notification.number = count
            notification.flags = notification.flags or Notification.FLAG_ONLY_ALERT_ONCE
            // One posted by an earlier version of the app has no swipe
            // intent yet: it gets one now.
            val posting = posting(n)
            if (notification.deleteIntent == null && posting != 0L) {
                notification.deleteIntent = swipedIntent(n.tag, posting)
            }
            runCatching { manager.notify(n.tag, n.id, notification) }
        }
    }

    /// Matron's push notifications, as the system lists them. It posts and
    /// cancels a moment after it is told to and lists the old state until
    /// then: see [isLatest].
    private fun listed(): List<StatusBarNotification> {
        val system = context.getSystemService(NotificationManager::class.java) ?: return emptyList()
        return runCatching { system.activeNotifications }.getOrNull().orEmpty()
            .filter { it.id == NOTIFICATION_ID && it.tag != null }
    }

    /// The user swiped away the notification posted as [posting] under
    /// [tag]. From then on a changed number skips it, even while the system
    /// still lists it; and if a number changed in the moment of the swipe
    /// and brought it back, it goes again. A newer notification under the
    /// same tag stays.
    fun swiped(tag: String, posting: Long) = synchronized(lock) {
        val known = latest[tag]
        // A new process has no record of its own: go by what is on the shade.
        val stillThatOne = if (known != null) known == posting
        else listed().none { it.tag == tag && posting(it) != posting }
        if (stillThatOne) cancel(tag)
    }

    /// Posts what [builder] holds under an id of its own, with an intent
    /// that tells [swiped] when the user swipes it away. Call it under [lock].
    @SuppressLint("MissingPermission") // callers check areNotificationsEnabled
    private fun post(tag: String, builder: NotificationCompat.Builder): Boolean {
        val posting = Random.nextLong(1, Long.MAX_VALUE)
        val notification = builder.setDeleteIntent(swipedIntent(tag, posting)).build()
        notification.extras.putLong(POSTING, posting)
        return runCatching { manager.notify(tag, NOTIFICATION_ID, notification) }
            .onSuccess { latest[tag] = posting }.isSuccess
    }

    private fun posting(n: StatusBarNotification): Long = n.notification.extras?.getLong(POSTING) ?: 0L

    /// False for a notification already replaced or taken away that the
    /// system still lists: posting it again would bring it back.
    private fun isLatest(n: StatusBarNotification): Boolean = latest[n.tag].let { it == null || it == posting(n) }

    /// Sign-out: the previous account's notifications go.
    fun cancelAll() = synchronized(lock) {
        for (n in listed()) cancel(n.tag)
    }

    /// An answer the journal did not confirm must not vanish with the
    /// notification it was tapped on. A failure does not say whether it
    /// arrived, so this says only that it is unconfirmed; it carries no
    /// buttons, and a tap opens the item.
    fun showUnconfirmed(answer: PushNotificationActions.Answer, tag: String, title: String, convoID: String?) =
        showWithoutButtons(
            answer, tag, title, convoID, subtitle = "Not confirmed: ${answer.label}",
            body = "Your answer may not have reached the journal. Open the item to check before answering again.",
        )

    /// A tap the app would not send from the notification (see
    /// [NotificationAnswerCheck]): the notification comes back, with no
    /// buttons, asking the user to answer in the app. A tap on it opens the
    /// item.
    fun showAskToOpen(answer: PushNotificationActions.Answer, tag: String, title: String, convoID: String?) =
        showWithoutButtons(
            answer, tag, title, convoID, subtitle = "Not sent: ${answer.label}",
            body = "Open this in Matron to answer it.",
        )

    @SuppressLint("MissingPermission")
    private fun showWithoutButtons(
        answer: PushNotificationActions.Answer, tag: String, title: String, convoID: String?, subtitle: String, body: String,
    ) {
        if (!manager.areNotificationsEnabled()) return
        ensureChannels()
        val display = PushDisplay(
            title = title, subtitle = subtitle, body = body,
            convoID = convoID.orEmpty(), seq = null, kind = "attention", itemID = answer.itemID,
            actions = emptyList(), replyTo = null, badge = null,
        )
        val builder = NotificationCompat.Builder(context, Channel.ATTENTION.id)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(display.title)
            .setSubText(display.subtitle)
            .setContentText(display.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(display.body))
            .setAutoCancel(true)
            .setContentIntent(openIntent(display))
            // So a read of the chat on another device takes it away too.
            .addExtras(Bundle().apply { putString(PushNotificationActions.Key.CONVO_ID, display.convoID) })
        synchronized(lock) { post(tag, builder) }
    }

    private fun openIntent(display: PushDisplay): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(PushTap.ACTION_OPEN)
            .setData(intentUri(display.tag, 0))
            // The app's task if it has one, its MainActivity handed the
            // intent rather than a second one stacked (see VoiceRecordingService).
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(PushNotificationActions.Key.CONVO_ID, display.convoID)
            .apply {
                display.itemID?.let { putExtra(PushNotificationActions.Key.ITEM_ID, it) }
                display.seq?.let { putExtra(PushNotificationActions.Key.SEQ, it) }
            }
        return PendingIntent.getActivity(
            context, requestCode(display.tag, 0), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /// Sent by the system when the user swipes the notification away (not
    /// when the app takes it away, nor on a tap). One per posting, so a
    /// swipe is never taken for the swipe of a later notification.
    private fun swipedIntent(tag: String, posting: Long): PendingIntent {
        val intent = Intent(context, PushSwipeReceiver::class.java)
            .setAction(PushSwipeReceiver.ACTION_SWIPED)
            .setData(intentUri(tag, SWIPE_SLOT).buildUpon().appendPath(posting.toString()).build())
            .putExtra(PushNotificationActions.Key.TAG, tag)
            .putExtra(PushSwipeReceiver.POSTING, posting)
        return PendingIntent.getBroadcast(
            context, requestCode(tag, SWIPE_SLOT) xor posting.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /// Distinct per notification and button, so one notification's intents
    /// never overwrite another's. The data URI carries the whole tag, so two
    /// tags whose request codes collide still get intents of their own.
    private fun requestCode(tag: String, slot: Int): Int = tag.hashCode() * 31 + slot

    private fun intentUri(tag: String, slot: Int): Uri =
        Uri.Builder().scheme("matron-push").authority("notification").appendPath(tag).appendPath(slot.toString()).build()

    enum class Channel(val id: String, val title: String, val description: String, val importance: Int, val priority: Int) {
        ATTENTION("matron.attention", "Needs you", "Questions, permission prompts and items waiting for you.",
            NotificationManager.IMPORTANCE_HIGH, NotificationCompat.PRIORITY_HIGH),
        DONE("matron.done", "Finished turns", "A session finished its turn or stopped.",
            NotificationManager.IMPORTANCE_DEFAULT, NotificationCompat.PRIORITY_DEFAULT),
        ACTIVITY("matron.activity", "Activity", "Routine activity from your agents, batched.",
            NotificationManager.IMPORTANCE_LOW, NotificationCompat.PRIORITY_LOW);

        companion object {
            fun forKind(kind: String): Channel = when (kind) {
                "attention" -> ATTENTION
                "done" -> DONE
                else -> ACTIVITY
            }
        }
    }

    companion object {
        const val NOTIFICATION_ID = 0x6d61 // one id; notifications are told apart by tag

        /// Held while a notification is posted, changed or taken away, so
        /// nothing of a signed-out account posts after the shade is cleared
        /// and a changed number never brings back one just taken away.
        /// Shared by every instance: a tapped button uses its own.
        private val lock = Any()

        /// The posting last made under each tag by this process, or [GONE]
        /// once taken away. Guarded by [lock].
        private val latest = mutableMapOf<String, Long>()
        private const val GONE = -1L
        private const val SWIPE_SLOT = -1
        private const val POSTING = "chat.matron.push.posting"
    }
}
