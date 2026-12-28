package chat.matron.android.viewmodels

import org.junit.Assert.assertEquals
import org.junit.Test

/// What an answered prompt card says while its answer is still on the phone.
class PendingAnswerSummaryTest {
    @Test
    fun anAnswerNotYetSentSaysItIsWaiting() {
        assertEquals("Approve · Waiting to send", ChatViewModel.pendingAnswerSummary("Approve", null, written = false))
        assertEquals("Waiting to send", ChatViewModel.pendingAnswerSummary(null, null, written = false))
    }

    @Test
    fun onceWrittenItReadsAsAnyAnswer() {
        assertEquals("Approve", ChatViewModel.pendingAnswerSummary("Approve", null, written = true))
    }

    @Test
    fun aRefusalIsShownAsNotSent() {
        assertEquals(
            "Not sent: sub-chat is read-only",
            ChatViewModel.pendingAnswerSummary("Approve", "sub-chat is read-only", written = true),
        )
    }
}
