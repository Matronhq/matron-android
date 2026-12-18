package chat.matron.android.push

import chat.matron.android.journal.ItemCommentResult
import chat.matron.android.journal.ItemDetail
import chat.matron.android.journal.JournalApiError
import chat.matron.android.models.ItemAuthor
import chat.matron.android.models.ItemKind
import chat.matron.android.models.ItemState
import chat.matron.android.models.TrackerComment
import chat.matron.android.models.TrackerItem
import chat.matron.android.models.TrackerLink
import chat.matron.android.models.TrackerAttachment
import chat.matron.android.push.NotificationAnswerCheck.Verdict
import chat.matron.android.viewmodels.FakeItemsApi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/// Mirrors matron-apple's `NotificationAnswerCheckTests`.
class NotificationAnswerCheckTest {
    private fun item(
        actions: List<String> = listOf("Ship", "Wait"), state: ItemState = ItemState.OPEN, chosen: String? = null,
        stepUp: Boolean = false, multiSelect: Boolean = false, consentKind: String? = null,
        links: List<TrackerLink> = emptyList(),
    ) = TrackerItem(
        id = "it_1", num = 7, kind = ItemKind.QUESTION, state = state, title = "Ship it?", links = links,
        originConvoID = "c-1", actions = actions, chosenAction = chosen, stepUp = stepUp,
        consentKind = consentKind, multiSelect = multiSelect,
    )

    private fun comment(
        id: String, actions: List<String>, chosen: String? = null, stepUp: Boolean = false, multiSelect: Boolean = false,
    ) = TrackerComment(
        id = id, itemID = "it_1", author = ItemAuthor.AGENT, body = "Which one?", actions = actions,
        chosenAction = chosen, stepUp = stepUp, multiSelect = multiSelect,
    )

    private fun verdict(label: String, item: TrackerItem, replyTo: String? = null, comments: List<TrackerComment> = emptyList()) =
        NotificationAnswerCheck.verdict(label, replyTo, item, comments)

    @Test
    fun anOrdinaryQuestion_isAnswered() {
        assertEquals(Verdict.SEND, verdict("Wait", item()))
    }

    @Test
    fun aButtonTheItemNoLongerOffers_isNotSent() {
        assertEquals(Verdict.STALE, verdict("Wait", item(chosen = "Ship")))
        assertEquals(Verdict.STALE, verdict("Later", item()))
        assertEquals(Verdict.STALE, verdict("Wait", item(state = ItemState.CLOSED)))
    }

    @Test
    fun consentAsks_openInTheApp() {
        assertEquals(Verdict.OPEN_IN_APP, verdict("Approve", item(actions = listOf("Approve", "Deny"), consentKind = "spawn")))
        val mirror = item(
            actions = listOf("Accept", "Decline"),
            links = listOf(TrackerLink(url = "matron://consent/contact/ct_1")),
        )
        assertEquals(Verdict.OPEN_IN_APP, verdict("Accept", mirror))
    }

    @Test
    fun signedAndMultiSelectQuestions_openInTheApp() {
        assertEquals(Verdict.OPEN_IN_APP, verdict("Ship", item(stepUp = true)))
        assertEquals(Verdict.OPEN_IN_APP, verdict("Ship", item(multiSelect = true)))
    }

    @Test
    fun aFollowUpQuestion_isJudgedByItsOwnButtons() {
        val bare = item(actions = emptyList())
        val asked = comment("ic_2", listOf("A", "B"))
        assertEquals(Verdict.SEND, verdict("B", bare, "ic_2", listOf(asked)))
        assertEquals(Verdict.STALE, verdict("C", bare, "ic_2", listOf(asked)))
        assertEquals(Verdict.STALE, verdict("B", bare, "ic_9", listOf(asked)))
        val signed = comment("ic_3", listOf("Yes"), stepUp = true)
        assertEquals(Verdict.OPEN_IN_APP, verdict("Yes", bare, "ic_3", listOf(signed)))
        val many = comment("ic_4", listOf("A", "B"), multiSelect = true)
        assertEquals(Verdict.OPEN_IN_APP, verdict("A", bare, "ic_4", listOf(many)))
        val answered = comment("ic_5", listOf("A", "B"), chosen = "A")
        assertEquals(Verdict.STALE, verdict("B", bare, "ic_5", listOf(answered)))
    }

    /// The item as the journal has it now, and every answer sent.
    private class Journal(var detail: ItemDetail?, val failSend: Boolean = false) : FakeItemsApi() {
        val sent = mutableListOf<Pair<String?, String?>>()
        override suspend fun item(id: String): ItemDetail = detail ?: throw JournalApiError.Transport("offline")
        override suspend fun commentItem(
            id: String, body: String, attachments: List<TrackerAttachment>, idempotencyKey: String?, action: String?,
            replyTo: String?, replaces: String?, selected: List<String>?,
        ): ItemCommentResult {
            sent += action to replyTo
            if (failSend) throw JournalApiError.Transport("lost")
            return ItemCommentResult(detail!!.item, TrackerComment(id = "ic_new", itemID = id, author = ItemAuthor.USER, body = body))
        }
    }

    private fun tap(label: String, replyTo: String? = null) = PushNotificationActions.Answer("it_1", label, replyTo)

    @Test
    fun aTapOnAnOrdinaryQuestion_isSentAfterTheRead() = runBlocking {
        val journal = Journal(ItemDetail(item(), emptyList()))
        assertEquals(NotificationAnswerOutcome.SENT, NotificationAnswerCheck.answer(tap("Ship"), journal))
        assertEquals(listOf<Pair<String?, String?>>("Ship" to null), journal.sent)
    }

    @Test
    fun aTapOnAConsentCard_isNotSent() = runBlocking {
        val journal = Journal(ItemDetail(item(actions = listOf("Approve", "Deny"), consentKind = "spawn"), emptyList()))
        assertEquals(NotificationAnswerOutcome.OPEN_IN_APP, NotificationAnswerCheck.answer(tap("Approve"), journal))
        assertTrue(journal.sent.isEmpty())
    }

    @Test
    fun aTapOnAnAnsweredOrSignedQuestion_isNotSent() = runBlocking {
        for (current in listOf(item(chosen = "Ship"), item(stepUp = true), item(state = ItemState.CLOSED))) {
            val journal = Journal(ItemDetail(current, emptyList()))
            assertEquals(NotificationAnswerOutcome.OPEN_IN_APP, NotificationAnswerCheck.answer(tap("Wait"), journal))
            assertTrue(journal.sent.isEmpty())
        }
    }

    @Test
    fun anItemThatCannotBeRead_isNotAnswered() = runBlocking {
        val journal = Journal(null)
        assertEquals(NotificationAnswerOutcome.OPEN_IN_APP, NotificationAnswerCheck.answer(tap("Ship"), journal))
        assertTrue(journal.sent.isEmpty())
    }

    @Test
    fun aSendThatFails_isUnconfirmed() = runBlocking {
        val journal = Journal(ItemDetail(item(), emptyList()), failSend = true)
        assertEquals(NotificationAnswerOutcome.UNCONFIRMED, NotificationAnswerCheck.answer(tap("Ship"), journal))
    }
}
