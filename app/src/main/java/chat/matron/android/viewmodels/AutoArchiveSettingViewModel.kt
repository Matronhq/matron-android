package chat.matron.android.viewmodels

import chat.matron.android.journal.UserSettings
import chat.matron.android.journal.UserSettingsProviding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/// Settings → Archive: the journal's "Archive idle chats" window
/// (`auto_archive_days`, 0 = off). Same shape as [NoticesSettingViewModel]:
/// seeds from `GET /settings` when the screen opens, follows every
/// `hello_ok` / `settings` frame that carries the key, and writes through
/// `PATCH /settings`. Hidden on a journal whose settings have no
/// `auto_archive_days`.
class AutoArchiveSettingViewModel(
    api: UserSettingsProviding,
    updates: () -> Flow<UserSettings>,
    scope: CoroutineScope,
) : JournalSettingViewModel<Int>(
    read = { api.settings().autoArchiveDays },
    write = { api.updateAutoArchiveDays(it).autoArchiveDays },
    updates = { updates().map { it.autoArchiveDays } },
    scope = scope,
) {
    /// Shows the pick at once and saves it. Returns once this pick's PATCH
    /// has been answered.
    suspend fun setDays(days: Int) = save(days)

    /// A journal value from a frame or a hello. One without the key (a
    /// notices-only payload) says nothing about this setting.
    fun apply(settings: UserSettings) = receive(settings.autoArchiveDays)

    companion object {
        const val TITLE = "Archive idle chats"
        const val HELP =
            "Chats with no messages for this long move to Archived. Pinned chats, the Coordinator, running " +
                "sessions and chats with open missions or items stay."
        /// The choices offered, in days (0 = off).
        val CHOICES = listOf(0, 14, 30, 90)

        /// "Off", "After 30 days" … for a stored value, including one this
        /// build does not offer.
        fun label(days: Int): String = when (days) {
            0 -> "Off"
            1 -> "After 1 day"
            else -> "After $days days"
        }
    }
}
