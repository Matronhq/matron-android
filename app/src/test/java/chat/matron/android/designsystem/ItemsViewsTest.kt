package chat.matron.android.designsystem

import chat.matron.android.models.ItemAuthor
import chat.matron.android.models.ItemAwaiting
import chat.matron.android.models.ItemKind
import chat.matron.android.models.ItemResolution
import chat.matron.android.models.ItemState
import chat.matron.android.models.ItemsScope
import chat.matron.android.models.TrackerAttachment
import chat.matron.android.models.TrackerComment
import chat.matron.android.models.TrackerItem
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/// Pins the tracker views' pure UI logic (state pill, status lines, row
/// captions, list states, reorder menu, follow-tail). Apple pins the same
/// states via `ItemsListSnapshotTests` / `ItemDetailSnapshotTests` baselines;
/// this project's conventions replace snapshots with pure-function tests.
class ItemsViewsTest {
    private fun item(
        kind: ItemKind = ItemKind.TASK, state: ItemState = ItemState.OPEN, awaiting: ItemAwaiting? = ItemAwaiting.AGENT,
        resolution: ItemResolution? = null, missionNum: Int? = null,
    ) = TrackerItem(id = "it_1", num = 12, kind = kind, state = state, awaiting = awaiting, resolution = resolution, title = "Which auth?", originConvoID = "c1", missionNum = missionNum)

    @Test
    fun statusPillHasFourValues() {
        assertEquals("Needs you", itemStatusText(item(awaiting = ItemAwaiting.USER)))
        assertEquals("With the agent", itemStatusText(item(awaiting = ItemAwaiting.AGENT)))
        assertEquals("Open", itemStatusText(item(kind = ItemKind.DECISION, awaiting = null)))
        assertEquals("Closed · Done", itemStatusText(item(state = ItemState.CLOSED, awaiting = null, resolution = ItemResolution.DONE)))
        assertEquals("Closed", itemStatusText(item(state = ItemState.CLOSED, awaiting = null)))
        assertEquals("a closed item is never 'needs you'", "Closed · Answered", itemStatusText(item(state = ItemState.CLOSED, awaiting = ItemAwaiting.USER, resolution = ItemResolution.ANSWERED)))
    }

    @Test
    fun rowCaptionAndAccessibilityLabel() {
        assertEquals("Needs you", itemRowStatusCaption(item(awaiting = ItemAwaiting.USER)))
        assertEquals("With the agent", itemRowStatusCaption(item()))
        assertEquals("Reversed", itemRowStatusCaption(item(state = ItemState.CLOSED, awaiting = null, resolution = ItemResolution.REVERSED)))
        assertNull(itemRowStatusCaption(item(kind = ItemKind.DECISION, awaiting = null)))
        assertEquals("Task 12, Which auth?", itemRowAccessibilityLabel(item()))
        assertEquals("Task 12, Which auth?, Answered, 2 hr ago", itemRowAccessibilityLabel(item(), "Answered · 2 hr ago"))
        assertEquals("Question 12, Which auth?, needs you, mission #61", itemRowAccessibilityLabel(item(kind = ItemKind.QUESTION, awaiting = ItemAwaiting.USER, missionNum = 61)))
        assertEquals("#61", itemMissionChipText(item(missionNum = 61)))
        assertNull(itemMissionChipText(item()))
    }

    /// apple #227: a wordless voice note reads "Transcribing…" while the
    /// journal's job runs, and "Couldn't transcribe — tap to listen" once it
    /// failed; words, when present, win over either state.
    @Test
    fun voiceNoteCaptionShowsTheTranscriptionState() {
        val note = TrackerAttachment(blobRef = "b", mime = "audio/m4a", name = "v.m4a", size = 1)
        assertEquals("Transcribing…" to true, itemVoiceNoteCaption(note))
        assertEquals("Transcribing…" to true, itemVoiceNoteCaption(note.copy(transcriptStatus = "pending")))
        assertEquals("Couldn’t transcribe — tap to listen" to true, itemVoiceNoteCaption(note.copy(transcriptStatus = "failed")))
        assertEquals("use option A" to false, itemVoiceNoteCaption(note.copy(transcript = "use option A", transcriptStatus = "failed")))
    }

