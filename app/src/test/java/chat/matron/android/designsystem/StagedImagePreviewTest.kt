package chat.matron.android.designsystem

import chat.matron.android.models.StagedAttachment
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/// Ported from matron-apple's `StagedImagePreviewTests`.
class StagedImagePreviewTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun staged(name: String, mimeType: String): StagedAttachment {
        val source = File(folder.newFolder(), name).apply { writeText(name) }
        return StagedAttachment.stage(source, folder.root, mimeType = mimeType)
    }

    @Test
    fun gallery_holdsOnlyThePictures_inTrayOrder_andOpensOnTheTappedOne() {
        val first = staged("first.png", "image/png")
        val notes = staged("notes.txt", "text/plain")
        val second = staged("second.jpg", "image/jpeg")

        val gallery = checkNotNull(StagedImagePreview.gallery(listOf(first, notes, second), second.id))

        assertEquals(listOf(first.id, second.id), gallery.entries.map { it.id })
        assertEquals(listOf("first.png", "second.jpg"), gallery.entries.map { it.name })
        assertEquals(1, gallery.startIndex)
        assertEquals("the tapped picture is on screen at once", second.file, gallery.initial)
        assertEquals(listOf(false, false), gallery.entries.map { it.expired })
    }

    @Test
    fun gallery_loadsANeighbourFromItsFile() = runTest {
        val first = staged("first.png", "image/png")
        val second = staged("second.png", "image/png")
        val gallery = checkNotNull(StagedImagePreview.gallery(listOf(first, second), second.id))

        assertEquals(first.file, gallery.load(checkNotNull(gallery.entries[0].url)))
    }

    @Test
    fun gallery_copesWithAFileThatHasGone() = runTest {
        val first = staged("first.png", "image/png")
        val second = staged("second.png", "image/png")
        first.file.delete()

        val onGone = checkNotNull(StagedImagePreview.gallery(listOf(first, second), first.id))
        assertNull("nothing to show at once", onGone.initial)
        assertNull(onGone.load(checkNotNull(onGone.entries[0].url)))
        assertEquals("the other picture still loads", second.file, onGone.load(checkNotNull(onGone.entries[1].url)))
    }

    @Test
    fun gallery_isNullWhenTheTapIsNotAPictureInTheTray() {
        val picture = staged("first.png", "image/png")
        val notes = staged("notes.txt", "text/plain")

        assertNull(StagedImagePreview.gallery(listOf(picture, notes), null))
        assertNull("a file chip opens nothing", StagedImagePreview.gallery(listOf(picture, notes), notes.id))
        assertNull("the picture has left the tray", StagedImagePreview.gallery(listOf(notes), picture.id))
    }
}
