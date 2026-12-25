package chat.matron.android.viewmodels

import chat.matron.android.journal.CoordinatorConsentProviding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/// Settings → Coordinator's "Let the Coordinator approve chats and spawns"
/// switch: the journal's `consent` flag on `/coordinator`, on by default.
/// Read when the screen opens, written optimistically: the switch moves at
/// once, and a failed `PUT` puts it back and says why. Hidden until the
/// journal answers, and for a journal without the switch. Ported from
/// matron-apple's `CoordinatorConsentStore`.
class CoordinatorConsentSettingViewModel(
    api: CoordinatorConsentProviding,
    scope: CoroutineScope,
) : JournalSettingViewModel<Boolean>(
    read = { api.coordinatorConsent() },
    // An answer without the flag: the journal stored what it was sent.
    write = { api.setCoordinatorConsent(it) ?: it },
    updates = null,
    scope = scope,
) {
    /// Null until the journal answers, and for a journal without the switch:
    /// the row hides rather than offering a switch that does nothing.
    val enabled: StateFlow<Boolean?> = current

    suspend fun setEnabled(on: Boolean) = save(on)

    companion object {
        const val TITLE = "Let the Coordinator approve chats and spawns"
        const val HELP =
            "Your Coordinator can answer agent chat and spawn requests for you. Each card then says so, with its reason."
    }
}