    @Test
    fun glyphLabels() {
        assertEquals(listOf("Task", "Question", "Decision"), listOf(ItemKind.TASK, ItemKind.QUESTION, ItemKind.DECISION).map(ItemGlyph::label))
        assertEquals(listOf("Done", "Answered", "Decided", "Reversed", "Cancelled"), ItemResolution.entries.map(ItemGlyph::label))
    }

    @Test
    fun closedCaptionNamesTheResolutionAndWhen() {
        val now = Instant.parse("2026-09-21T12:00:00Z")
        val closedAt = now.minusSeconds(2 * 3600)
        val question = TrackerItem(
            id = "q", num = 1, kind = ItemKind.QUESTION, state = ItemState.CLOSED, resolution = ItemResolution.ANSWERED,
            title = "Ship?", originConvoID = "c1", updatedAt = now.minusSeconds(60), closedAt = closedAt,
        )
        assertEquals("Answered · 2 hr ago", ItemGlyph.closedCaption(question, now = now))
        assertEquals("the given time wins over the close time", "Answered · 5 min ago", ItemGlyph.closedCaption(question, at = now.minusSeconds(300), now = now))
        assertEquals("no close time: the last update", "Answered · 1 min ago", ItemGlyph.closedCaption(question.copy(closedAt = null), now = now))
        assertEquals("Cancelled · 2 hr ago", ItemGlyph.closedCaption(question.copy(resolution = ItemResolution.CANCELLED), now = now))
        assertEquals("no resolution still reads as closed", "Closed · 2 hr ago", ItemGlyph.closedCaption(question.copy(resolution = null), now = now))
        assertNull("an open item has no closed caption", ItemGlyph.closedCaption(question.copy(state = ItemState.OPEN), now = now))
        assertEquals(
            "3 Sep 2026 after a week", "Decided · 3 Sep 2026",
            ItemGlyph.closedCaption(
                question.copy(kind = ItemKind.DECISION, resolution = ItemResolution.DECIDED, closedAt = now.minusSeconds(18 * 86_400)),
                now = now, zone = ZoneOffset.UTC, locale = Locale.US,
            ),
        )

        // A notice the user closed with its own button was read, not done.
        val notice = question.copy(kind = ItemKind.NOTICE, resolution = ItemResolution.DONE)
        assertEquals("Seen · 2 hr ago", ItemGlyph.closedCaption(notice.copy(chosenAction = "Seen"), now = now))
        assertEquals("the label is matched whatever its case", "Seen · 2 hr ago", ItemGlyph.closedCaption(notice.copy(chosenAction = "seen"), now = now))
        assertEquals("a notice closed any other way", "Done · 2 hr ago", ItemGlyph.closedCaption(notice, now = now))
        assertEquals("another button's tap", "Done · 2 hr ago", ItemGlyph.closedCaption(notice.copy(chosenAction = "Go"), now = now))
        assertEquals("only a notice is ever seen", "Done · 2 hr ago", ItemGlyph.closedCaption(notice.copy(kind = ItemKind.QUESTION, chosenAction = "Seen"), now = now))
    }

    @Test
    fun resolveActionsNameTheAct() {
        assertEquals(listOf("Mark done", "Mark answered", "Mark decided", "Reverse", "Dismiss"), ItemResolution.entries.map(::resolveActionLabel))
        assertFalse("an open item with nothing honest to offer hides the control", resolveControlVisible(isOpen = true, resolutions = emptyList()))
        assertTrue(resolveControlVisible(isOpen = true, resolutions = listOf(ItemResolution.CANCELLED)))
        assertTrue("a closed item offers Reopen", resolveControlVisible(isOpen = false, resolutions = emptyList()))
        assertFalse(
            "a closed item that cannot be reopened has nothing to offer",
            resolveControlVisible(isOpen = false, resolutions = emptyList(), canReopen = false),
        )
        assertTrue(
            "canReopen says nothing about closing an open item",
            resolveControlVisible(isOpen = true, resolutions = listOf(ItemResolution.CANCELLED), canReopen = false),
        )
    }

