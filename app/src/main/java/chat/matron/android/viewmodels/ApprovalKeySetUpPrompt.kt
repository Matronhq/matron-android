package chat.matron.android.viewmodels

import chat.matron.android.journal.approvals.ApprovalSubjects
import chat.matron.android.models.ItemAuthor
import chat.matron.android.models.ItemKind
import chat.matron.android.models.ItemState
import chat.matron.android.models.TrackerItem
import chat.matron.android.viewmodels.ApprovalCenter.Status
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/// The card at the top of the For you list that invites the user to set up
/// an approval key on this device, while it has none it could use. Its
/// words, when it shows, and its Not Now live here so they are tested; the
/// same words as matron-apple's set-up card.
class ApprovalKeySetUpPrompt(
    val center: ApprovalCenter,
    private val store: KeyValueStore,
    host: String,
    user: String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /// What the card says, and what its Set Up does.
    data class Card(
        val title: String,
        val body: String,
        /// Set Up also opens the set-up form on the keys screen: the account
        /// has no key yet, so password and code is the only way.
        val startsSetUp: Boolean,
    )

    /// One record per journal account on this device, like [chat.matron.android.platform.ApprovalKeyStore].
    private val key = "approval-key-setup-snoozed-" + ApprovalSubjects.sha256(host.lowercase() + "\n" + user).take(32)

    private val _snoozedAt = MutableStateFlow(store.getString(key)?.toLongOrNull())
    /// When Not Now was last tapped on this device for this account.
    val snoozedAt: StateFlow<Long?> = _snoozedAt.asStateFlow()

    /// The card as things stand, or null when it is hidden.
    val card: Card?
        get() = card(
            status = center.status.value,
            method = center.method,
            otherLiveKey = otherLiveKey(center),
            snoozedAt = _snoozedAt.value,
            now = now(),
        )

    /// Not Now: hides the card on this device for [SNOOZE_MS].
    fun notNow() {
        val at = now()
        store.setString(key, at.toString())
        _snoozedAt.value = at
    }

    companion object {
        const val SET_UP = "Set Up"
        const val NOT_NOW = "Not Now"
        /// Whether opening the keys screen from the card or the bridge's
        /// notice also opens the set-up form: when no other device has a
        /// live key (the account has none, or only this device's removed or
        /// destroyed one), password and code is the only way to add one.
        fun openSetUpForm(status: Status, otherLiveKey: Boolean): Boolean = when (status) {
            Status.NoAccountKey -> true
            Status.Revoked, Status.Invalidated -> !otherLiveKey
            else -> false
        }

        /// A live app key of the account's other than this device's own (an
        /// invalidated key is still listed as live, but cannot sign). A
        /// passkey does not count: it cannot add a key.
        fun otherLiveKey(center: ApprovalCenter): Boolean {
            val mine = center.deviceKeyID.value
            return center.state.value?.keys?.any { it.isLive && it.isEnclave && it.keyID != mine } ?: false
        }

        /// Not Now hides the card for two weeks.
        const val SNOOZE_MS = 14L * 24 * 60 * 60 * 1000

        fun firstKeyTitle(method: String) = "Approve with your $method"
        fun firstKeyBody(method: String) =
            "Set up an approval key on this device. Secrets your agents share will then open only after you confirm with your $method, " +
                "and risky approvals will need it too. A stolen password can't approve them."
        const val ADD_DEVICE_TITLE = "Add this device's approval key"
        fun addDeviceBody(method: String) =
            "Your account has a key on another device. Add one here so this device can open secrets and approve " +
                "risky actions with your $method."

        /// The card for [status], or null when it is hidden: on a device that
        /// cannot hold a key ([method] null), when this device has a key or
        /// is waiting for one, while the server's keys are unknown or off,
        /// and for [SNOOZE_MS] after Not Now.
        fun card(status: Status, method: String?, otherLiveKey: Boolean, snoozedAt: Long?, now: Long): Card? {
            if (method == null) return null
            if (snoozedAt != null && now - snoozedAt in 0 until SNOOZE_MS) return null
            val firstKey = when (status) {
                Status.NoAccountKey -> true
                Status.NoDeviceKey -> false
                // A removed or destroyed key: another device's key decides
                // which words fit.
                Status.Revoked, Status.Invalidated -> !otherLiveKey
                else -> return null
            }
            return if (firstKey) {
                Card(firstKeyTitle(method), firstKeyBody(method), startsSetUp = openSetUpForm(status, otherLiveKey))
            } else {
                Card(ADD_DEVICE_TITLE, addDeviceBody(method), startsSetUp = false)
            }
        }
    }
}

/// The notice the bridge files when a secret went out as a plain browser
/// link because the account has no approval key. Its Set Up Approval Key
/// button opens Settings ▸ Approval keys.
object ApprovalKeySetUpNotice {
    const val LABEL = "approval-key-setup"
    const val BUTTON = "Set Up Approval Key"

    /// Whether [item] is that notice: open, filed by an agent of the user's
    /// own (never one another person shares), and labelled for it.
    fun matches(item: TrackerItem): Boolean =
        item.state == ItemState.OPEN &&
            item.kind == ItemKind.NOTICE &&
            item.createdBy == ItemAuthor.AGENT &&
            item.contributor == null &&
            item.originConvoID.isNotEmpty() &&
            LABEL in item.labels
}
