package chat.matron.android.journal.approvals

import chat.matron.android.journal.JournalApi
import chat.matron.android.journal.JournalApiError
import chat.matron.android.journal.objectOrNull
import chat.matron.android.journal.parseJsonObjectOrNull
import chat.matron.android.journal.stringOrNull
import java.time.Instant
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/// The approval-key routes: the requests sent and how refusals come back.
class ApprovalKeysApiTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun api() = JournalApi(server.url("/").toString(), token = "t")

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private val approval = SignedApproval("{\"v\":1}", "sig")

    @Test
    fun readsTheKeysAndRequests() = runBlocking {
        server.enqueue(
            json(
                200,
                """{"enabled":true,"journal":"journal.example","keys":[{"key_id":"${"a".repeat(64)}","public_key":"pk",
                |"alg":"ES256","name":"Pixel","device_id":7,"enrolled_via":"device","created_at":1000,"revoked_at":null}],
                |"requests":[{"id":"kr_1","key_id":"${"b".repeat(64)}","name":"Tablet","created_at":2000}]}""".trimMargin(),
            ),
        )
        val state = api().approvalKeys()
        assertEquals(true, state.enabled)
        assertEquals("journal.example", state.journal)
        val key = state.keys.single()
        assertEquals(7L, key.deviceID)
        assertEquals(ApprovalKeyDTO.EnrolledVia.DEVICE, key.enrolledVia)
        assertEquals(Instant.ofEpochMilli(1000), key.createdAt)
        assertTrue(key.isLive)
        assertEquals("bbbbbbbb", state.requests.single().fingerprint)
        assertTrue(state.hasActiveKey)
    }

    @Test
    fun readsKindsPasskeysDevicesAndAttachRequests() = runBlocking {
        val app = "a".repeat(64)
        val passkey = "e".repeat(64)
        val device = """{"id":21,"name":"Chrome","platform":"web","signed_in_at":1790000000000}"""
        server.enqueue(
            json(
                200,
                """{"enabled":true,"journal":"journal.example","kinds":["enclave","passkey"],"keys":[
                |{"key_id":"$app","public_key":"pk","name":"Pixel","device_id":7,"kind":"enclave","created_at":1000,
                | "revoked_at":null,"revokes_passkeys":["$passkey"]},
                |{"key_id":"$passkey","public_key":"x","name":"Work laptop","device_id":21,"kind":"passkey",
                | "rp_id":"chat.example","origin":"https://chat.example","synced":true,"backed_up":false,
                | "suspended_at":1790000100000,"created_at":1000,"revoked_at":null}],
                |"requests":[
                |{"id":"kr_1","key_id":"${"c".repeat(64)}","name":"Home","created_at":1,"kind":"passkey","device":$device,
                | "rp_id":"chat.example","origin":"https://chat.example","synced":false,
                | "subject":{"op":"enrol_key","key_id":"${"c".repeat(64)}"}},
                |{"id":"kr_2","key_id":"${"d".repeat(64)}","name":"Odd","created_at":1,"kind":"enclave","device":$device,
                | "subject":{"op":"enrol_key","n":1}},
                |{"id":"kr_3","key_id":"${"f".repeat(64)}","name":"Gone","created_at":1,"kind":"passkey",
                | "device":{"id":null,"name":null,"platform":null,"signed_in_at":null}}],
                |"attach_requests":[
                |{"id":"ar_1","key_id":"$passkey","name":"Work laptop","origin":"https://chat.example","created_at":2,
                | "device":$device,"subject":{"op":"attach_key","key_id":"$passkey","device":"21"}},
                |{"id":"ar_2","key_id":"$passkey","name":"Work laptop","created_at":2,
                | "device":{"id":null,"name":null,"platform":null,"signed_in_at":null},"subject":{}}]}""".trimMargin(),
            ),
        )
        val state = api().approvalKeys()
        assertEquals(listOf(ApprovalKeyKind.ENCLAVE, ApprovalKeyKind.PASSKEY), state.kinds)
        assertEquals(ApprovalKeyKind.ENCLAVE, state.keys[0].kind)
        assertEquals(listOf(passkey), state.keys[0].revokesPasskeys)
        val pk = state.keys[1]
        assertTrue(pk.isPasskey)
        assertEquals("https://chat.example", pk.origin)
        assertEquals("chat.example", pk.rpID)
        assertTrue(pk.synced)
        assertTrue(pk.isSuspended)
        assertTrue("the app key counts", state.hasActiveKey)
        val request = state.requests[0]
        assertTrue(request.isPasskey)
        assertEquals(ApprovalKeyDevice(21, "Chrome", "web", Instant.ofEpochMilli(1_790_000_000_000)), request.device)
        assertEquals("Web browser", request.device?.platformName)
        assertEquals("enrol_key", request.subject?.get("op"))
        assertEquals(false, request.synced)
        assertEquals("a subject that is not all strings is no subject", null, state.requests[1].subject)
        assertEquals("a device the journal no longer has is none", null, state.requests[2].device)
        assertEquals("storage the journal did not state is unknown", null, state.requests[2].synced)
        // A move to no known device is not offered.
        val attach = state.attachRequests.single()
        assertEquals(21L, attach.device.id)
        assertEquals(mapOf("op" to "attach_key", "key_id" to passkey, "device" to "21"), attach.subject)
    }

    @Test
    fun aJournalFromBeforeKindsIsAllAppKeys() = runBlocking {
        server.enqueue(
            json(
                200,
                """{"enabled":true,"journal":"journal.example","keys":[{"key_id":"aa","name":"Pixel","device_id":3,"created_at":1}],
                |"requests":[{"id":"kr_1","key_id":"bb","name":"Tablet","created_at":1}]}""".trimMargin(),
            ),
        )
        val state = api().approvalKeys()
        assertEquals(ApprovalKeyKind.ENCLAVE, state.keys[0].kind)
        assertEquals(ApprovalKeyKind.ENCLAVE, state.requests[0].kind)
        assertEquals(null, state.requests[0].device)
        assertEquals(null, state.requests[0].subject)
        assertEquals(listOf(ApprovalKeyKind.ENCLAVE), state.kinds)
        assertTrue(state.attachRequests.isEmpty())
        assertTrue(state.hasActiveKey)
    }

    @Test
    fun aPasskeyAloneIsNoActiveKey() {
        val state = ApprovalKeysState(
            true, "j",
            listOf(
                ApprovalKeyDTO("aa", name = "gone", deviceID = null, revokedAt = Instant.EPOCH),
                ApprovalKeyDTO("bb", name = "laptop", deviceID = 21, kind = ApprovalKeyKind.PASSKEY),
                // A kind a later journal adds is a lower kind too.
                ApprovalKeyDTO("cc", name = "later", deviceID = 22, kind = ApprovalKeyKind("later")),
            ),
        )
        assertEquals(false, state.hasActiveKey)
    }

    @Test
    fun approvingAMoveAndConfirmingPostTheApproval() = runBlocking {
        server.enqueue(json(200, """{"key":{"key_id":"ef","name":"laptop","device_id":21,"kind":"passkey","created_at":1}}"""))
        api().approveAttachRequest("ar_1", approval)
        var sent = server.takeRequest()
        assertEquals("/approval-keys/attach-requests/ar_1/approve", sent.path)
        assertEquals("POST", sent.method)
        assertEquals(
            "sig",
            parseJsonObjectOrNull(sent.body.readUtf8())!!.objectOrNull("approval")!!.stringOrNull("signature"),
        )
        server.enqueue(json(200, """{"key":{"key_id":"ef","name":"laptop","device_id":21,"kind":"passkey","created_at":1}}"""))
        api().confirmApprovalKey("ef", approval)
        sent = server.takeRequest()
        assertEquals("/approval-keys/ef/confirm", sent.path)
        assertEquals(
            "{\"v\":1}",
            parseJsonObjectOrNull(sent.body.readUtf8())!!.objectOrNull("approval")!!.stringOrNull("statement"),
        )
        // A refusal comes back as one, never as done.
        server.enqueue(json(404, """{"error":"not_found"}"""))
        try {
            api().approveAttachRequest("ar_gone", approval)
            fail("expected a throw")
        } catch (e: JournalApiError.NotFound) {
            // expected
        }
    }

    @Test
    fun aMalformedKeyListIsNeverReadAsNoKeys() = runBlocking {
        for (body in listOf("""{"enabled":true,"journal":"j"}""", """{"enabled":true,"keys":[{"name":"no id"}]}""")) {
            server.enqueue(json(200, body))
            try {
                api().approvalKeys()
                fail("expected a throw for $body")
            } catch (e: JournalApiError.Transport) {
                // expected
            }
        }
        server.enqueue(json(200, """{"enabled":true,"journal":"j","keys":[]}"""))
        assertEquals(false, api().approvalKeys().hasActiveKey)
    }

    @Test
    fun nonceIsAPost() = runBlocking {
        server.enqueue(json(200, """{"nonce":"n1","expires_at":5000}"""))
        assertEquals(ApprovalNonce("n1", Instant.ofEpochMilli(5000)), api().approvalNonce())
        val req = server.takeRequest()
        assertEquals("/approvals/nonce", req.path)
        assertEquals("POST", req.method)
    }

    @Test
    fun enrolSendsTheKeyNamePasswordAndCode() = runBlocking {
        server.enqueue(json(200, """{"key":{"key_id":"${"a".repeat(64)}","name":"Pixel","device_id":7}}"""))
        api().enrolApprovalKey("pk", "Pixel", "secret", "123456")
        val body = parseJsonObjectOrNull(server.takeRequest().body.readUtf8())!!
        assertEquals(listOf("pk", "Pixel", "secret", "123456"), listOf("public_key", "name", "password", "code").map { body.stringOrNull(it) })
    }

    @Test
    fun signedRoutesCarryTheApprovalAsTwoStrings() = runBlocking {
        server.enqueue(json(200, """{"key":{"key_id":"${"a".repeat(64)}","name":"Pixel","device_id":7}}"""))
        api().attachApprovalKey(approval)
        val req = server.takeRequest()
        assertEquals("/approval-keys/attach", req.path)
        val sent = parseJsonObjectOrNull(req.body.readUtf8())!!.objectOrNull("approval")!!
        assertEquals("{\"v\":1}", sent.stringOrNull("statement"))
        assertEquals("sig", sent.stringOrNull("signature"))
        assertEquals(2, sent.size)

        server.enqueue(json(200, """{"ok":true}"""))
        api().revokeApprovalKey("c".repeat(64), approval)
        assertEquals("/approval-keys/${"c".repeat(64)}/revoke", server.takeRequest().path)

        server.enqueue(json(200, """{"key":{"key_id":"${"d".repeat(64)}","name":"Tablet","device_id":9}}"""))
        api().approveApprovalKeyRequest("kr_1", approval)
        assertEquals("/approval-keys/requests/kr_1/approve", server.takeRequest().path)
    }

    private suspend fun refusal(code: Int, body: String): Throwable {
        server.enqueue(json(code, body))
        try {
            api().enrolApprovalKey("pk", "Pixel", "secret", "123456")
            fail("expected a throw")
        } catch (e: Throwable) {
            return e
        }
        throw AssertionError()
    }

    @Test
    fun keyRouteRefusalsAreNamed() = runBlocking {
        assertEquals(ApprovalKeyError.BadPassword, refusal(401, """{"error":"bad_password"}"""))
        assertEquals(ApprovalKeyError.BadCode, refusal(403, """{"error":"bad_code"}"""))
        assertEquals(ApprovalKeyError.KeyExists, refusal(409, """{"error":"key_exists"}"""))
        assertEquals(ApprovalKeyError.Disabled, refusal(409, """{"error":"approval_keys_disabled"}"""))
        assertEquals(ApprovalKeyError.TwoFactorRequired, refusal(409, """{"error":"two_factor_required"}"""))
        assertEquals(ApprovalKeyError.TotpRequired, refusal(400, """{"error":"totp_required"}"""))
        assertEquals(
            ApprovalKeyError.EnrolmentLocked(Instant.ofEpochMilli(9000)),
            refusal(429, """{"error":"enrolment_locked","retry_at":9000}"""),
        )
        assertEquals(JournalApiError.ApprovalInvalid("signature"), refusal(400, """{"error":"approval_invalid","reason":"signature"}"""))
        assertEquals(JournalApiError.ApprovalRequired, refusal(403, """{"error":"approval_required"}"""))
        assertEquals(JournalApiError.Unauthenticated, refusal(401, """{"error":"unauthenticated"}"""))
    }
}