    private fun status(from: TrackerItem.StatusSnapshot?, to: TrackerItem.StatusSnapshot?, author: ItemAuthor = ItemAuthor.AGENT) =
        TrackerComment("s", "it_1", author, kind = TrackerComment.Kind.STATUS, body = "", statusFrom = from, statusTo = to)

    @Test
    fun statusLineDerivesFromSnapshots() {
        val open = TrackerItem.StatusSnapshot(ItemState.OPEN, null, ItemAwaiting.USER)
        val closed = TrackerItem.StatusSnapshot(ItemState.CLOSED, ItemResolution.ANSWERED, null)
        assertEquals("Agent closed this as answered", itemStatusLine(status(open, closed)))
        assertEquals("You closed this", itemStatusLine(status(open, TrackerItem.StatusSnapshot(ItemState.CLOSED, null, null), ItemAuthor.USER)))
        assertEquals("You reopened this", itemStatusLine(status(closed, open, ItemAuthor.USER)))
        assertEquals("an awaiting hand-back is not a reopen", "Now with the agent", itemStatusLine(status(open, TrackerItem.StatusSnapshot(ItemState.OPEN, null, ItemAwaiting.AGENT))))
        assertEquals("Needs you", itemStatusLine(status(TrackerItem.StatusSnapshot(ItemState.OPEN, null, ItemAwaiting.AGENT), open)))
        assertNull("nothing changed ⇒ no line", itemStatusLine(status(open, open)))
        assertEquals("Agent updated the item", itemStatusLine(status(null, null)))
    }

    @Test
    fun statusRowWithANoteShowsTheLineAndANoteCard() {
        val open = TrackerItem.StatusSnapshot(ItemState.OPEN, null, ItemAwaiting.USER)
        val closed = TrackerItem.StatusSnapshot(ItemState.CLOSED, ItemResolution.CANCELLED, null)
        val note = "Superseded — the steps are on #42 (matron://item/42)"
        val row = itemStatusRow(status(open, closed).copy(body = note))
        assertEquals("Agent closed this as cancelled", row.line)
        assertEquals("the note renders whole, as a card body", note, row.note)
    }

    @Test
    fun statusRowWithoutANoteShowsOnlyTheLine() {
        val open = TrackerItem.StatusSnapshot(ItemState.OPEN, null, ItemAwaiting.USER)
        val closed = TrackerItem.StatusSnapshot(ItemState.CLOSED, null, null)
        assertEquals(ItemStatusRow("You reopened this", null), itemStatusRow(status(closed, open, ItemAuthor.USER)))
        assertEquals("whitespace is not a note", ItemStatusRow("Agent closed this", null), itemStatusRow(status(open, closed).copy(body = " \n ")))
    }

    @Test
    fun commentChosenActionPrefersAQueuedTapAndIgnoresLabelsNotOffered() {
        val asking = TrackerComment("ic_q", "it_1", ItemAuthor.AGENT, body = "Merge it?", actions = listOf("Merge", "Wait"))
        assertNull(commentChosenAction(asking, emptyMap()))
        assertEquals("Wait", commentChosenAction(asking.copy(chosenAction = "Wait"), emptyMap()))
        assertEquals("a tap still in the outbox is the newer answer", "Merge", commentChosenAction(asking.copy(chosenAction = "Wait"), mapOf("ic_q" to "Merge")))
        assertNull("a tap on another comment marks nothing here", commentChosenAction(asking, mapOf("ic_other" to "Merge")))
        assertNull("a label no longer offered marks nothing", commentChosenAction(asking.copy(chosenAction = "Gone"), emptyMap()))
    }

