package chat.matron.android.viewmodels

import chat.matron.android.journal.JournalApiError
import chat.matron.android.journal.approvals.ApprovalError
import chat.matron.android.journal.approvals.ApprovalKeyAttachRequestDTO
import chat.matron.android.journal.approvals.ApprovalKeyDTO
import chat.matron.android.journal.approvals.ApprovalKeyDevice
import chat.matron.android.journal.approvals.ApprovalKeyKind
import chat.matron.android.journal.approvals.ApprovalKeyRequestDTO
import java.time.Instant
import chat.matron.android.journal.approvals.ApprovalKeyError
import chat.matron.android.journal.approvals.ApprovalKeyFailure
import chat.matron.android.journal.approvals.ApprovalRequest
import chat.matron.android.journal.approvals.ApprovalStatement
import chat.matron.android.journal.objectOrNull
import chat.matron.android.journal.parseJsonObjectOrNull
import chat.matron.android.journal.stringOrNull
import chat.matron.android.platform.ApprovalKeyAvailability
import chat.matron.android.platform.ApprovalKeyStore
import chat.matron.android.platform.SoftwareKeyProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ApprovalCenterTest {
    private val journal = FakeApprovalJournal()
    private val keys = SoftwareKeyProvider()
    private val prefs = InMemoryKeyValueStore()
    private val store = ApprovalKeyStore(prefs, "journal.example", "alice")

    private fun center(deviceID: Long? = 7, provider: SoftwareKeyProvider = keys) = ApprovalCenter(
        api = journal, keys = provider, store = store, user = "alice", deviceID = deviceID,
        deviceName = "Pixel of alice", journalHost = "journal.example", now = { 1_790_000_000_000 },
    )

    private val tap = ApprovalRequest(
        kind = ApprovalStatement.Kind.ItemTap("it_1", 7, null, "Go", "digest"),
        subject = mapOf("box" to "box-a"), headline = "Deploy box-a", reference = "#7", button = "Go",
    )

    /// This device's key, enrolled with password and code.
    private suspend fun enrolled(center: ApprovalCenter): ApprovalKeyDTO {
        center.refresh()
        center.enrol("secret", "123456")
        return journal.keys.last()
    }

    @Test
    fun noKeyOnTheAccountSignsNothing() = runTest {
        val center = center()
        assertNull(center.sign(tap))
        assertNull(center.prompt.value)
        assertEquals(ApprovalCenter.Status.NoAccountKey, center.status.value)
    }

    @Test
    fun aJournalWithoutTheRouteSignsNothing() = runTest {
        journal.keysReadError = JournalApiError.NotFound
        val center = center()
        assertNull(center.sign(tap))
        assertEquals(ApprovalCenter.Status.Disabled, center.status.value)
    }

    @Test
    fun aKeysReadThatFailsIsNeverSilentlyUnsigned() = runTest {
        journal.keysReadError = JournalApiError.Transport("down")
        try {
            center().sign(tap)
            fail("expected a throw")
        } catch (e: JournalApiError.Transport) {
            // expected
        }
    }

    @Test
    fun enrolMakesAKeyAndTheDeviceIsReady() = runTest {
        val center = center()
        val key = enrolled(center)
        assertEquals("Pixel of alice", key.name)
        assertEquals(store.load()!!.keyID, key.keyID)
        assertEquals(ApprovalCenter.Status.Ready, center.status.value)
        assertEquals(key.keyID.take(8), center.deviceFingerprint)
    }

    @Test
    fun aConfirmedTapIsSignedOverWhatWasShown() = runTest {
        val center = center()
        enrolled(center)
        val signing = async { center.sign(tap) }
        runCurrent()
        val prompt = center.prompt.value
        assertNotNull(prompt)
        assertEquals(tap, prompt!!.request)
        assertEquals(false, prompt.attachesFirst)
        center.confirm()
        val approval = signing.await()!!
        assertNull(center.prompt.value)
        val st = parseJsonObjectOrNull(approval.statement)!!
        assertEquals("item_tap", st.stringOrNull("type"))
        assertEquals("journal.example", st.stringOrNull("journal"))
        assertEquals("alice", st.stringOrNull("user"))
        assertEquals("nonce-1", st.stringOrNull("nonce"))
        assertEquals("Go", st.stringOrNull("action"))
        assertEquals("box-a", st.objectOrNull("subject")!!.stringOrNull("box"))
        assertTrue(FakeApprovalJournal.verifies(journal.keys.last().publicKey, approval))
    }

    @Test
    fun cancelSendsNothing() = runTest {
        val center = center()
        enrolled(center)
        val signing = async { runCatching { center.sign(tap) } }
        runCurrent()
        center.cancel()
        assertEquals(ApprovalKeyFailure.Cancelled, signing.await().exceptionOrNull())
        assertNull(center.prompt.value)
    }

    @Test
    fun aKeyFromAnEarlierSignInIsReattachedFirst() = runTest {
        enrolled(center())
        // Signed in again: a new device id, the key still the account's.
        journal.callerDevice = 8
        val center = center(deviceID = 8)
        center.refresh()
        assertEquals(ApprovalCenter.Status.NeedsAttach, center.status.value)
        val signing = async { center.sign(tap) }
        runCurrent()
        assertEquals(true, center.prompt.value!!.attachesFirst)
        center.confirm()
        val approval = signing.await()!!
        // The attach went first, signed by the key itself, and moved the key
        // to this sign-in.
        assertEquals("attach_key", journal.accepted.single().objectOrNull("subject")!!.stringOrNull("op"))
        assertEquals(8L, journal.keys.single().deviceID)
        // The tap's own signature is one the journal takes from device 8.
        journal.check(approval.copy(), "item_tap", mapOf("box" to "box-a"))
        assertEquals(ApprovalCenter.Status.Ready, center.status.value)
    }

    @Test
    fun aLostEnrolmentAnswerNeverCostsTheKey() = runTest {
        val center = center()
        center.refresh()
        // The journal enrolled the key, but the answer never came.
        journal.loseEnrolAnswer = true
        assertTrue(runCatching { center.enrol("secret", "123456") }.isFailure)
        val kept = store.load()!!
        assertEquals(kept.keyID, journal.keys.single().keyID)
        // Trying again finds it already on the account: kept, and ready.
        center.enrol("secret", "123456")
        assertEquals(kept, store.load())
        assertEquals(ApprovalCenter.Status.Ready, center.status.value)
    }

    @Test
    fun keyExistsForALiveKeyKeepsIt() = runTest {
        val center = center()
        center.refresh()
        // The enrolment lands, but is answered key_exists (a retry racing a
        // lost answer): the recovery read finds it live, and it is kept.
        journal.keyExistsAfterEnrol = true
        center.enrol("secret", "123456")
        val kept = store.load()!!
        assertEquals(kept.keyID, journal.keys.single().keyID)
        assertEquals(false, journal.keyExistsAfterEnrol)
        assertEquals(ApprovalCenter.Status.Ready, center.status.value)
    }

    @Test
    fun anotherDevicesKeyLeavesThisOneUnableToSign() = runTest {
        journal.keys += ApprovalKeyDTO("ab".repeat(32), "", "Tablet", 99)
        val center = center()
        center.refresh()
        assertEquals(ApprovalCenter.Status.NoDeviceKey, center.status.value)
        try {
            center.sign(tap)
            fail("expected a throw")
        } catch (e: ApprovalError.NoKeyOnThisDevice) {
            // expected
        }
    }

    @Test
    fun aRevokedKeyIsSaidSo() = runTest {
        val center = center()
        val key = enrolled(center)
        journal.revokeApprovalKey(key.keyID, "secret", "123456")
        journal.keys += ApprovalKeyDTO("cd".repeat(32), "", "Tablet", 99)
        center.refresh()
        assertEquals(ApprovalCenter.Status.Revoked, center.status.value)
        try {
            center.sign(tap)
            fail("expected a throw")
        } catch (e: ApprovalError.KeyRevoked) {
            // expected
        }
    }

    @Test
    fun aKeyDestroyedByABiometricChangeIsInvalidated() = runTest {
        val center = center()
        val key = enrolled(center)
        keys.invalidated += key.keyID
        center.refresh()
        assertEquals(ApprovalCenter.Status.Invalidated, center.status.value)
    }

    @Test
    fun aDeviceWithoutStrongBiometricsIsUnavailable() = runTest {
        val center = center(provider = SoftwareKeyProvider(ApprovalKeyAvailability.Unavailable("Set one up.")))
        center.refresh()
        assertEquals(ApprovalCenter.Status.Unavailable("Set one up."), center.status.value)
    }

    @Test
    fun aKeyThatExistedIsDroppedSoTheNextTryMakesANewOne() = runTest {
        val center = center()
        center.refresh()
        journal.refuseEnrolWith = ApprovalKeyError.KeyExists
        runCatching { center.enrol("secret", "123456") }
        assertNull(store.load())
        journal.refuseEnrolWith = ApprovalKeyError.BadCode
        runCatching { center.enrol("secret", "123456") }
        val kept = store.load()
        assertNotNull(kept)
        // A refused try keeps the key for the next.
        journal.refuseEnrolWith = null
        center.enrol("secret", "123456")
        assertEquals(kept!!.keyID, journal.keys.single().keyID)
    }

    @Test
    fun askingAnotherDeviceWaitsThenAnApprovalFromAKeyedDeviceAddsIt() = runTest {
        // Device 7 has a key; the new phone (its own store) asks.
        val first = center()
        enrolled(first)
        val newStore = ApprovalKeyStore(InMemoryKeyValueStore(), "journal.example", "alice")
        val second = ApprovalCenter(journal, SoftwareKeyProvider(), newStore, "alice", 8, "New phone", "journal.example")
        journal.callerDevice = 8
        second.refresh()
        second.requestFromAnotherDevice()
        assertEquals(ApprovalCenter.Status.WaitingForApproval, second.status.value)
        journal.callerDevice = 7
        first.refresh()
        val request = journal.requests.single()
        assertEquals(newStore.load()!!.keyID, request.keyID)
        val approving = async { first.approve(request) }
        runCurrent()
        assertEquals(mapOf("key_id" to request.keyID, "op" to "enrol_key"), first.prompt.value!!.request.subject)
        first.confirm()
        approving.await()
        assertTrue(journal.keys.any { it.keyID == request.keyID && it.enrolledVia == ApprovalKeyDTO.EnrolledVia.DEVICE })
        // The new phone's key is attached to it: it can approve now.
        journal.callerDevice = 8
        second.refresh()
        assertEquals(ApprovalCenter.Status.Ready, second.status.value)
    }

    @Test
    fun aKeyRecordFollowsTheJournalsBasePath() {
        assertEquals("journal.example/team-a", ApprovalCenter.journalScope("https://Journal.Example/team-a/"))
        assertEquals("journal.example", ApprovalCenter.journalScope("https://journal.example/"))
        assertEquals("journal.example:8443/b", ApprovalCenter.journalScope("https://journal.example:8443/b"))
    }

    @Test
    fun revokingThisDevicesKeyDeletesIt() = runTest {
        val center = center()
        val key = enrolled(center)
        val revoking = async { center.revoke(key) }
        runCurrent()
        center.confirm()
        revoking.await()
        assertNull(store.load())
        assertTrue(journal.keys.single().revokedAt != null)
    }

    @Test
    fun unlockSignsWithTheHeldKeyWithoutReadingTheKeys() = runTest {
        val center = center()
        enrolled(center)
        journal.keysReadError = JournalApiError.Http(423, "account_locked")
        val signing = async { center.signUnlock(1_789_000_000_000, "The lock ends.") }
        runCurrent()
        assertEquals(mapOf("op" to "clear_panic", "since" to "1789000000000"), center.prompt.value!!.request.subject)
        center.confirm()
        val approval = signing.await()
        assertEquals("account", parseJsonObjectOrNull(approval.statement)!!.stringOrNull("type"))
    }

    @Test
    fun aRequestForAKeySinceDestroyedIsNotWaitedOn() = runTest {
        journal.keys += ApprovalKeyDTO("ab".repeat(32), "", "Tablet", 99)
        val center = center()
        center.refresh()
        center.requestFromAnotherDevice()
        assertEquals(ApprovalCenter.Status.WaitingForApproval, center.status.value)
        keys.invalidated += store.load()!!.keyID
        center.refresh()
        assertEquals(ApprovalCenter.Status.NoDeviceKey, center.status.value)
    }

    @Test
    fun theReattachNoteGoesOnceTheKeyIsAttached() = runTest {
        enrolled(center())
        journal.callerDevice = 8
        val center = center(deviceID = 8)
        center.refresh()
        val signing = async { runCatching { center.sign(tap) } }
        runCurrent()
        assertEquals(true, center.prompt.value!!.attachesFirst)
        // The attach goes through; the tap's own nonce is refused once.
        journal.failNextNonceCheck = true
        center.confirm()
        runCurrent()
        assertEquals(false, center.prompt.value!!.attachesFirst)
        center.cancel()
        signing.await()
    }

    @Test
    fun aKeyWithNoBiometricLeftToUnlockItCannotSign() = runTest {
        val provider = SoftwareKeyProvider()
        enrolled(center(provider = provider))
        val withoutBiometrics = SoftwareKeyProvider(ApprovalKeyAvailability.Unavailable("Set one up."))
        val center = center(provider = withoutBiometrics)
        center.refresh()
        assertEquals(ApprovalCenter.Status.Unavailable("Set one up."), center.status.value)
        assertEquals(false, center.canSign)
    }

    @Test
    fun journalHostKeepsOnlyANonDefaultPort() {
        assertEquals("journal.example", ApprovalCenter.journalHost("https://Journal.Example/"))
        assertEquals("journal.example", ApprovalCenter.journalHost("https://journal.example:443"))
        assertEquals("journal.example:8443", ApprovalCenter.journalHost("https://journal.example:8443/x"))
        assertEquals("localhost:8080", ApprovalCenter.journalHost("http://localhost:8080"))
        assertEquals("localhost", ApprovalCenter.journalHost("http://localhost:80"))
    }

    // MARK: Passkeys

    private val passkeyID = "ef".repeat(32)
    private val browser = ApprovalKeyDevice(21, "Chrome", "web", Instant.ofEpochMilli(1_790_000_000_000))
    private val passkeySubject = mapOf(
        "op" to "enrol_key", "key_id" to passkeyID, "kind" to "passkey", "rp_id" to "chat.example",
        "origin" to "https://chat.example", "credential_id_sha256" to "0a".repeat(32), "name" to "Work laptop",
        "synced" to "true",
    )

    private fun passkeyRequest(subject: Map<String, String>?, synced: Boolean? = true) = ApprovalKeyRequestDTO(
        "kr_p", passkeyID, "Work laptop", kind = ApprovalKeyKind.PASSKEY, device = browser, subject = subject,
        origin = "https://chat.example", rpID = "chat.example", synced = synced,
    )

    private fun passkey(device: Long? = 21, suspended: Boolean = false) = ApprovalKeyDTO(
        passkeyID, name = "Work laptop", deviceID = device, kind = ApprovalKeyKind.PASSKEY,
        origin = "https://chat.example", rpID = "chat.example",
        suspendedAt = if (suspended) Instant.ofEpochMilli(1_790_000_100_000) else null,
    )

    /// Starts [work], confirms the sheet it puts up, and returns what the
    /// sheet showed.
    private suspend fun kotlinx.coroutines.test.TestScope.confirming(center: ApprovalCenter, work: suspend () -> Unit): ApprovalRequest {
        val running = async { work() }
        runCurrent()
        val shown = center.prompt.value!!.request
        center.confirm()
        running.await()
        return shown
    }

    /// Expects [work] to be refused before anything is put on the sheet.
    private suspend fun kotlinx.coroutines.test.TestScope.refused(center: ApprovalCenter, label: String, work: suspend () -> Unit) {
        val running = async { runCatching { work() } }
        runCurrent()
        assertNull("$label: reached the sheet", center.prompt.value)
        val error = running.await().exceptionOrNull()
        assertTrue("$label: $error", error is ApprovalError.SubjectMismatch)
    }

    @Test
    fun approvingAPasskeySignsThePublishedSubjectAndShowsTheAskingDevice() = runTest {
        val center = center()
        enrolled(center)
        journal.requests += passkeyRequest(passkeySubject)
        center.refresh()
        val request = center.state.value!!.requests.single()
        val shown = confirming(center) { center.approve(request) }
        assertEquals(passkeySubject, shown.subject)
        val detail = shown.detail!!
        assertTrue(detail, detail.contains("Asked from Chrome · Web browser · signed in"))
        assertTrue(detail, detail.contains("For https://chat.example"))
        assertTrue(detail, detail.contains("Synced passkey"))
        assertTrue(detail, detail.contains(passkeyID.take(8)))
        // The journal took exactly that subject, as an account statement.
        val accepted = journal.accepted.last()
        assertEquals("account", accepted.stringOrNull("type"))
        assertEquals("true", accepted.objectOrNull("subject")!!.stringOrNull("synced"))
        assertTrue(journal.keys.last().isPasskey)
    }

    @Test
    fun aDeviceOnlyPasskeyIsShownAsOne() = runTest {
        val center = center()
        enrolled(center)
        journal.requests += passkeyRequest(passkeySubject + ("synced" to "false"), synced = false)
        center.refresh()
        val shown = confirming(center) { center.approve(center.state.value!!.requests.single()) }
        assertTrue(shown.detail, shown.detail!!.contains("This device only"))
        assertEquals("false", shown.subject["synced"])
    }

    @Test
    fun aPasskeyRequestWhoseSubjectSaysSomethingElseIsRefusedBeforeTheSheet() = runTest {
        val center = center()
        enrolled(center)
        val forged = mapOf(
            "another key" to passkeySubject + ("key_id" to "12".repeat(32)),
            "another origin" to passkeySubject + ("origin" to "https://evil.example"),
            "an rp id that is not the origin's host" to passkeySubject + ("rp_id" to "example"),
            "another name" to passkeySubject + ("name" to "Phone"),
            "device only, shown as synced" to passkeySubject + ("synced" to "false"),
            "an extra member" to passkeySubject + ("extra" to "1"),
            "an enclave kind" to passkeySubject + ("kind" to "enclave"),
            "the short form" to mapOf("op" to "enrol_key", "key_id" to passkeyID),
            "a credential hash that is not one" to passkeySubject + ("credential_id_sha256" to "x"),
            "no subject" to null,
        )
        for ((label, subject) in forged) {
            journal.requests.clear()
            journal.requests += passkeyRequest(subject)
            center.refresh()
            refused(center, label) { center.approve(center.state.value!!.requests.single()) }
        }
        // A request of a kind this app does not know is refused too.
        journal.requests.clear()
        journal.requests += passkeyRequest(passkeySubject).copy(kind = ApprovalKeyKind("later"))
        center.refresh()
        refused(center, "an unknown kind") { center.approve(center.state.value!!.requests.single()) }
        assertEquals("only the enrolment's own key", 1, journal.keys.size)
    }

    @Test
    fun anAppKeyRequestWithAPublishedSubjectThatDiffersIsRefused() = runTest {
        val center = center()
        enrolled(center)
        journal.requests += ApprovalKeyRequestDTO(
            "kr_1", "cd".repeat(32), "Tablet", device = browser, subject = mapOf("op" to "enrol_key", "key_id" to passkeyID),
        )
        center.refresh()
        refused(center, "another key's subject") { center.approve(center.state.value!!.requests.single()) }
    }

    @Test
    fun anAppKeyRequestFromAJournalWithKindsShowsTheAskingDevice() = runTest {
        val center = center()
        enrolled(center)
        val newKey = "cd".repeat(32)
        journal.requests += ApprovalKeyRequestDTO(
            "kr_1", newKey, "Tablet", device = browser.copy(name = "Tablet", platform = "android"),
            subject = mapOf("op" to "enrol_key", "key_id" to newKey),
        )
        center.refresh()
        val shown = confirming(center) { center.approve(center.state.value!!.requests.single()) }
        assertEquals(mapOf("op" to "enrol_key", "key_id" to newKey), shown.subject)
        assertTrue(shown.detail, shown.detail!!.contains("Asked from Tablet · Android · signed in"))
    }

    @Test
    fun approvingAMoveSignsAttachKeyForThatDevice() = runTest {
        val center = center()
        enrolled(center)
        journal.keys += passkey(device = null)
        val subject = mapOf("op" to "attach_key", "key_id" to passkeyID, "device" to "21")
        journal.attachRequests += ApprovalKeyAttachRequestDTO(
            "ar_1", passkeyID, "Work laptop", "https://chat.example", device = browser, subject = subject,
        )
        center.refresh()
        val request = center.state.value!!.attachRequests.single()
        val shown = confirming(center) { center.approveAttach(request) }
        assertEquals(subject, shown.subject)
        assertTrue(shown.detail, shown.detail!!.contains("Asked from Chrome · Web browser"))
        assertTrue(shown.detail, shown.detail!!.contains("https://chat.example"))
        assertEquals(listOf("ar_1"), journal.approvedAttaches)
        assertEquals("account", journal.accepted.last().stringOrNull("type"))
        assertEquals(21L, journal.keys.last().deviceID)
        assertTrue(center.state.value!!.attachRequests.isEmpty())
    }

    @Test
    fun aMoveIsShownUnderTheNameAndOriginTheAccountLists() = runTest {
        val center = center()
        enrolled(center)
        journal.keys += passkey(device = null)
        // The request's own labels say another passkey; the key it names is
        // the one that would move.
        journal.attachRequests += ApprovalKeyAttachRequestDTO(
            "ar_1", passkeyID, "Home desktop", "https://other.example", device = browser,
            subject = mapOf("op" to "attach_key", "key_id" to passkeyID, "device" to "21"),
        )
        center.refresh()
        val shown = confirming(center) { center.approveAttach(center.state.value!!.attachRequests.single()) }
        assertEquals("Use the passkey Work laptop in a new sign-in", shown.headline)
        assertTrue(shown.detail, shown.detail!!.contains("For https://chat.example"))
        assertTrue(shown.detail, !shown.detail!!.contains("other.example"))
    }

    @Test
    fun aMoveForAnotherDeviceOpOrKindOfKeyIsRefused() = runTest {
        val center = center()
        val mine = enrolled(center)
        journal.keys += passkey(device = null)
        val subjects = listOf(
            mapOf("op" to "attach_key", "key_id" to passkeyID, "device" to "22"),
            mapOf("op" to "attach_key", "key_id" to passkeyID),
            mapOf("op" to "enrol_key", "key_id" to passkeyID, "device" to "21"),
            mapOf("op" to "attach_key", "key_id" to passkeyID, "device" to "21", "extra" to "1"),
            null,
        )
        for (subject in subjects) {
            journal.attachRequests.clear()
            journal.attachRequests += ApprovalKeyAttachRequestDTO("ar_1", passkeyID, "Work laptop", device = browser, subject = subject)
            center.refresh()
            refused(center, "$subject") { center.approveAttach(center.state.value!!.attachRequests.single()) }
        }
        // An app key never moves this way, whatever the subject says.
        journal.attachRequests.clear()
        journal.attachRequests += ApprovalKeyAttachRequestDTO(
            "ar_2", mine.keyID, "Pixel", device = browser,
            subject = mapOf("op" to "attach_key", "key_id" to mine.keyID, "device" to "21"),
        )
        center.refresh()
        refused(center, "an app key's move") { center.approveAttach(center.state.value!!.attachRequests.single()) }
        // Nor a passkey that was removed, or one the account does not list.
        journal.attachRequests.clear()
        journal.keys[journal.keys.lastIndex] = passkey(device = null).copy(revokedAt = Instant.now())
        journal.attachRequests += ApprovalKeyAttachRequestDTO(
            "ar_3", passkeyID, "Work laptop", device = browser,
            subject = mapOf("op" to "attach_key", "key_id" to passkeyID, "device" to "21"),
        )
        center.refresh()
        refused(center, "a removed passkey") { center.approveAttach(center.state.value!!.attachRequests.single()) }
        assertTrue(journal.approvedAttaches.isEmpty())
    }

    @Test
    fun keepingASuspendedPasskeySignsConfirmKey() = runTest {
        val center = center()
        enrolled(center)
        journal.keys += passkey(suspended = true)
        center.refresh()
        val key = center.state.value!!.key(passkeyID)!!
        val shown = confirming(center) { center.confirmPasskey(key) }
        assertEquals(mapOf("op" to "confirm_key", "key_id" to passkeyID), shown.subject)
        assertEquals(listOf(passkeyID), journal.confirmed)
        assertEquals(false, center.state.value!!.key(passkeyID)!!.isSuspended)
        // A passkey that is not suspended, or an app key, is never confirmed.
        center.confirmPasskey(center.state.value!!.key(passkeyID)!!)
        center.confirmPasskey(journal.keys.first())
        assertNull(center.prompt.value)
        assertEquals(1, journal.confirmed.size)
    }

    @Test
    fun removingTheLastAppKeyNamesThePasskeysThatGoWithIt() = runTest {
        val center = center()
        val mine = enrolled(center)
        val unlisted = "9b".repeat(32)
        journal.keys[0] = mine.copy(revokesPasskeys = listOf(passkeyID, unlisted))
        journal.keys += passkey()
        center.refresh()
        val key = center.state.value!!.key(mine.keyID)!!
        assertEquals(listOf("Work laptop", ""), center.passkeysRemoved(key).map { it.name })
        val shown = confirming(center) { center.revoke(key) }
        assertTrue(shown.detail, shown.detail!!.contains("Work laptop (${passkeyID.take(8)})"))
        assertTrue(shown.detail, shown.detail!!.contains("Passkey (${unlisted.take(8)})"))
        assertEquals("Remove the approval key Pixel of alice", shown.headline)
    }

    @Test
    fun removingAPasskeySignsRevokeAndSaysPasskey() = runTest {
        val center = center()
        enrolled(center)
        journal.keys += passkey()
        center.refresh()
        val shown = confirming(center) { center.revoke(center.state.value!!.key(passkeyID)!!) }
        assertEquals("Remove the passkey Work laptop", shown.headline)
        assertEquals(mapOf("op" to "revoke_key", "key_id" to passkeyID), shown.subject)
        assertEquals(false, journal.keys.last().isLive)
        // This device's own key is untouched.
        assertEquals(ApprovalCenter.Status.Ready, center.status.value)
    }

    @Test
    fun aPasskeyAloneNeverCountsAsTheAccountHavingAKey() = runTest {
        journal.keys += passkey()
        val center = center()
        center.refresh()
        assertEquals(false, center.accountHasKey)
        assertEquals(ApprovalCenter.Status.NoAccountKey, center.status.value)
        assertNull(center.sign(tap))
    }
}
