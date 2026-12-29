package chat.matron.android.journal

import chat.matron.android.models.AttachmentBatchTag
import java.io.File

/// One attachment handed to [JournalSyncEngine.sendMedia]: a file the caller
/// owns (it is moved into the queue's folder) and how it travels.
data class QueuedMediaAttachment(
    val file: File,
    val isImage: Boolean,
    val name: String,
    val contentType: String,
    /// A tag carried over from an earlier, partly delivered send of the same
    /// message; `null` lets the queue tag a multi-attachment message itself.
    val batch: AttachmentBatchTag? = null,
)

/// Where queued attachments' bytes are kept until they are sent: a folder of
/// the app's own, outside the cache (the system may empty a cache while the
/// app isn't running, and a queued send has to outlive that) and outside the
/// composer's staging folder (whose launch sweep deletes files no reply box
/// names).
///
/// A file moves in just before its row is written. Until the row is stored, a
/// note in [moves] says where the file came from, so an app stopped in
/// between puts it back at the next launch ([settleAll]) and the composer
/// finds the attachment it saved.
class MediaOutboxFiles(val directory: File) {
    /// One note per file whose row is not known to be stored: named like the
    /// file, holding the path it came from.
    private val moves = File(directory, "moving")

    init {
        directory.mkdirs()
    }

    fun file(name: String): File = File(directory, name)

    /// Moves [source] into the queue's folder under a name made from
    /// [localID], and returns that name. Falls back to a copy when the move
    /// fails (another volume). Throws with [source] untouched. The caller
    /// then either stores the row and calls [settle], or calls [putBack].
    fun adopt(source: File, localID: String): String {
        val extension = source.extension
        val name = if (extension.isEmpty()) localID else "$localID.$extension"
        val destination = file(name)
        destination.delete()
        try {
            moves.mkdirs()
            File(moves, name).writeText(source.absolutePath)
            if (!source.renameTo(destination)) {
                source.copyTo(destination, overwrite = true)
                source.delete()
            }
        } catch (e: Throwable) {
            destination.delete()
            File(moves, name).delete()
            throw e
        }
        return name
    }

    /// The rows naming these files are stored: they stay.
    fun settle(names: List<String>) {
        names.forEach { File(moves, it).delete() }
    }

    /// Whether any file moved in without its row being known to be stored.
    val hasUnsettledMoves: Boolean get() = !moves.list().isNullOrEmpty()

    /// Puts an adopted file back where it came from (a send that could not
    /// be queued after all). `false` when it can't be: the file and its note
    /// stay, and the next [settleAll] tries again.
    fun putBack(name: String): Boolean {
        val note = File(moves, name)
        val adopted = file(name)
        val origin = runCatching { File(note.readText()) }.getOrNull() ?: return false
        // The original goes only once the copy is whole, so when both are
        // there the original is the one to keep.
        if (adopted.exists() && !origin.exists() && !moveBack(adopted, origin)) return false
        adopted.delete()
        note.delete()
        return true
    }

    private fun moveBack(adopted: File, origin: File): Boolean {
        origin.parentFile?.mkdirs()
        if (adopted.renameTo(origin)) return true
        // Copied under another name first: a copy cut short must not pass
        // for the original.
        val partial = File(origin.path + ".part")
        val copied = runCatching { adopted.copyTo(partial, overwrite = true) }.isSuccess && partial.renameTo(origin)
        if (!copied) partial.delete()
        return copied
    }

    fun remove(name: String) {
        File(moves, name).delete()
        file(name).delete()
    }

    /// Deletes every queued file (sign-out: nothing the old account queued
    /// may be left for the next one).
    fun removeAll() {
        directory.listFiles()?.forEach { it.deleteRecursively() }
    }

    /// Settles what a crash left, given the files that rows name ([kept]): a
    /// file whose row was never written goes back where it came from, and
    /// one with neither a row nor a note (left between a row's removal and
    /// its file's) is deleted.
    fun settleAll(kept: Set<String>) {
        moves.list()?.forEach { name -> if (name in kept) File(moves, name).delete() else putBack(name) }
        val waiting = moves.list()?.toSet().orEmpty()
        directory.listFiles()
            ?.filter { it != moves && it.name !in kept && it.name !in waiting }
            ?.forEach { it.deleteRecursively() }
    }
}
