package chat.matron.android.viewmodels

import chat.matron.android.journal.UserSettings
import chat.matron.android.journal.UserSettingsProviding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/// Settings → For you: the journal-held "Send things I need to read to For
/// you" switch (`notices`). Seeds from `GET /settings` when the screen
/// opens, follows every `hello_ok` / `settings` control frame while it
/// shows ([updates]), and writes through `PATCH /settings`. A journal
/// predating the route 404s the GET and the switch stays hidden.
class NoticesSettingViewModel(
    api: UserSettingsProviding,
    updates: () -> Flow<UserSettings>,
    scope: CoroutineScope,
) : JournalSettingViewModel<Boolean>(
    read = { api.settings().notices },
    write = { api.updateSettings(it).notices },
    updates = { updates().map { it.notices } },
    scope = scope,
) {
    suspend fun setNotices(on: Boolean) = save(on)

    /// A live frame (or a hello) carrying the settings.
    fun apply(settings: UserSettings) = receive(settings.notices)

    companion object {
        const val TITLE = "Send things I need to read to For you"
        const val HELP =
            "Agents file things you should read as items with a Seen button, instead of leaving them in chat."
    }
}
