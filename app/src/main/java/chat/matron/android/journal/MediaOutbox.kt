package chat.matron.android.journal

import chat.matron.android.models.AttachmentBatchTag
import java.io.File

/// One attachment handed to [JournalSyncEngine.sendMedia]: a file the caller
/// owns (the queue takes it over once it is stored) and how it travels.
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
/// A file is copied in, its row is stored, and only then does the original
/// go. So a send that can't be queued never has to put anything back, and an
/// app stopped on the way finds either the original (nothing was queued) or
/// the row. A note in [handovers] says which original each copy came from:
/// the next launch deletes the originals of the rows that were stored
/// ([settle]), so their reply isn't offered for sending again.
class MediaOutboxFiles(val directory: File) {
    /// One note per copy whose original may still be there: named like the
    /// copy, holding the original's path.
    private val handovers = File(directory, "handovers")

    init {
        directory.mkdirs()
    }

    fun file(name: String): File = File(directory, name)

    /// Copies [source] into the queue's folder under a name made from
    /// [localID], and returns that name. Throws with nothing left behind.
    /// The caller then stores the row and calls [handedOver], or calls
    /// [remove].
    fun copyIn(source: File, localID: String): String {
        val extension = source.extension
        val name = if (extension.isEmpty()) localID else "$localID.$extension"
        try {
            handovers.mkdirs()
            File(handovers, name).writeText(source.absolutePath)
            source.copyTo(file(name), overwrite = true)
        } catch (e: Throwable) {
            remove(name)
            throw e
        }
        return name
    }

    /// These copies' rows are stored: their originals go. The note of one
    /// that can't be deleted stays, and the next [settle] tries again.
    fun handedOver(names: Collection<String>) {
        for (name in names) {
            val note = File(handovers, name)
            val original = runCatching { File(note.readText()) }.getOrNull() ?: continue
            if (!original.exists() || original.delete()) note.delete()
        }
    }

    /// Whether the app stopped while handing a file over.
    val hasUnsettledHandovers: Boolean get() = !handovers.list().isNullOrEmpty()

    fun remove(name: String) {
        File(handovers, name).delete()
        file(name).delete()
    }

    /// Deletes every queued file (sign-out: nothing the old account queued
    /// may be left for the next one).
    fun removeAll() {
        directory.listFiles()?.forEach { it.deleteRecursively() }
    }

    /// Settles what a crash left, given the files that rows name ([kept]):
    /// finishes the hand-over of those, and deletes the rest (a copy whose
    /// row was never written, or a file whose row has just gone).
    fun settle(kept: Set<String>) {
        val (queued, dropped) = handovers.list().orEmpty().partition { it in kept }
        handedOver(queued)
        dropped.forEach { remove(it) }
        directory.listFiles()?.filter { it != handovers && it.name !in kept }?.forEach { it.deleteRecursively() }
    }
}
