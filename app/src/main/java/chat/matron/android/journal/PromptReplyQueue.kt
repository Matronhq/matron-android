package chat.matron.android.journal

import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/// One answer to an ask-user or permission prompt that the journal has not
/// confirmed yet.
@Serializable
data class PendingPromptReply(
    /// This device's own id for the answer, for its whole life.
    val id: String,
    val convoID: String,
    /// The prompt's journal seq.
    val targetSeq: Long,
    val choice: String?,
    val text: String?,
    val createdAt: Long,
    /// How many times it has been written to a socket.
    val attempts: Int = 0,
    /// Set when the journal refused it: it is not sent again by itself.
    val refusedReason: String? = null,
    /// The last write to a connection failed: the answer is still only on
    /// this device, whatever [attempts] says.
    val writeFailed: Boolean = false,
) {
    val isRefused: Boolean get() = refusedReason != null

    /// Written to a connection and not known to have failed: the card
    /// reads as answered while the journal's own row is on its way.
    val isWritten: Boolean get() = attempts > 0 && !writeFailed
}

/// Answers to prompts, kept on disk from the tap until the journal's own
/// `prompt_reply` row for them is seen, so an answer given offline, or written
/// to a connection that had quietly died, still arrives.
///
/// A small JSON file rather than a database table: there are only ever a
/// handful, and they must outlive a rebuild of the local mirror. `null`
/// [file] keeps them in memory only.
class PromptReplyQueue(private val file: File? = null) {
    private val lock = Any()
    private val _entries = MutableStateFlow(load())

    /// Every unconfirmed answer, oldest first.
    val entries: StateFlow<List<PendingPromptReply>> = _entries.asStateFlow()

    fun add(convoID: String, targetSeq: Long, choice: String?, text: String?, now: Long): PendingPromptReply {
        val entry = PendingPromptReply(UUID.randomUUID().toString(), convoID, targetSeq, choice, text, now)
        update { it + entry }
        return entry
    }

    /// What is waiting to be sent: everything the journal has not refused.
    fun pending(): List<PendingPromptReply> = _entries.value.filter { !it.isRefused }

    fun entry(id: String): PendingPromptReply? = _entries.value.firstOrNull { it.id == id }

    fun markAttempt(id: String) =
        update { list -> list.map { if (it.id == id) it.copy(attempts = it.attempts + 1, writeFailed = false) else it } }

    /// The write that [markAttempt] announced did not go out.
    fun markWriteFailed(id: String) = update { list -> list.map { if (it.id == id) it.copy(writeFailed = true) else it } }

    fun markRefused(id: String, reason: String) =
        update { list -> list.map { if (it.id == id) it.copy(refusedReason = reason) else it } }

    /// The user's retry of a refused answer: queued again under its own id.
    fun clearRefusal(id: String) = update { list -> list.map { if (it.id == id) it.copy(refusedReason = null) else it } }

    fun remove(id: String) = update { list -> list.filterNot { it.id == id } }

    /// The journal's own row for an answer arrived: the oldest written entry
    /// it matches is done. Returns that entry's id, or null.
    fun confirm(convoID: String, targetSeq: Long, choice: String?, text: String?): String? {
        var confirmed: String? = null
        update { list ->
            val match = list.firstOrNull {
                it.attempts > 0 && it.convoID == convoID && it.targetSeq == targetSeq &&
                    it.choice == choice && it.text == text
            } ?: return@update list
            confirmed = match.id
            list.filterNot { it.id == match.id }
        }
        return confirmed
    }

    /// Sign-out: nothing the old account answered is left for the next one.
    fun clear() = update { emptyList() }

    private fun update(change: (List<PendingPromptReply>) -> List<PendingPromptReply>) {
        synchronized(lock) {
            val next = change(_entries.value)
            if (next == _entries.value) return
            _entries.value = next
            save(next)
        }
    }

    private fun load(): List<PendingPromptReply> {
        val file = file ?: return emptyList()
        return runCatching { json.decodeFromString(serializer, file.readText()) }.getOrDefault(emptyList())
    }

    private fun save(entries: List<PendingPromptReply>) {
        val file = file ?: return
        runCatching {
            if (entries.isEmpty()) {
                file.delete()
                return
            }
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(json.encodeToString(serializer, entries))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
        val serializer = ListSerializer(PendingPromptReply.serializer())
    }
}
