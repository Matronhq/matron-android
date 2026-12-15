package chat.matron.android.features.settings

import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import chat.matron.android.designsystem.MatronAppearance
import chat.matron.android.designsystem.MatronTheme
import chat.matron.android.journal.approvals.ApprovalKeyDTO
import chat.matron.android.platform.ApprovalKeyStore
import chat.matron.android.platform.SoftwareKeyProvider
import chat.matron.android.viewmodels.ApprovalCenter
import chat.matron.android.viewmodels.ApprovalKeysScreenModel
import chat.matron.android.viewmodels.FakeApprovalJournal
import chat.matron.android.viewmodels.InMemoryKeyValueStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/// Settings ▸ Approval keys opened from the set-up card or notice: the
/// password-and-code form opens by itself when the account has no key,
/// once the keys are read, and only once per visit.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ApprovalKeysRouteTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val journal = FakeApprovalJournal()
    private val center = ApprovalCenter(
        journal, SoftwareKeyProvider(), ApprovalKeyStore(InMemoryKeyValueStore(), "journal.example", "alice"),
        "alice", 7, "Pixel", "journal.example",
    )
    private val model = ApprovalKeysScreenModel(center)

    private fun show(offerSetUp: Boolean = true): StateRestorationTester {
        val tester = StateRestorationTester(compose)
        tester.setContent {
            MatronTheme(appearance = MatronAppearance.Light) {
                ApprovalKeysRoute(model, offerSetUp = offerSetUp, onBack = {}, poll = false)
            }
        }
        compose.waitForIdle()
        return tester
    }

    private fun read() {
        runBlocking { center.refresh() }
        compose.waitForIdle()
    }

    @Test
    fun theFormOpensOnceTheKeysAreReadAndTheAccountHasNone() {
        show()
        // Opened before the launch refresh answered: nothing is known yet.
        assertNull(model.form.value)
        read()
        assertEquals(ApprovalKeysScreenModel.Form.SetUp, model.form.value)
    }

    @Test
    fun aDismissedFormStaysClosedAfterARestore() {
        val tester = show()
        read()
        assertEquals(ApprovalKeysScreenModel.Form.SetUp, model.form.value)
        model.closeForm()
        compose.waitForIdle()
        tester.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertNull(model.form.value)
    }

    @Test
    fun anAccountWithAKeyElsewhereGetsNoForm() {
        journal.keys += ApprovalKeyDTO("ab".repeat(32), "", "Tablet", 99)
        show()
        read()
        assertNull(model.form.value)
    }

    @Test
    fun fromSettingsTheFormWaitsForTheButton() {
        show(offerSetUp = false)
        read()
        assertNull(model.form.value)
    }
}
