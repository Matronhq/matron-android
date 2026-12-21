package chat.matron.android.designsystem

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import chat.matron.android.MainActivity
import chat.matron.android.models.StagedAttachment
import java.io.File
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Tapping a picture waiting in the composer opens it full size; drawn fixture pictures only, no account. */
@RunWith(AndroidJUnit4::class)
class ComposerAttachmentPreviewScreenTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val context = instrumentation.targetContext
    private val staging = File(context.cacheDir, "preview-test")

    private fun node(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), 5_000)) { "Missing $selector" }

    private fun screenshot(name: String) {
        if (InstrumentationRegistry.getArguments().getString("screenshots") != "true") return
        device.waitForIdle()
        Thread.sleep(500)
        val directory = File(context.getExternalFilesDir(null), "preview").apply { mkdirs() }
        assertTrue(device.takeScreenshot(File(directory, "$name.png")))
    }

    /// A drawn stand-in for a screenshot: a bar chart whose detail is lost at
    /// thumbnail size, in [tint] so two of them can be told apart full size.
    private fun picture(name: String, title: String, tint: Int): StagedAttachment {
        val bitmap = Bitmap.createBitmap(1080, 1440, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.DKGRAY
        paint.textSize = 64f
        canvas.drawText(title, 80f, 160f, paint)
        paint.textSize = 36f
        listOf(520, 860, 430, 1010, 690, 770).forEachIndexed { index, height ->
            val left = 100f + index * 150f
            paint.color = tint
            canvas.drawRect(left, 1300f - height, left + 100f, 1300f, paint)
            paint.color = Color.DKGRAY
            canvas.drawText("$height", left + 14f, 1280f - height, paint)
            canvas.drawText("W${index + 1}", left + 20f, 1360f, paint)
        }
        val source = File(staging.apply { mkdirs() }, name)
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return StagedAttachment.stage(source, staging, mimeType = "image/png")
    }

    @After
    fun cleanUp() {
        staging.deleteRecursively()
    }

    @Test
    fun tappingAStagedPictureOpensItFullSize_closeKeepsIt_removeTakesItOut() {
        val pictures = listOf(
            picture("builds-per-week.png", "Builds per week", Color.rgb(0x2f, 0x6f, 0xde)),
            picture("failures-per-week.png", "Failures per week", Color.rgb(0xc9, 0x4a, 0x3a)),
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MatronTheme(MatronAppearance.Light) {
                        var draft by remember { mutableStateOf("") }
                        var tray by remember { mutableStateOf(pictures) }
                        Column(
                            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                                .systemBarsPadding().imePadding(),
                        ) {
                            Spacer(Modifier.weight(1f))
                            ItemCommentComposer(
                                draft = draft,
                                onDraftChange = { draft = it },
                                isBusy = false,
                                onSubmit = {},
                                onAttach = {},
                                onVoiceNote = {},
                                attachments = tray,
                                onRemoveAttachment = { id -> tray = tray.filterNot { it.id == id } },
                                onPasteAttachments = {},
                            )
                        }
                    }
                }
            }
            val first = By.descStartsWith("Image attachment, builds-per-week.png")
            val second = By.descStartsWith("Image attachment, failures-per-week.png")
            node(second)
            screenshot("1-tray")

            // The middle of the picture is inside the remove button's wider
            // touch area; the tap must still open the picture, not remove it.
            node(first).click()
            node(By.text("1 of 2"))
            node(By.text("Remove"))
            assertNull("nothing to download of a picture that has not been sent", device.findObject(By.text("Download")))
            screenshot("2-preview")

            // Swipe to the other staged picture.
            node(By.desc("Image preview")).swipe(Direction.LEFT, 0.8f)
            node(By.text("2 of 2"))
            screenshot("3-next")

            // Closing keeps both pictures in the message.
            node(By.desc("Close image preview")).click()
            assertTrue(device.wait(Until.gone(By.desc("Close image preview")), 5_000))
            node(first)
            node(second)

            // Remove takes the shown picture out and closes the viewer.
            node(second).click()
            node(By.text("2 of 2"))
            node(By.text("Remove")).click()
            assertTrue(device.wait(Until.gone(By.desc("Close image preview")), 5_000))
            assertTrue("the removed picture has left the tray", device.wait(Until.gone(second), 5_000))
            node(first)
            screenshot("4-removed")
        }
    }
}
