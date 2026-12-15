package chat.matron.android.features

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import chat.matron.android.designsystem.ApprovalKeySetUpCard
import chat.matron.android.designsystem.DecisionsListModel
import chat.matron.android.designsystem.DecisionsListView
import chat.matron.android.designsystem.DecisionsRow
import chat.matron.android.designsystem.ItemContext
import chat.matron.android.designsystem.ItemContextConversation
import chat.matron.android.designsystem.ItemDetailModel
import chat.matron.android.designsystem.ItemDetailView
import chat.matron.android.designsystem.MatronAppearance
import chat.matron.android.designsystem.MatronTheme
import chat.matron.android.features.settings.SecuritySection
import chat.matron.android.journal.approvals.ApprovalKeyDTO
import chat.matron.android.models.ItemAuthor
import chat.matron.android.models.ItemAwaiting
import chat.matron.android.models.ItemKind
import chat.matron.android.models.TrackerItem
import chat.matron.android.platform.ApprovalKeyStore
import chat.matron.android.platform.SoftwareKeyProvider
import chat.matron.android.viewmodels.ApprovalCenter
import chat.matron.android.viewmodels.ApprovalCenter.Status
import chat.matron.android.viewmodels.ApprovalKeySetUpPrompt
import chat.matron.android.viewmodels.ApprovalKeysScreenModel
import chat.matron.android.viewmodels.FakeApprovalJournal
import chat.matron.android.viewmodels.InMemoryKeyValueStore
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/// The prompts to set up an approval key: the card at the top of For you in
/// both wordings, the Settings row, and the Set Up Approval Key button on the
/// bridge's notice, in its row and on its page. With APPROVAL_KEY_SHOTS set
/// to a directory, each is also written there as a PNG for the pull request.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h760dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ApprovalKeyPromptsRenderTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val now = Instant.parse("2026-12-01T12:00:00Z")

    private val notice = TrackerItem(
        id = "it_1", num = 41, kind = ItemKind.NOTICE, awaiting = ItemAwaiting.USER,
        title = "A secret reached you as a browser link",
        body = "An agent shared a secret with you as a plain browser link, because this account has no approval " +
            "key yet. Set one up and shared secrets will open only on a device that holds one.",
        labels = listOf("approval-key-setup"), originConvoID = "c1", createdBy = ItemAuthor.AGENT,
        createdAt = now.minusSeconds(600), actions = listOf("Seen"),
    )
    private val rows = listOf(
        DecisionsRow(
            TrackerItem(
                id = "it_2", num = 42, kind = ItemKind.QUESTION, awaiting = ItemAwaiting.USER,
                title = "Merge the release branch into main?", originConvoID = "c2", createdAt = now.minusSeconds(300),
                actions = listOf("Merge", "Wait"),
            ),
            "Release prep on box-a",
        ),
        DecisionsRow(notice, "Deploy staging on box-b"),
        DecisionsRow(
            TrackerItem(
                id = "it_3", num = 43, kind = ItemKind.QUESTION, awaiting = ItemAwaiting.USER,
                title = "Which time zone should the nightly report use?", originConvoID = "c3",
                createdAt = now.minusSeconds(1200),
            ),
            "Nightly report",
        ),
    )

    private var opened = 0

    private fun forYou(card: ApprovalKeySetUpPrompt.Card?) {
        compose.setContent {
            Screen {
                DecisionsListView(
                    model = DecisionsListModel(rows = rows, isSupported = true, isRefreshing = false),
                    onSelect = {}, onOpenConversation = {}, onRefresh = {}, now = now,
                    header = card?.let { c -> { ApprovalKeySetUpCard(c, onSetUp = { opened++ }, onNotNow = {}) } },
                    onSetUpApprovalKey = { opened++ },
                )
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun theFirstKeyCardSitsAboveTheList() {
        forYou(ApprovalKeySetUpPrompt.card(Status.NoAccountKey, "fingerprint", false, null, 0))
        compose.onNodeWithText("Approve with your fingerprint").assertExists()
        compose.onNodeWithText("Set Up").performClick()
        assertEquals(1, opened)
        shoot("for-you-first-key")
    }

    @Test
    fun theAddDeviceCardSitsAboveTheList() {
        forYou(ApprovalKeySetUpPrompt.card(Status.NoDeviceKey, "fingerprint", true, null, 0))
        compose.onNodeWithText("Add this device's approval key").assertExists()
        shoot("for-you-add-device")
    }

    @Test
    fun theNoticeRowOffersSetUp() {
        forYou(null)
        compose.onNodeWithTag("forYou.setUpApprovalKey").performClick()
        assertEquals(1, opened)
    }

    @Test
    fun theNoticePageOffersSetUp() {
        compose.setContent {
            Screen {
                ItemDetailView(
                    model = ItemDetailModel(
                        item = notice, comments = emptyList(), pending = emptyList(),
                        context = ItemContext(null, null, ItemContextConversation("c1", "Deploy staging on box-b")),
                        availableResolutions = emptyList(), isBusy = false, loadedCommentCount = 0,
                    ),
                    draft = "", onDraftChange = {}, image = { null }, onOpenAttachment = {}, onOpenLink = {},
                    onOpenConversation = {}, onSubmit = {}, onAttach = {}, onVoiceNote = {}, now = now,
                    onSetUpApprovalKey = { opened++ },
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Set Up Approval Key").performClick()
        assertEquals(1, opened)
        shoot("notice-detail")
    }

    private val journal = FakeApprovalJournal()

    private fun settingsRow() {
        val center = ApprovalCenter(
            journal, SoftwareKeyProvider(), ApprovalKeyStore(InMemoryKeyValueStore(), "journal.example", "alice"),
            "alice", 7, "Pixel", "journal.example",
        )
        val model = ApprovalKeysScreenModel(center)
        compose.setContent {
            Screen {
                Column(Modifier.testTag("settings").padding(16.dp)) { SecuritySection(null, null, null, approvalKeys = model) }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun theSettingsRowInvitesAFirstKey() {
        settingsRow()
        compose.onNodeWithText("Set up to open secrets with fingerprint").assertExists()
        compose.onNodeWithContentDescription("Needs attention").assertExists()
        shoot("settings-no-account-key", cropTo = "settings")
    }

    @Test
    fun theSettingsRowAsksForThisDevicesKey() {
        journal.keys += ApprovalKeyDTO("ab".repeat(32), "", "Tablet", 99)
        settingsRow()
        compose.onNodeWithText("Add a key to this device").assertExists()
        compose.onNodeWithContentDescription("Needs attention").assertExists()
        shoot("settings-no-device-key", cropTo = "settings")
    }

    @Composable
    private fun Screen(content: @Composable () -> Unit) {
        MatronTheme(appearance = MatronAppearance.Light) {
            Surface(Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize()) { content() } }
        }
    }

    /// [cropTo] names the tag of the node to keep; the whole screen otherwise.
    private fun shoot(name: String, cropTo: String? = null) {
        val dir = System.getenv("APPROVAL_KEY_SHOTS") ?: return
        // Drawn straight from the view: captureToImage needs a real window.
        val view = compose.activity.window.decorView.rootView
        val whole = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(whole))
        val bitmap = cropTo?.let { tag ->
            val box = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInWindow
            Bitmap.createBitmap(whole, box.left.toInt(), box.top.toInt(), box.width.toInt(), box.height.toInt())
        } ?: whole
        File(dir).mkdirs()
        File(dir, "android-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
