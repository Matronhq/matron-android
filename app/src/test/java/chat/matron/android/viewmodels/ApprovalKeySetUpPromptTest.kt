package chat.matron.android.viewmodels

import chat.matron.android.journal.approvals.ApprovalKeyDTO
import chat.matron.android.models.Contributor
import chat.matron.android.models.ItemAuthor
import chat.matron.android.models.ItemKind
import chat.matron.android.models.ItemState
import chat.matron.android.models.TrackerItem
import chat.matron.android.platform.ApprovalKeyAvailability
import chat.matron.android.platform.ApprovalKeyStore
import chat.matron.android.platform.SoftwareKeyProvider
import chat.matron.android.viewmodels.ApprovalCenter.Status
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import kotlin.test.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalKeySetUpPromptTest {
    private val journal = FakeApprovalJournal()
    private val keys = SoftwareKeyProvider()
    private val prefs = InMemoryKeyValueStore()
    private var clock = 1_790_000_000_000L
    private val center = ApprovalCenter(
        journal, keys, ApprovalKeyStore(prefs, "journal.example", "alice"), "alice", 7, "Pixel", "journal.example",
    )

    private fun prompt(user: String = "alice", host: String = "journal.example", c: ApprovalCenter = center) =
        ApprovalKeySetUpPrompt(c, prefs, host, user, now = { clock })

    @Test
    fun aNewAccountGetsTheFirstKeyWordsAndSetUpOpensTheForm() = runTest {
        center.refresh()
        val card = assertNotNull(prompt().card)
        assertEquals("Approve with your fingerprint", card.title)
        assertEquals(
            "Set up an approval key on this device. Secrets your agents share will then open only after you confirm with your fingerprint, " +
                "and risky approvals will need it too. A stolen password can't approve them.",
            card.body,
        )
        assertTrue(card.startsSetUp)
    }

    @Test
    fun anotherDevicesKeyGetsTheAddWords() = runTest {
        journal.keys += ApprovalKeyDTO("ab".repeat(32), "", "Tablet", 99)
        center.refresh()
        val card = assertNotNull(prompt().card)
        assertEquals("Add this device's approval key", card.title)
        assertEquals(
            "Your account has a key on another device. Add one here so this device can open secrets and approve " +
                "risky actions with your fingerprint.",
            card.body,
        )
        assertFalse(card.startsSetUp)
    }

    @Test
    fun theCardGoesOnceThisDeviceIsReady() = runTest {
        center.refresh()
        val prompt = prompt()
        assertNotNull(prompt.card)
        center.enrol("secret", "123456")
        assertEquals(Status.Ready, center.status.value)
        assertNull(prompt.card)
    }

    @Test
    fun aRevokedKeyWithAnotherLiveKeyGetsTheAddWords() = runTest {
        center.refresh()
        center.enrol("secret", "123456")
        val mine = journal.keys.last()
        journal.revokeApprovalKey(mine.keyID, "secret", "123456")
        journal.keys += ApprovalKeyDTO("cd".repeat(32), "", "Tablet", 99)
        center.refresh()
        assertEquals(Status.Revoked, center.status.value)
        assertEquals("Add this device's approval key", prompt().card?.title)
    }

    @Test
    fun anInvalidatedKeyAloneGetsTheFirstKeyWords() = runTest {
        center.refresh()
        center.enrol("secret", "123456")
        keys.invalidated += journal.keys.last().keyID
        center.refresh()
        assertEquals(Status.Invalidated, center.status.value)
        // This device's own key is still listed as live, but it is not
        // another device's.
        val card = assertNotNull(prompt().card)
        assertEquals("Approve with your fingerprint", card.title)
        // No other device can approve a new key: password and code it is.
        assertTrue(card.startsSetUp)
    }

    @Test
    fun setUpOpensTheFormOnlyWhenNoOtherDeviceHasALiveKey() {
        assertTrue(ApprovalKeySetUpPrompt.openSetUpForm(Status.NoAccountKey, false))
        assertTrue(ApprovalKeySetUpPrompt.openSetUpForm(Status.Revoked, false))
        assertTrue(ApprovalKeySetUpPrompt.openSetUpForm(Status.Invalidated, false))
        assertFalse(ApprovalKeySetUpPrompt.openSetUpForm(Status.Revoked, true))
        assertFalse(ApprovalKeySetUpPrompt.openSetUpForm(Status.Invalidated, true))
        assertFalse(ApprovalKeySetUpPrompt.openSetUpForm(Status.NoDeviceKey, true))
        assertFalse(ApprovalKeySetUpPrompt.openSetUpForm(Status.Ready, false))
    }

    @Test
    fun aDeviceThatCannotHoldAKeyGetsNoCard() = runTest {
        val noBiometric = ApprovalCenter(
            journal, SoftwareKeyProvider(ApprovalKeyAvailability.Unavailable("Set one up.")),
            ApprovalKeyStore(prefs, "journal.example", "alice"), "alice", 7, "Pixel", "journal.example",
        )
        noBiometric.refresh()
        assertNull(prompt(c = noBiometric).card)
    }

    @Test
    fun onlyTheStatesThatNeedAKeyShowTheCard() {
        val shown = listOf(Status.NoAccountKey, Status.NoDeviceKey, Status.Revoked, Status.Invalidated)
        val hidden = listOf(
            Status.Ready, Status.NeedsAttach, Status.WaitingForApproval, Status.Unavailable("x"),
            Status.Disabled, Status.Unknown,
        )
        for (s in shown) assertNotNull(ApprovalKeySetUpPrompt.card(s, "fingerprint", true, null, 0), s.toString())
        for (s in hidden) assertNull(s.toString(), ApprovalKeySetUpPrompt.card(s, "fingerprint", true, null, 0))
        assertNull(ApprovalKeySetUpPrompt.card(Status.NoAccountKey, null, false, null, 0))
    }

    @Test
    fun notNowHidesTheCardForTwoWeeksForThisAccountOnly() = runTest {
        center.refresh()
        prompt().notNow()
        assertNull(prompt().card)
        // Another account on this device, or the same name on another journal, still sees it.
        assertNotNull(prompt(user = "bob").card)
        assertNotNull(prompt(host = "other.example").card)
        clock += ApprovalKeySetUpPrompt.SNOOZE_MS - 1
        assertNull(prompt().card)
        clock += 1
        assertNotNull(prompt().card)
    }

    @Test
    fun theWordsFollowTheDevicesBiometric() {
        val card = ApprovalKeySetUpPrompt.card(Status.NoAccountKey, "biometrics", false, null, 0)
        assertEquals("Approve with your biometrics", card?.title)
    }

    // MARK: The bridge's notice

    private val notice = TrackerItem(
        id = "it_1", num = 12, kind = ItemKind.NOTICE, title = "A secret reached you as a browser link",
        labels = listOf("approval-key-setup"), originConvoID = "c1", createdBy = ItemAuthor.AGENT,
    )

    @Test
    fun theBridgesNoticeIsRecognised() {
        assertTrue(ApprovalKeySetUpNotice.matches(notice))
    }

    @Test
    fun onlyAnOpenAgentNoticeOfTheUsersOwnWithTheLabelCounts() {
        assertFalse(ApprovalKeySetUpNotice.matches(notice.copy(state = ItemState.CLOSED)))
        assertFalse(ApprovalKeySetUpNotice.matches(notice.copy(kind = ItemKind.QUESTION)))
        assertFalse(ApprovalKeySetUpNotice.matches(notice.copy(createdBy = ItemAuthor.USER)))
        assertFalse(ApprovalKeySetUpNotice.matches(notice.copy(labels = listOf("secret"))))
        assertFalse(ApprovalKeySetUpNotice.matches(notice.copy(originConvoID = "")))
        assertFalse(ApprovalKeySetUpNotice.matches(notice.copy(contributor = Contributor("bob", Contributor.Via.AGENT))))
    }
}
