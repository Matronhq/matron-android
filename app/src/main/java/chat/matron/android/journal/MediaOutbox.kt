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
class MediaOutboxFiles(val directory: File) {
    init {
        directory.mkdirs()
    }

    fun file(name: String): File = File(directory, name)

    /// Moves [source] into the queue's folder under a name made from
    /// [localID], and returns that name. Falls back to a copy when the move
    /// fails (another volume).
    fun adopt(source: File, localID: String): String {
        directory.mkdirs()
        val extension = source.extension
        val name = if (extension.isEmpty()) localID else "$localID.$extension"
        val destination = file(name)
        destination.delete()
        if (!source.renameTo(destination)) {
            source.copyTo(destination, overwrite = true)
            source.delete()
        }
        return name
    }

    /// Puts an adopted file back where it came from (a send that could not
    /// be queued after all).
    fun putBack(name: String, to: File) {
        val adopted = file(name)
        if (!adopted.exists()) return
        to.parentFile?.mkdirs()
        if (!adopted.renameTo(to)) {
            runCatching { adopted.copyTo(to, overwrite = true) }
            adopted.delete()
        }
    }

    fun remove(name: String) {
        file(name).delete()
    }

    /// Deletes every queued file (sign-out: nothing the old account queued
    /// may be left for the next one).
    fun removeAll() {
        directory.listFiles()?.forEach { it.deleteRecursively() }
    }

    /// Deletes files no queued row names: left by a crash between moving a
    /// file in and writing its row, or between a row's removal and its
    /// file's.
    fun removeAllExcept(kept: Set<String>) {
        directory.listFiles()?.filter { it.name !in kept }?.forEach { it.deleteRecursively() }
    }
}
