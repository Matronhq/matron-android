package chat.matron.android.features.settings

import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import chat.matron.android.designsystem.MatronAppearance
import chat.matron.android.designsystem.MatronTheme
import chat.matron.android.journal.approvals.ApprovalKeyDTO
import chat.matron.android.platform.ApprovalKeyStore
import chat.matron.android.platform.SoftwareKeyProvider
import chat.matron.android.viewmodels.ApprovalCenter
import chat.matron.android.viewmodels.ApprovalCenter.Status
import chat.matron.android.viewmodels.ApprovalKeysScreenModel
import chat.matron.android.viewmodels.FakeApprovalJournal
import chat.matron.android.viewmodels.InMemoryKeyValueStore
import chat.matron.android.journal.JournalApiError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/// Settings ▸ Approval keys opened from the set-up card or notice: the
/// password-and-code form opens by itself when a fresh read finds no other
/// device's key, only once per visit, and survives the screen being rebuilt.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ApprovalKeysRouteTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val journal = FakeApprovalJournal()
    private val center = ApprovalCenter(
        journal, SoftwareKeyProvider(), ApprovalKeyStore(InMemoryKeyValueStore(), "journal.example", "alice"),
        "alice", 7, "Pixel", "journal.example",
    )
    /// The model the route shows: made inside the composition, as the app
    /// makes it, so a restore rebuilds it without its form.
    private lateinit var model: ApprovalKeysScreenModel

    private fun show(offerSetUp: Boolean = true): StateRestorationTester {
        val tester = StateRestorationTester(compose)
        tester.setContent {
            MatronTheme(appearance = MatronAppearance.Light) {
                val m = remember { ApprovalKeysScreenModel(center) }
                model = m
                ApprovalKeysRoute(m, offerSetUp = offerSetUp, onBack = {}, poll = false)
            }
        }
        compose.waitForIdle()
        return tester
    }

    @Test
    fun theFormOpensWhenTheAccountHasNoKey() {
        show()
        assertEquals(ApprovalKeysScreenModel.Form.SetUp, model.form.value)
    }

    /// The status cached since launch said another device had a key; the
    /// fresh read finds the account has none, so the form opens.
    @Test
    fun theOfferIsDecidedOnAFreshReadNotTheCachedStatus() {
        journal.keys += ApprovalKeyDTO("ab".repeat(32), "", "Tablet", 99)
        runBlocking { center.refresh() }
        assertEquals(Status.NoDeviceKey, center.status.value)
        journal.keys.clear()
        show()
        assertEquals(ApprovalKeysScreenModel.Form.SetUp, model.form.value)
    }

    @Test
    fun aDismissedFormStaysClosedAfterARestore() {
        val tester = show()
        assertEquals(ApprovalKeysScreenModel.Form.SetUp, model.form.value)
        model.closeForm()
        compose.waitForIdle()
        tester.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertNull(model.form.value)
    }

    @Test
    fun anOpenFormComesBackAfterARestore() {
        val tester = show()
        val before = model
        assertEquals(ApprovalKeysScreenModel.Form.SetUp, model.form.value)
        tester.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertNotSame("the restore made a new model", before, model)
        assertEquals(ApprovalKeysScreenModel.Form.SetUp, model.form.value)
    }

    @Test
    fun aKeyRemovedWithNoOtherLiveKeyGetsTheForm() {
        runBlocking {
            center.refresh()
            center.enrol("secret", "123456")
            journal.revokeApprovalKey(journal.keys.last().keyID, "secret", "123456")
        }
        show()
        assertEquals(Status.Revoked, center.status.value)
        assertEquals(ApprovalKeysScreenModel.Form.SetUp, model.form.value)
    }

    @Test
    fun anAccountWithAKeyElsewhereGetsNoForm() {
        journal.keys += ApprovalKeyDTO("ab".repeat(32), "", "Tablet", 99)
        show()
        assertEquals(Status.NoDeviceKey, center.status.value)
        assertNull(model.form.value)
    }

    @Test
    fun fromSettingsTheFormWaitsForTheButton() {
        show(offerSetUp = false)
        runBlocking { center.refresh() }
        compose.waitForIdle()
        assertNull(model.form.value)
    }

    /// The route's read returns after a newer one (the screen's poll) has
    /// started, so its answer is dropped and the status is still the one
    /// cached since launch. The offer waits for the newer answer.
    @Test
    fun anOvertakenReadDoesNotDecideOnTheCachedStatus() {
        journal.keys += ApprovalKeyDTO("ab".repeat(32), "", "Tablet", 99)
        runBlocking { center.refresh() }
        assertEquals(Status.NoDeviceKey, center.status.value)
        journal.keys.clear()
        val poll = CompletableDeferred<Unit>()
        val first = 2 // the read above was the first
        journal.onKeysRead = { n ->
            when (n) {
                // The route's read: the poll starts while it is in flight.
                first -> CoroutineScope(Dispatchers.Unconfined).launch { center.refresh() }
                // The poll's read, held back until the route's has returned.
                first + 1 -> poll.await()
            }
        }
        show()
        poll.complete(Unit)
        compose.waitForIdle()
        assertEquals(Status.NoAccountKey, center.status.value)
        // Decided on a read that landed, not on the cached NoDeviceKey.
        assertEquals(ApprovalKeysScreenModel.Form.SetUp, model.form.value)
    }

    /// The first read fails; meanwhile the user opens the form by hand and
    /// dismisses it. The read that then succeeds must not reopen it.
    @Test
    fun aFormDismissedWhileTheReadRetriesStaysClosed() {
        journal.keysReadError = JournalApiError.Transport("offline")
        show()
        assertNull(model.form.value)
        model.beginSetUp()
        compose.waitForIdle()
        model.closeForm()
        compose.waitForIdle()
        journal.keysReadError = null
        runBlocking { center.refresh() }
        compose.waitForIdle()
        assertEquals(Status.NoAccountKey, center.status.value)
        assertNull(model.form.value)
    }
}