    @Test
    fun pendingSendStatePrecedence() {
        assertEquals(SendStateGlyph.Sending, pendingCommentSendState(0, null))
        assertEquals(SendStateGlyph.Queued, pendingCommentSendState(2, null))
        assertEquals("a send that did not get through is tried again: not a failure", SendStateGlyph.Queued, pendingCommentSendState(1, "offline"))
        assertEquals("one held up behind it waits too", SendStateGlyph.Queued, pendingCommentSendState(0, "offline"))
        assertEquals("no tap is offered where nothing takes one", "Waiting to send", queuedSendLabel(canTry = false))
        assertEquals("Waiting to send. Tap to try now.", queuedSendLabel(canTry = true))
        assertEquals("Not sent: too long", refusedReplyCaption("too long"))
        assertEquals("said once", "Not sent: this was already answered.", refusedReplyCaption("Not sent: this was already answered."))
        assertEquals("Sending…", pendingItemRowCaption(false))
        assertEquals("no connection is waiting, never failed", "Waiting to send", pendingItemRowCaption(true))
        assertEquals("Do X, waiting to send", pendingItemRowLabel("Do X", true))
        assertEquals("only a refusal says failed", "Failed: Title too long.", pendingItemRowCaption(true, "Title too long."))
        assertEquals("Do X, failed: Title too long.", pendingItemRowLabel("Do X", false, "Title too long."))
        assertEquals("No messages yet." to "Say hi to Bot below.", emptyChatText("Bot", offline = false))
        assertEquals("You're offline." to "This chat hasn't been loaded on this phone yet.", emptyChatText("Bot", offline = true))
    }

    @Test
    fun relativeDateFallsBackToAnAbsoluteDateAfterAWeek() {
        val now = Instant.parse("2026-09-21T12:00:00Z")
        assertEquals("just now", itemRelativeDate(now.minusSeconds(5), now))
        assertEquals("5 min ago", itemRelativeDate(now.minusSeconds(300), now))
        assertEquals("3 hr ago", itemRelativeDate(now.minusSeconds(3 * 3600), now))
        assertEquals("1 day ago", itemRelativeDate(now.minusSeconds(86_400), now))
        assertEquals("2 days ago", itemRelativeDate(now.minusSeconds(2 * 86_400), now))
        // The month name is locale-bound (CLDR even spells it differently in
        // en-US and en-GB: "Sep" vs "Sept"), so the assertion names the locale
        // it means rather than inheriting the host's.
        assertEquals("3 Sep 2026", itemRelativeDate(now.minusSeconds(18 * 86_400), now, ZoneOffset.UTC, Locale.US))
        // And that the parameter is actually honoured, without pinning another
        // locale's exact CLDR spelling.
        assertTrue(
            itemRelativeDate(now.minusSeconds(18 * 86_400), now, ZoneOffset.UTC, Locale.FRANCE) !=
                itemRelativeDate(now.minusSeconds(18 * 86_400), now, ZoneOffset.UTC, Locale.US),
        )
    }

    @Test
    fun listStatePrecedenceAndOriginCaption() {
        val empty = ItemsListModel(emptyList(), emptyList(), emptyList(), emptyList(), emptyMap(), isSupported = true, isRefreshing = false)
        assertEquals(ItemsListState.EMPTY, itemsListState(empty))
        assertEquals("unsupported wins over empty", ItemsListState.UNSUPPORTED, itemsListState(empty.copy(isSupported = false)))
        assertEquals("a pending create is content", ItemsListState.POPULATED, itemsListState(empty.copy(pending = listOf(PendingItemRowModel("L1", ItemKind.TASK, "T", false, null)))))
        assertEquals(ItemsListState.POPULATED, itemsListState(empty.copy(tasks = listOf(item()))))
        val titles = mapOf("c1" to "dev-y · Fix the parser")
        assertNull("no origin caption in the conversation scope", itemOriginCaption(item(), ItemsScope.Convo("c1"), titles))
        assertEquals("dev-y · Fix the parser", itemOriginCaption(item(), ItemsScope.All, titles))
        assertEquals("Another chat", itemOriginCaption(item(), ItemsScope.All, emptyMap()))
    }

    @Test
    fun taskMoveOptionsRespectTheEnds() {
        assertEquals(emptyList<TaskMoveOption>(), taskMoveOptions(0, 1))
        assertEquals(listOf("Move down" to 1, "Move to bottom" to 2), taskMoveOptions(0, 3).map { it.label to it.toIndex })
        assertEquals(listOf("Move to top" to 0, "Move up" to 0, "Move down" to 2, "Move to bottom" to 2), taskMoveOptions(1, 3).map { it.label to it.toIndex })
        assertEquals(listOf("Move to top" to 0, "Move up" to 1), taskMoveOptions(2, 3).map { it.label to it.toIndex })
        assertEquals(emptyList<TaskMoveOption>(), taskMoveOptions(5, 3))
    }

