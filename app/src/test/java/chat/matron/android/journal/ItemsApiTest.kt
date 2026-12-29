package chat.matron.android.journal

import chat.matron.android.models.ItemAwaiting
import chat.matron.android.models.ItemKind
import chat.matron.android.models.ItemResolution
import chat.matron.android.models.TrackerAttachment
import chat.matron.android.models.TrackerItemTest
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/// `JournalApi`'s `/items` routes against a MockWebServer — the route half of
/// matron-apple's `ItemsAPITests` (the Swift suite stubs `URLProtocol`).
class ItemsApiTest {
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

    private fun api(): JournalApi = JournalApi(server.url("/").toString(), token = "t")

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private val itemJSON = TrackerItemTest.ITEM_JSON
    private val commentJSON = """{"id":"ic_2","item_id":"it_1","user_id":1,"author":"user","device_id":9,"kind":"comment",
        "body":"hi","attachments":[],"meta":null,"idem_key":null,"created_at":1700000002000}"""

    @Test
    fun listItemsBuildsQueryAndDecodesPage() = runBlocking {
        server.enqueue(json(200, """{"items":[$itemJSON],"next_cursor":"abc"}"""))
        val page = api().listItems(
            ItemsListQuery(convoID = "c1", awaiting = ItemAwaiting.USER, since = Instant.ofEpochMilli(1_700_000_000_000)),
        )
        assertEquals(12, page.items.first().num); assertEquals("abc", page.nextCursor)
        val request = server.takeRequest()
        assertEquals("/items", request.requestUrl!!.encodedPath)
        val url = request.requestUrl!!
        assertEquals("c1", url.queryParameter("convo"))
        assertEquals("user", url.queryParameter("awaiting"))
        assertEquals("1700000000000", url.queryParameter("since"))
        assertEquals("rank", url.queryParameter("sort"))
        assertEquals("100", url.queryParameter("limit"))
        assertNull("state is omitted when unset — the journal has no state=any", url.queryParameter("state"))
        assertEquals("Bearer t", request.getHeader("Authorization"))
    }

    @Test
    fun createItemAccepts201AndSendsIdempotencyKey() = runBlocking {
        server.enqueue(json(201, """{"item":$itemJSON}"""))
        val item = api().createItem(NewItem(kind = ItemKind.TASK, title = "T", body = "b", convoID = "c1"), idempotencyKey = "k1")
        assertEquals("it_1", item.id)
        val request = server.takeRequest()
        assertEquals("POST", request.method); assertEquals("k1", request.getHeader("Idempotency-Key"))
        val sent = parseJsonObjectOrNull(request.body.readUtf8())!!
        assertEquals("task", sent.stringOrNull("kind")); assertEquals("c1", sent.stringOrNull("convo_id"))
        assertNull("awaiting is omitted unless explicitly set", sent["awaiting"])
    }

    @Test
    fun createItemReplayAnswers200() = runBlocking {
        server.enqueue(json(200, """{"item":$itemJSON}"""))
        assertEquals("it_1", api().createItem(NewItem(kind = ItemKind.TASK, title = "T", convoID = "c1"), "k1").id)
    }

    @Test
    fun commentItemSendsATapsActionAndReplyToOnlyWhenGiven() = runBlocking {
        server.enqueue(json(201, """{"item":$itemJSON,"comment":$commentJSON}"""))
        api().commentItem("it_1", "Merge", emptyList(), idempotencyKey = "k3", action = "Merge", replyTo = "ic_q")
        val tap = parseJsonObjectOrNull(server.takeRequest().body.readUtf8())!!
        assertEquals("Merge", tap.stringOrNull("action")); assertEquals("ic_q", tap.stringOrNull("reply_to"))
        assertEquals("Merge", tap.stringOrNull("body"))
        server.enqueue(json(201, """{"item":$itemJSON,"comment":$commentJSON}"""))
        api().commentItem("it_1", "hi", emptyList(), idempotencyKey = "k4")
        val typed = parseJsonObjectOrNull(server.takeRequest().body.readUtf8())!!
        assertNull(typed["action"]); assertNull(typed["reply_to"]); assertNull(typed["replaces"])
    }

