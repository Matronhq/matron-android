package chat.matron.android.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/// The user swiped a notification away. Android may still list it for a
/// moment, and a number that changes in that moment would post it again,
/// with its sound. [PushNotifier.swiped] notes the swipe so that does not
/// happen, and takes the notification away again if it already did.
class PushSwipeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SWIPED) return
        val tag = intent.getStringExtra(PushNotificationActions.Key.TAG) ?: return
        val posting = intent.getLongExtra(POSTING, 0L).takeIf { it != 0L } ?: return
        PushNotifier(context).swiped(tag, posting)
    }

    companion object {
        const val ACTION_SWIPED = "chat.matron.android.push.SWIPED"
        const val POSTING = "matron.push.posting"
    }
}
