package chat.matron.android.designsystem

import chat.matron.android.models.StagedAttachment
import java.io.File

/// The pictures waiting in the composer's tray, as something the fullscreen
/// viewer can step through. Port of matron-apple's `StagedImagePreview`.
object StagedImagePreview {
    /// The gallery opened by tapping the tray picture [tappedId]: only the
    /// pictures, in tray order, starting on the tapped one. `null` when
    /// [tappedId] is not a picture in [attachments] (nothing tapped, a file
    /// chip, or the picture has left the tray since), so the viewer closes
    /// with it.
    ///
    /// The files are our own staged copies, so the viewer opens on the
    /// picture at once and reads a neighbour straight from its file. An
    /// entry's `url` is its attachment id, which is what the viewer hands
    /// back to `load`. A copy that has gone shows as unavailable.
    fun gallery(attachments: List<StagedAttachment>, tappedId: String?): ImageGallery? {
        val pictures = attachments.filter { it.isImage }
        val start = pictures.indexOfFirst { it.id == tappedId }
        if (start < 0) return null
        val files: Map<String, File> = pictures.associate { it.id to it.file }
        return ImageGallery(
            entries = pictures.map { ImageGallery.Entry(id = it.id, url = it.id, expired = false, name = it.filename) },
            startIndex = start,
            initial = pictures[start].file.takeIf { it.isFile },
            load = { id -> files[id]?.takeIf { it.isFile } },
        )
    }
}