    @Test
    fun commentItemSendsAMultiSelectAnswerAsSelectedAndNeverWithAction() = runBlocking {
        server.enqueue(json(201, """{"item":$itemJSON,"comment":$commentJSON}"""))
        api().commentItem(
            "it_1", "Docs, Search", emptyList(), idempotencyKey = "k7", action = "Docs", replyTo = "ic_q",
            selected = listOf("Docs", "Search"),
        )
        val request = server.takeRequest()
        assertEquals("k7", request.getHeader("Idempotency-Key"))
        val answer = parseJsonObjectOrNull(request.body.readUtf8())!!
        assertEquals(listOf("Docs", "Search"), answer.arrayOrNull("selected")?.map { (it as JsonPrimitive).content })
        assertNull("selected and action never go together", answer["action"])
        assertEquals("ic_q", answer.stringOrNull("reply_to"))
        // An item's own question: no reply_to.
        server.enqueue(json(201, """{"item":$itemJSON,"comment":$commentJSON}"""))
        api().commentItem("it_1", "Docs", emptyList(), idempotencyKey = "k8", selected = listOf("Docs"))
        val own = parseJsonObjectOrNull(server.takeRequest().body.readUtf8())!!
        assertEquals(1, own.arrayOrNull("selected")?.size); assertNull(own["reply_to"])
        // A one-tap tap sends no `selected` key, as before; nor does an empty list.
        server.enqueue(json(201, """{"item":$itemJSON,"comment":$commentJSON}"""))
        api().commentItem("it_1", "Merge", emptyList(), idempotencyKey = "k9", action = "Merge", selected = emptyList())
        val tap = parseJsonObjectOrNull(server.takeRequest().body.readUtf8())!!
        assertNull(tap["selected"]); assertEquals("Merge", tap.stringOrNull("action"))
    }

    /// The journal answers a consent tap with the item and no comment.
    @Test
    fun aTapSentNowTakesAnAnswerWithNoComment() = runBlocking {
        server.enqueue(json(200, """{"item":$itemJSON}"""))
        val result = api().tapItemNow("it_1", "Approve", "k6")
        assertEquals("it_1", result.item.id)
        assertNull(result.comment)
        val request = server.takeRequest()
        assertEquals("k6", request.getHeader("Idempotency-Key"))
        val tap = parseJsonObjectOrNull(request.body.readUtf8())!!
        assertEquals("Approve", tap.stringOrNull("action")); assertEquals("Approve", tap.stringOrNull("body"))
        assertNull(tap["reply_to"]); assertNull(tap["approval"])
    }

    @Test
    fun commentItemSendsTheReplyAnEditReplaces() = runBlocking {
        server.enqueue(json(201, """{"item":$itemJSON,"comment":$commentJSON}"""))
        api().commentItem("it_1", "Use the green one", emptyList(), idempotencyKey = "k5", replaces = "ic_1")
        val edit = parseJsonObjectOrNull(server.takeRequest().body.readUtf8())!!
        assertEquals("ic_1", edit.stringOrNull("replaces"))
    }

    /// A refused comment hands its body's `error`, `message`, `reason` and
    /// `max` on to the outbox, each null when absent.
    @Test
    fun aRefusedCommentCarriesTheBodysCodeMessageReasonAndMax() = runBlocking {
        server.enqueue(json(400, """{"error":"too_many_attachments","max":20}"""))
        server.enqueue(json(400, """{"error":"bad_request","reason":"why","message":"In words."}"""))
        try {
            api().commentItem("it_1", "hi", emptyList(), idempotencyKey = "k5")
            fail("expected a 400")
        } catch (e: JournalApiError.Http) {
            assertEquals(JournalApiError.Http(400, "too_many_attachments", code = "too_many_attachments", max = 20), e)
            assertNull(e.bodyMessage); assertNull(e.reason)
        }
        try {
            api().commentItem("it_1", "hi", emptyList(), idempotencyKey = "k6")
            fail("expected a 400")
        } catch (e: JournalApiError.Http) {
            assertEquals(JournalApiError.Http(400, "In words.", code = "bad_request", bodyMessage = "In words.", reason = "why"), e)
        }
    }

    @Test
    fun commentItemAccepts201DecodesItemAndCommentAndStripsTranscript() = runBlocking {
        server.enqueue(json(201, """{"item":$itemJSON,"comment":$commentJSON}"""))
        val attachment = TrackerAttachment("b1", "audio/m4a", "note.m4a", 42, transcript = "secret transcript")
        val r = api().commentItem("it_1", "hi", listOf(attachment), idempotencyKey = "k2")
        assertEquals("hi", r.comment.body); assertEquals("it_1", r.item.id)
        val request = server.takeRequest()
        assertTrue(request.path!!.endsWith("/items/it_1/comments"))
        assertEquals("POST", request.method); assertEquals("k2", request.getHeader("Idempotency-Key"))
        val sent = parseJsonObjectOrNull(request.body.readUtf8())!!
        val sentAttachment = sent.arrayOrNull("attachments")!!.objects().first()
        assertNull(sentAttachment["transcript"])
        assertEquals("b1", sentAttachment.stringOrNull("blob_ref")); assertEquals("audio/m4a", sentAttachment.stringOrNull("mime"))
        assertEquals("note.m4a", sentAttachment.stringOrNull("name")); assertEquals(42L, sentAttachment.longOrNull("size"))
    }