    /// The indicator appearing keeps a reader at the tail there, and never
    /// moves anyone else: not a reader who scrolled up, and not an unread
    /// thread whose opening load brings the indicator with it.
    @Test
    fun theWorkingRowAppearingFollowsOnlyAReaderSettledAtTheTail() {
        assertTrue(itemThreadShouldFollowWorking(appeared = true, startsAtBottom = false, placed = true, atBottom = true, wasLoaded = true))
        assertFalse(itemThreadShouldFollowWorking(appeared = false, startsAtBottom = false, placed = true, atBottom = true, wasLoaded = true))
        assertFalse(itemThreadShouldFollowWorking(appeared = true, startsAtBottom = false, placed = false, atBottom = true, wasLoaded = true))
        assertFalse(itemThreadShouldFollowWorking(appeared = true, startsAtBottom = false, placed = true, atBottom = false, wasLoaded = true))
        assertFalse("it arrived with the opening load", itemThreadShouldFollowWorking(true, false, true, true, wasLoaded = false))
        assertTrue("a tail reader follows it through the load", itemThreadShouldFollowWorking(true, true, true, true, wasLoaded = false))
    }

    @Test
    fun followTailAndJumpToBottomRules() {
        // The opening load of an unread thread (0 → 8 with loaded 8) must not drag the reader to the end.
        assertFalse(itemThreadShouldFollowTail(loadedCount = 8, startsAtBottom = false, placed = true, atBottom = true, oldCount = 0, newCount = 8))
        // A reply landing on a loaded thread does.
        assertTrue(itemThreadShouldFollowTail(loadedCount = 8, startsAtBottom = false, placed = true, atBottom = true, oldCount = 8, newCount = 9))
        // A stale replay shrinking then regrowing below the loaded count is still the load.
        assertFalse(itemThreadShouldFollowTail(loadedCount = 8, startsAtBottom = false, placed = true, atBottom = true, oldCount = 3, newCount = 8))
        // Not at the bottom, not placed, or no growth: never.
        assertFalse(itemThreadShouldFollowTail(8, false, placed = true, atBottom = false, oldCount = 8, newCount = 9))
        assertFalse(itemThreadShouldFollowTail(8, false, placed = false, atBottom = true, oldCount = 8, newCount = 9))
        assertFalse(itemThreadShouldFollowTail(8, false, placed = true, atBottom = true, oldCount = 9, newCount = 8))
        // A reader who asked for the tail follows it through the load.
        assertTrue(itemThreadShouldFollowTail(loadedCount = null, startsAtBottom = true, placed = true, atBottom = true, oldCount = 0, newCount = 8))
        assertFalse("no loaded count yet and not a tail reader ⇒ wait", itemThreadShouldFollowTail(null, false, true, true, 0, 8))

        assertTrue(itemThreadShowsJumpToBottom(placed = true, scrollable = true, atBottom = false))
        assertFalse(itemThreadShowsJumpToBottom(placed = false, scrollable = true, atBottom = false))
        assertFalse("a thread that fits never offers a jump", itemThreadShowsJumpToBottom(placed = true, scrollable = false, atBottom = false))
        assertFalse(itemThreadShowsJumpToBottom(placed = true, scrollable = true, atBottom = true))
    }

    /// apple #200: a drag on the composer row hides the keyboard only when
    /// it is a deliberate pull-down.
    @Test
    fun dragDownDismissesTheKeyboardOnlyForADeliberatePullDown() {
        assertTrue(KeyboardDismiss.shouldDismiss(dx = 0f, dy = 24f))
        assertTrue(KeyboardDismiss.shouldDismiss(dx = 10f, dy = 60f))
        assertFalse("below the drop", KeyboardDismiss.shouldDismiss(dx = 0f, dy = 23f))
        assertFalse("an upward drag never counts", KeyboardDismiss.shouldDismiss(dx = 0f, dy = -60f))
        assertFalse("a sideways slip toward the send button never counts", KeyboardDismiss.shouldDismiss(dx = 80f, dy = 30f))
        assertFalse(KeyboardDismiss.shouldDismiss(dx = -40f, dy = 40f))
    }

