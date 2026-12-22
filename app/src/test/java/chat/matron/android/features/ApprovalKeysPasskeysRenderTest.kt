package chat.matron.android.features

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import chat.matron.android.designsystem.ApprovalConfirmHost
import chat.matron.android.designsystem.MatronAppearance
import chat.matron.android.designsystem.MatronTheme
import chat.matron.android.features.settings.ApprovalKeysScreen
import chat.matron.android.journal.approvals.ApprovalKeyAttachRequestDTO
import chat.matron.android.journal.approvals.ApprovalKeyDTO
import chat.matron.android.journal.approvals.ApprovalKeyDevice
import chat.matron.android.journal.approvals.ApprovalKeyKind
import chat.matron.android.journal.approvals.ApprovalKeyRequestDTO
import chat.matron.android.platform.ApprovalKeyStore
import chat.matron.android.platform.SoftwareKeyProvider
import chat.matron.android.viewmodels.ApprovalCenter
import chat.matron.android.viewmodels.ApprovalKeysScreenModel
import chat.matron.android.viewmodels.FakeApprovalJournal
import chat.matron.android.viewmodels.InMemoryKeyValueStore
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/// Settings ▸ Approval keys with browser passkeys on the account: a passkey
/// waiting to be added, one waiting to move to a new sign-in, a suspended
/// one, and the confirm sheet each of them leads to. Driven through the real
/// screen, model and approval centre against the in-memory journal, which
/// checks every signature. With APPROVAL_KEY_SHOTS set to a directory, each
/// page is also written there as a PNG for the pull request.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1320dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ApprovalKeysPasskeysRenderTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val journal = FakeApprovalJournal()
    private val center = ApprovalCenter(
        journal, SoftwareKeyProvider(), ApprovalKeyStore(InMemoryKeyValueStore(), "journal.example", "alice"),
        "alice", 7, "Pixel 8", "journal.example",
    )
    private val model = ApprovalKeysScreenModel(center, Locale.UK, ZoneOffset.UTC)

    private val created = Instant.parse("2026-12-20T09:00:00Z")
    private val laptop = "3c5a9e1f".padEnd(64, '7')
    private val desktop = "b81d04e6".padEnd(64, '2')
    private val incoming = "e09f6a2c".padEnd(64, '5')
    private val chrome = ApprovalKeyDevice(21, "Chrome on laptop", "web", Instant.parse("2026-12-22T10:02:00Z"))
    private val firefox = ApprovalKeyDevice(22, "Firefox on desktop", "web", Instant.parse("2026-12-22T10:05:00Z"))

    private fun passkey(id: String, name: String, device: Long?, synced: Boolean, suspended: Boolean = false) = ApprovalKeyDTO(
        id, name = name, deviceID = device, enrolledVia = ApprovalKeyDTO.EnrolledVia.DEVICE, createdAt = created,
        kind = ApprovalKeyKind.PASSKEY, origin = "https://chat.example", rpID = "chat.example", synced = synced,
        suspendedAt = if (suspended) Instant.parse("2026-12-22T09:00:00Z") else null,
    )

    /// This device holds the account's only app key; two passkeys hang off
    /// it, one of them suspended and one waiting to move to a new sign-in,
    /// and a third browser asks for a passkey to be added.
    private fun account() = runBlocking {
        center.refresh()
        center.enrol("secret", "123456")
        journal.keys[0] = journal.keys[0].copy(createdAt = Instant.parse("2026-11-12T10:00:00Z"), revokesPasskeys = listOf(laptop, desktop))
        journal.keys += passkey(laptop, "Work laptop", null, synced = true)
        journal.keys += passkey(desktop, "Home desktop", 22, synced = false, suspended = true)
        journal.requests += ApprovalKeyRequestDTO(
            "kr_1", incoming, "Tablet browser", created, ApprovalKeyKind.PASSKEY, chrome.copy(id = 23, name = "Chrome on tablet"),
            subject = mapOf(
                "op" to "enrol_key", "key_id" to incoming, "kind" to "passkey", "rp_id" to "chat.example",
                "origin" to "https://chat.example", "credential_id_sha256" to "0a".repeat(32), "name" to "Tablet browser",
                "synced" to "false",
            ),
            origin = "https://chat.example", rpID = "chat.example", synced = false,
        )
        journal.attachRequests += ApprovalKeyAttachRequestDTO(
            "ar_1", laptop, "Work laptop", "https://chat.example", created, chrome,
            subject = mapOf("op" to "attach_key", "key_id" to laptop, "device" to "21"),
        )
        center.refresh()
    }

    private fun show() {
        compose.setContent {
            MatronTheme(appearance = MatronAppearance.Light) {
                Surface(Modifier.fillMaxSize()) {
                    ApprovalConfirmHost(center) { ApprovalKeysScreen(model, onBack = {}, poll = false) }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun theKeysScreenListsPasskeysRequestsAndMoves() {
        account()
        show()
        compose.onNodeWithText("Waiting to be added").assertExists()
        compose.onNodeWithText("Passkey for https://chat.example · this device only").assertExists()
        compose.onNodeWithText("Asked from Chrome on tablet · Web browser · signed in 22 Dec 2026, 10:02").assertExists()
        compose.onNodeWithText("Passkeys signing in again").assertExists()
        compose.onNodeWithTag("approvalKeys.approveAttach").assertIsEnabled()
        compose.onNodeWithText("Keys on this account").assertExists()
        compose.onNodeWithText("Passkeys").assertExists()
        compose.onNodeWithText("Passkey for https://chat.example · synced passkey · 20 Dec 2026").assertExists()
        compose.onNodeWithText(ApprovalKeysScreenModel.SUSPENDED_NOTE).assertExists()
        compose.onNodeWithTag("approvalKeys.confirm").assertIsEnabled()
        assertEquals(3, compose.onAllNodesWithTag("approvalKeys.remove").fetchSemanticsNodes().size)
        shoot("passkeys-keys-screen")
    }

    @Test
    fun approvingAPasskeyShowsWhatIsSignedAndAddsIt() {
        account()
        show()
        compose.onNodeWithTag("approvalKeys.approve").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Add a passkey for Tablet browser").assertExists()
        val detail = center.prompt.value!!.request.detail!!
        assertTrue(detail, detail.contains("Asked from Chrome on tablet · Web browser · signed in"))
        assertTrue(detail, detail.contains("For https://chat.example"))
        assertTrue(detail, detail.contains("This device only"))
        assertTrue(detail, detail.contains("e09f6a2c"))
        compose.onNodeWithText("credential_id_sha256").assertExists()
        shoot("passkeys-confirm-add")
        compose.onNodeWithText("Confirm with your fingerprint").performClick()
        compose.waitUntil(5_000) { journal.keys.any { it.keyID == incoming } }
        assertTrue(journal.keys.last().isPasskey)
    }

    @Test
    fun approvingAMoveShowsTheDeviceItMovesTo() {
        account()
        show()
        compose.onNodeWithTag("approvalKeys.approveAttach").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Use the passkey Work laptop in a new sign-in").assertExists()
        assertEquals(
            listOf("device" to "21", "key_id" to laptop, "op" to "attach_key"),
            center.prompt.value!!.request.subjectLines,
        )
        shoot("passkeys-confirm-move")
        compose.onNodeWithText("Confirm with your fingerprint").performClick()
        compose.waitUntil(5_000) { journal.approvedAttaches == listOf("ar_1") }
    }

    @Test
    fun keepingASuspendedPasskeySignsConfirmKey() {
        account()
        show()
        compose.onNodeWithTag("approvalKeys.confirm").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Keep the passkey Home desktop").assertExists()
        shoot("passkeys-confirm-keep")
        compose.onNodeWithText("Confirm with your fingerprint").performClick()
        compose.waitUntil(5_000) { journal.confirmed == listOf(desktop) }
    }

    @Test
    fun removingTheLastAppKeyListsThePasskeysThatGoWithIt() {
        account()
        show()
        compose.onAllNodesWithTag("approvalKeys.remove")[0].performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Remove the approval key Pixel 8?").assertExists()
        compose.onNodeWithText("Work laptop (3c5a 9e1f), Home desktop (b81d 04e6).", substring = true).assertExists()
        shoot("passkeys-remove-last-app-key", withDialog = true)
    }

    /// The whole window. The removal confirmation is a dialog, which has a
    /// window of its own: [withDialog] draws it over the page where it sits
    /// (without the system's dimming behind it).
    private fun shoot(name: String, withDialog: Boolean = false) {
        val dir = System.getenv("APPROVAL_KEY_SHOTS") ?: return
        // Drawn straight from the view: captureToImage needs a real window.
        val view = compose.activity.window.decorView.rootView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        view.draw(canvas)
        if (withDialog) {
            val dialog = ShadowDialog.getLatestDialog().window!!.decorView
            canvas.translate((view.width - dialog.width) / 2f, (view.height - dialog.height) / 2f)
            dialog.draw(canvas)
        }
        File(dir).mkdirs()
        File(dir, "android-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