    @Test
    fun aConsentTapOnAnAnsweredRequestKeepsTheJournalsWords() = runBlocking {
        server.enqueue(json(409, """{"error":"conflict","reason":"already_answered","message":"Already answered: this request was approved."}"""))
        try {
            api().commentItem("it_1", "Approve", emptyList(), idempotencyKey = "k9", action = "Approve"); fail("expected throw")
        } catch (e: JournalApiError) {
            val http = e as JournalApiError.Http
            assertEquals(409, http.status)
            assertEquals("already_answered", http.reason)
            assertEquals("Already answered: this request was approved.", ItemsSync.rejectionReason(e))
        }
    }

    @Test
    fun closeMapsConflict() = runBlocking {
        server.enqueue(json(409, """{"error":"conflict"}"""))
        try {
            api().closeItem("it_1", ItemResolution.DONE, null); fail("expected throw")
        } catch (e: JournalApiError) {
            assertEquals(JournalApiError.Conflict, e)
        }
        val sent = parseJsonObjectOrNull(server.takeRequest().body.readUtf8())!!
        assertEquals("done", sent.stringOrNull("resolution"))
        assertNull("no comment key when none given", sent["comment"])
    }

    @Test
    fun listItemsMapsNotFoundForAJournalWithoutTheRoutes() = runBlocking {
        server.enqueue(json(404, """{"error":"not_found"}"""))
        try {
            api().listItems(ItemsListQuery()); fail("expected throw")
        } catch (e: JournalApiError) {
            assertEquals(JournalApiError.NotFound, e)
        }
    }

    @Test
    fun itemDetailDecodesCommentsAndEncodesNumberLookups() = runBlocking {
        server.enqueue(json(200, """{"item":$itemJSON,"comments":[$commentJSON]}"""))
        val r = api().item("#12")
        assertEquals("hi", r.comments.first().body)
        assertTrue(server.takeRequest().path!!.endsWith("/items/%2312"))
    }

    @Test
    fun rankAndReopenSendTheirBodies() = runBlocking {
        server.enqueue(json(200, """{"item":$itemJSON}"""))
        api().rankItem("it_1", ItemRankChange(after = "a", before = "b"))
        var request = server.takeRequest()
        assertTrue(request.path!!.endsWith("/items/it_1/rank"))
        var sent = parseJsonObjectOrNull(request.body.readUtf8())!!
        assertEquals("a", sent.stringOrNull("after")); assertEquals("b", sent.stringOrNull("before")); assertNull(sent["position"])

        server.enqueue(json(200, """{"item":$itemJSON}"""))
        api().reopenItem("it_1", comment = "back")
        request = server.takeRequest()
        assertTrue(request.path!!.endsWith("/items/it_1/reopen"))
        sent = parseJsonObjectOrNull(request.body.readUtf8())!!
        assertEquals("back", sent.stringOrNull("comment"))
    }

    @Test
    fun malformedItemResponseIsATransportError() = runBlocking {
        server.enqueue(json(200, """{"item":{"id":"it_1"}}"""))
        try {
            api().reopenItem("it_1", null); fail("expected throw")
        } catch (e: JournalApiError) {
            assertTrue(e is JournalApiError.Transport)
        }
    }

    @Test
    fun everyRequestAsksForTheNoticeKind() = runBlocking {
        server.enqueue(json(200, """{"items":[],"next_cursor":null}"""))
        server.enqueue(json(200, """{"item":$itemJSON,"comments":[]}"""))
        api().listItems(ItemsListQuery())
        api().item("it_1")
        repeat(2) {
            val request = server.takeRequest()
            assertEquals("notice", request.getHeader("X-Matron-Item-Kinds"))
            assertEquals("attachments", request.getHeader("X-Matron-Item-Inline"))
        }
    }

    @Test
    fun seenTapPostsTheActionWithoutReplyTo() = runBlocking {
        val closedNotice = itemJSON.replace("\"kind\":\"question\"", "\"kind\":\"notice\"")
            .replace("\"state\":\"open\",\"resolution\":null", "\"state\":\"closed\",\"resolution\":\"done\"")
        server.enqueue(json(201, """{"item":$closedNotice,"comment":$commentJSON}"""))
        val result = api().commentItem("it_1", "Seen", emptyList(), idempotencyKey = "k9", action = "Seen", replyTo = null)
        assertEquals(ItemKind.NOTICE, result.item.kind)
        assertEquals("the journal closes the notice in the same write", ItemResolution.DONE, result.item.resolution)
        val request = server.takeRequest()
        assertEquals("/items/it_1/comments", request.requestUrl!!.encodedPath)
        val sent = parseJsonObjectOrNull(request.body.readUtf8())!!
        assertEquals("Seen", sent.stringOrNull("action")); assertEquals("Seen", sent.stringOrNull("body"))
        assertTrue("an item-level tap names no comment", "reply_to" !in sent)
    }
}