    /// apple #198: attached-keyboard Enter sends, Shift+Enter newlines, an
    /// empty draft's Enter falls through.
    @Test
    fun enterSendsOnlyAPlainEnterWithSomethingToSend() {
        fun action(isEnter: Boolean, shift: Boolean, draft: String) =
            itemCommentEnterAction(isEnter = isEnter, shift = shift, isRepeat = false, isBusy = false, draft = draft)
        assertEquals(ItemCommentEnterAction.SEND, action(isEnter = true, shift = false, draft = "ok"))
        assertEquals(ItemCommentEnterAction.PASS_THROUGH, action(isEnter = true, shift = true, draft = "ok"))
        assertEquals(ItemCommentEnterAction.PASS_THROUGH, action(isEnter = true, shift = false, draft = "  \n"))
        assertEquals(ItemCommentEnterAction.PASS_THROUGH, action(isEnter = false, shift = false, draft = "ok"))
        assertEquals(
            "an empty draft with a staged tray sends",
            ItemCommentEnterAction.SEND,
            itemCommentEnterAction(isEnter = true, shift = false, isRepeat = false, isBusy = false, draft = "", hasAttachments = true),
        )
    }

    /// Bugbot on #76: the composable reads `draft`/`isBusy` from the
    /// composition and `onSubmit` only launches the post, so both stay stale
    /// until the next recomposition. An OS key-repeat of a held Enter must
    /// therefore never decide anything — it must not send a second time, and
    /// it must not fall through and type a newline into the draft the first
    /// press just cleared. Enter while a post is in flight is swallowed for
    /// the same reason, rather than falling through into the field.
    @Test
    fun heldEnterRepeatsAndBusyEntersAreSwallowedNotResent() {
        // A repeat never sends, whatever the (stale) draft says.
        assertEquals(
            ItemCommentEnterAction.SWALLOW,
            itemCommentEnterAction(isEnter = true, shift = false, isRepeat = true, isBusy = false, draft = "ok"),
        )
        // ...and never leaks a newline once the send has emptied the draft.
        assertEquals(
            ItemCommentEnterAction.SWALLOW,
            itemCommentEnterAction(isEnter = true, shift = false, isRepeat = true, isBusy = true, draft = ""),
        )
        // A first press landing while the previous post is still in flight is
        // swallowed rather than passed through to the field.
        assertEquals(
            ItemCommentEnterAction.SWALLOW,
            itemCommentEnterAction(isEnter = true, shift = false, isRepeat = false, isBusy = true, draft = "ok"),
        )
        // Shift+Enter is never a send, so holding it still inserts newlines.
        assertEquals(
            ItemCommentEnterAction.PASS_THROUGH,
            itemCommentEnterAction(isEnter = true, shift = true, isRepeat = true, isBusy = false, draft = "ok"),
        )
        // Non-Enter repeats (ordinary held letters) still reach the field.
        assertEquals(
            ItemCommentEnterAction.PASS_THROUGH,
            itemCommentEnterAction(isEnter = false, shift = false, isRepeat = true, isBusy = false, draft = "ok"),
        )
    }

