package chat.matron.android.viewmodels

import chat.matron.android.journal.approvals.ApprovalKeyAttachRequestDTO
import chat.matron.android.journal.approvals.ApprovalKeyDTO
import chat.matron.android.journal.approvals.ApprovalKeyDevice
import chat.matron.android.journal.approvals.ApprovalKeyKind
import chat.matron.android.journal.approvals.ApprovalKeyRequestDTO
import chat.matron.android.platform.ApprovalKeyStore
import chat.matron.android.platform.SoftwareKeyProvider
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalKeysScreenModelTest {
    private val journal = FakeApprovalJournal()
    private val store = ApprovalKeyStore(InMemoryKeyValueStore(), "journal.example", "alice")
    private val center = ApprovalCenter(journal, SoftwareKeyProvider(), store, "alice", 7, "Pixel", "journal.example")
    private val model = ApprovalKeysScreenModel(center, Locale.UK, ZoneOffset.UTC)

    @Test
    fun aNewAccountOffersSetUpOnly() = runTest {
        model.load()
        assertEquals("No approval key yet", model.statusTitle)
        assertTrue(model.canSetUp)
        assertFalse(model.canAskAnotherDevice)
        assertEquals("Set up to open secrets with fingerprint", model.summary)
        assertTrue(model.needsAttention)
        assertNull(model.fingerprint)
    }

    @Test
    fun theFormNeedsAPasswordAndSixDigitsAndForgetsThem() = runTest {
        model.load()
        model.beginSetUp()
        model.setPassword("secret")
        model.setCode("12 34-5")
        assertFalse(model.canSubmitForm)
        model.setCode("123456")
        assertTrue(model.canSubmitForm)
        assertTrue(model.submitForm())
        assertNull(model.form.value)
        assertEquals("", model.password.value)
        assertEquals("This device can approve", model.statusTitle)
        assertEquals(center.deviceFingerprint, model.fingerprint)
    }

    @Test
    fun aWrongPasswordStaysInTheFormWithTheReason() = runTest {
        model.load()
        model.beginSetUp()
        model.setPassword("wrong")
        model.setCode("123456")
        assertFalse(model.submitForm())
        assertEquals(ApprovalKeysScreenModel.Form.SetUp, model.form.value)
        assertEquals("That password is incorrect.", model.error.value)
        assertEquals("", model.password.value)
    }

    @Test
    fun anotherDevicesKeyAsksForAttentionAndOffersAsking() = runTest {
        journal.keys += ApprovalKeyDTO("ab".repeat(32), "", "Tablet", 99, createdAt = Instant.parse("2026-11-12T10:00:00Z"))
        model.load()
        assertEquals("This device has no key", model.statusTitle)
        assertTrue(model.canAskAnotherDevice)
        assertTrue(model.needsAttention)
        assertEquals("Add a key to this device", model.summary)
        val row = model.rows.single()
        assertEquals("Added with password and code · 12 Nov 2026", row.detail)
        assertNull(row.state)
        assertFalse(row.isThisDevice)
    }

    @Test
    fun removingWithoutAKeyOpensThePasswordForm() = runTest {
        val other = ApprovalKeyDTO("ab".repeat(32), "", "Tablet", null)
        journal.keys += other
        model.load()
        assertEquals("Not attached to a signed-in device", model.rows.single().state)
        model.remove(other)
        assertEquals(ApprovalKeysScreenModel.Form.Remove(other), model.form.value)
        model.setPassword("secret")
        model.setCode("123456")
        assertTrue(model.submitForm())
        assertEquals("Removed", model.rows.single().state?.take(7))
    }

    @Test
    fun thisDevicesOwnRequestIsItsStatusNotARowToApprove() = runTest {
        journal.keys += ApprovalKeyDTO("ab".repeat(32), "", "Tablet", 99)
        model.load()
        model.askAnotherDevice()
        journal.requests += ApprovalKeyRequestDTO("kr_x", "cd".repeat(32), "Laptop")
        model.load()
        assertEquals("Waiting for another device to approve", model.statusTitle)
        assertEquals(listOf("kr_x"), model.requests.map { it.id })
        assertEquals(center.deviceFingerprint, model.fingerprint)
    }

    @Test
    fun fingerprintsAreSplitInTwo() {
        assertEquals("7734 f909", ApprovalKeysScreenModel.grouped("7734f909"))
        assertEquals("abc", ApprovalKeysScreenModel.grouped("abc"))
    }

    // MARK: Passkeys

    private val passkeyID = "ef".repeat(32)
    private val browser = ApprovalKeyDevice(21, "Chrome", "web", Instant.parse("2026-12-22T10:02:00Z"))
    private fun passkey(synced: Boolean = true, suspended: Boolean = false, device: Long? = 21) = ApprovalKeyDTO(
        passkeyID, name = "Work laptop", deviceID = device, enrolledVia = ApprovalKeyDTO.EnrolledVia.DEVICE,
        createdAt = Instant.parse("2026-12-20T09:00:00Z"), kind = ApprovalKeyKind.PASSKEY,
        origin = "https://chat.example", rpID = "chat.example", synced = synced,
        suspendedAt = if (suspended) Instant.parse("2026-12-22T09:00:00Z") else null,
    )

    /// This device with a key of its own.
    private suspend fun ready() {
        model.load()
        center.enrol("secret", "123456")
    }

    @Test
    fun passkeysAreListedApartAsALowerKind() = runTest {
        ready()
        journal.keys += passkey()
        journal.keys += ApprovalKeyDTO("9b".repeat(32), name = "Later", deviceID = null, kind = ApprovalKeyKind("later"))
        model.load()
        assertEquals(listOf("Pixel"), model.rows.map { it.key.name })
        assertEquals(listOf("Work laptop", "Later"), model.passkeyRows.map { it.key.name })
        val row = model.passkeyRows.first()
        assertEquals("Passkey for https://chat.example · synced passkey · 20 Dec 2026", row.detail)
        assertNull(row.state)
        assertFalse(row.isSuspended)
        assertFalse(model.needsAttention)
    }

    @Test
    fun aPasskeySaysWhereItLivesAndWhetherItIsAttached() = runTest {
        ready()
        journal.keys += passkey(synced = false, device = null)
        model.load()
        val row = model.passkeyRows.single()
        assertEquals("Passkey for https://chat.example · this device only · 20 Dec 2026", row.detail)
        assertEquals("Not attached to a browser sign-in", row.state)
        assertEquals("Passkey for an unknown origin · unknown storage", model.passkeyLine(null, null))
    }

    @Test
    fun aSuspendedPasskeyAsksForAttentionAndCanBeKept() = runTest {
        ready()
        journal.keys += passkey(suspended = true)
        model.load()
        val row = model.passkeyRows.single()
        assertTrue(row.isSuspended)
        assertEquals(ApprovalKeysScreenModel.SUSPENDED_NOTE, row.state)
        assertTrue(model.needsAttention)
    }

    @Test
    fun aRequestShowsTheAskingDevice() = runTest {
        assertEquals("Asked from Chrome · Web browser · signed in 22 Dec 2026, 10:02", model.deviceLine(browser))
        assertEquals(
            "Asked from Unnamed device · Unknown platform",
            model.deviceLine(ApprovalKeyDevice(4, "", null, null)),
        )
        assertNull(model.deviceLine(null))
    }

    @Test
    fun aPasskeyWaitingToMoveAsksForAttention() = runTest {
        ready()
        journal.keys += passkey(device = null)
        assertFalse(model.needsAttention)
        journal.attachRequests += ApprovalKeyAttachRequestDTO(
            "ar_1", passkeyID, "Work laptop", "https://chat.example", device = browser,
            subject = mapOf("op" to "attach_key", "key_id" to passkeyID, "device" to "21"),
        )
        // One for an app key, and one whose labels differ from the key's.
        journal.attachRequests += ApprovalKeyAttachRequestDTO(
            "ar_2", journal.keys.first().keyID, "Pixel", device = browser, subject = null,
        )
        model.load()
        assertEquals(listOf("ar_1"), model.attachRequests.map { it.id })
        assertTrue(model.needsAttention)
        journal.attachRequests[0] = journal.attachRequests[0].copy(name = "Other", origin = "https://other.example")
        model.load()
        assertEquals("Work laptop" to "https://chat.example", model.attachRequests.single().let { it.name to it.origin })
    }

    @Test
    fun aPasskeyIsNoOtherDeviceThatCouldAddAKey() = runTest {
        journal.keys += passkey()
        model.load()
        assertFalse(ApprovalKeySetUpPrompt.otherLiveKey(center))
        journal.keys += ApprovalKeyDTO("ab".repeat(32), "", "Tablet", 99)
        model.load()
        assertTrue(ApprovalKeySetUpPrompt.otherLiveKey(center))
    }

    @Test
    fun removingTheLastAppKeyListsThePasskeysThatGoWithIt() = runTest {
        ready()
        val mine = journal.keys.single()
        journal.keys[0] = mine.copy(revokesPasskeys = listOf(passkeyID))
        journal.keys += passkey()
        model.load()
        val appKey = model.rows.single().key
        assertEquals("Remove the approval key Pixel?", model.removalTitle(appKey))
        assertEquals(
            "It will no longer approve anything, and can't be added back. Boxes that pin it keep trusting it until " +
                "their key file is changed.\n\nIt's the last app key on the account, so these passkeys are removed " +
                "with it: Work laptop (efef efef).",
            model.removalMessage(appKey),
        )
        val pk = model.passkeyRows.single().key
        assertEquals("Remove the passkey Work laptop?", model.removalTitle(pk))
        assertEquals("It will no longer approve anything, and can't be added back.", model.removalMessage(pk))
    }
}