    /// One send while a voice note records: the composer's send (and Enter)
    /// always goes through the recording, so it can never post the text and
    /// leave the note running. While the mic is still starting, nothing sends.
    @Test
    fun aRecordingNoteMakesTheComposerSendTheOneSend() {
        val recording = ItemCommentVoice.RECORDING
        val starting = ItemCommentVoice.STARTING
        assertEquals(ItemCommentSendRoute.WITH_VOICE_NOTE, itemCommentSendRoute("Go with option B", voice = recording))
        assertEquals(ItemCommentSendRoute.WITH_VOICE_NOTE, itemCommentSendRoute("", hasAttachments = true, voice = recording))
        assertEquals("a note alone is sendable", ItemCommentSendRoute.WITH_VOICE_NOTE, itemCommentSendRoute("", voice = recording))
        assertTrue(itemCommentCanSubmit("", voice = recording))

        assertEquals(ItemCommentSendRoute.NONE, itemCommentSendRoute("Go with option B", voice = starting))
        assertEquals(ItemCommentSendRoute.NONE, itemCommentSendRoute("", hasAttachments = true, voice = starting))
        assertFalse(itemCommentCanSubmit("Go with option B", voice = starting))

        // The stopped note is still on its way into the send: a second tap
        // must not post the draft and tray beside it.
        assertEquals(ItemCommentSendRoute.NONE, itemCommentSendRoute("Go with option B", hasAttachments = true, voice = ItemCommentVoice.SENDING))

        assertEquals(ItemCommentSendRoute.COMMENT, itemCommentSendRoute("Go with option B"))
        assertEquals(ItemCommentSendRoute.COMMENT, itemCommentSendRoute("", hasAttachments = true))
        assertEquals(ItemCommentSendRoute.NONE, itemCommentSendRoute(" \n"))
    }

    @Test
    fun enterFollowsTheOneSendWhileANoteRecordsOrStarts() {
        fun action(draft: String, voice: ItemCommentVoice, isBusy: Boolean = false, isRepeat: Boolean = false) =
            itemCommentEnterAction(isEnter = true, shift = false, isRepeat = isRepeat, isBusy = isBusy, draft = draft, voice = voice)
        assertEquals(ItemCommentEnterAction.SEND, action("ok", ItemCommentVoice.RECORDING))
        assertEquals("sends the note over an empty draft", ItemCommentEnterAction.SEND, action("", ItemCommentVoice.RECORDING))
        assertEquals("never the text alone while the mic starts", ItemCommentEnterAction.SWALLOW, action("ok", ItemCommentVoice.STARTING))
        assertEquals(ItemCommentEnterAction.SWALLOW, action("", ItemCommentVoice.STARTING))
        assertEquals(ItemCommentEnterAction.SWALLOW, action("ok", ItemCommentVoice.SENDING))
        assertEquals(ItemCommentEnterAction.SWALLOW, action("ok", ItemCommentVoice.RECORDING, isBusy = true))
        assertEquals(ItemCommentEnterAction.SWALLOW, action("ok", ItemCommentVoice.RECORDING, isRepeat = true))
        // Shift+Enter still types a newline into the draft that goes with the note.
        assertEquals(
            ItemCommentEnterAction.PASS_THROUGH,
            itemCommentEnterAction(isEnter = true, shift = true, isRepeat = false, isBusy = false, draft = "ok", voice = ItemCommentVoice.RECORDING),
        )
    }

    @Test
    fun openingPlacementReportsItselfOnlyAfterTheScrollHasRun() = runBlocking {
        // The jump-to-bottom button is gated on `placed`; flagging it before
        // the opening scroll lands makes the button flash at the top of a long
        // thread reopened at its tail.
        val log = mutableListOf<String>()
        itemThreadPlaceInitially(startsAtBottom = true, scrollToBottom = { log += "scroll" }) { log += "placed" }
        assertEquals(listOf("scroll", "placed"), log)

        // Nothing to scroll for a reader who wasn't at the bottom — placed straight away.
        val top = mutableListOf<String>()
        itemThreadPlaceInitially(startsAtBottom = false, scrollToBottom = { top += "scroll" }) { top += "placed" }
        assertEquals(listOf("placed"), top)
    }

    @Test
    fun composerAndBadgeCopy() {
        assertFalse(itemCommentCanSubmit("   \n"))
        assertTrue(itemCommentCanSubmit(" ok "))
        assertTrue("a staged tray is sendable on its own", itemCommentCanSubmit("", hasAttachments = true))
        assertFalse(itemCommentCanSubmit(" ", hasAttachments = false))
        assertEquals("99+", needsYouBadgeText(120)); assertEquals("3", needsYouBadgeText(3))
        assertEquals("1 item needs you", needsYouBadgeLabel(1)); assertEquals("4 items need you", needsYouBadgeLabel(4))
    }
}
