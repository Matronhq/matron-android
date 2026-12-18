package chat.matron.android.viewmodels

import chat.matron.android.chat.JournalTimelineMapper
import chat.matron.android.chat.TimelineItem
import chat.matron.android.chat.VoiceNoteTranscript
import chat.matron.android.journal.JournalEvent
import java.time.Instant
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pairing of the bridge's voice-note copies with the notes they repeat. */
class VoiceNoteFoldTest {
    private val prefix = VoiceNoteTranscript.COPY_PREFIX

    private fun map(seq: Long, type: String, sender: String, ts: Long, payload: kotlinx.serialization.json.JsonObject) =
        JournalTimelineMapper.timelineItem(
            JournalEvent(seq, "room-1", Instant.ofEpochSecond(ts), sender, type, payload),
            "user:alice", "https://example.com".toHttpUrl(),
        )!!

    private fun note(seq: Long, ts: Long = seq, asFile: Boolean = false, sender: String = "user:alice") =
        map(seq, "file", sender, ts, buildJsonObject {
            put("blob_ref", "b$seq"); put("name", "voice-note.m4a"); put("content_type", "audio/mp4")
            put("size", 12_000)
            if (asFile) put("as_file", true)
        })

    private fun text(seq: Long, body: String, ts: Long = seq, sender: String = "agent:box-a") =
        map(seq, "text", sender, ts, buildJsonObject { put("body", body) })

    private fun copy(seq: Long, vararg words: String, ts: Long = seq) =
        text(seq, words.joinToString("\n\n") { "$prefix $it" }, ts)

    // --- copiedWords --------------------------------------------------------

    @Test fun aCopyHoldsOneParagraphPerNote() {
        assertEquals(listOf("hello there"), VoiceNoteTranscript.copiedWords("$prefix hello there"))
        assertEquals(
            listOf("first", "second\nline two"),
            VoiceNoteTranscript.copiedWords("$prefix first\n\n$prefix second\nline two"),
        )
    }

    @Test fun anythingElseIsNotACopy() {
        assertNull(VoiceNoteTranscript.copiedWords("hello $prefix there"))
        assertNull(VoiceNoteTranscript.copiedWords("$prefix   "))
        assertNull(VoiceNoteTranscript.copiedWords("$prefix one\n\n$prefix "))
    }

    // --- read ---------------------------------------------------------------

    @Test fun aCopyFoldsIntoTheNoteBeforeIt() {
        val fold = VoiceNoteFold.read(listOf(note(1), copy(2, "ship it")))
        assertEquals(setOf("2"), fold.hiddenCopyRows)
        assertEquals(mapOf("1" to "ship it"), fold.words)
    }

    @Test fun aBusyTurnsCopyPairsEachParagraphInSendOrder() {
        val fold = VoiceNoteFold.read(listOf(note(1), note(2), note(3), copy(4, "one", "two", "three")))
        assertEquals(mapOf("1" to "one", "2" to "two", "3" to "three"), fold.words)
        assertEquals(setOf("4"), fold.hiddenCopyRows)
    }

    @Test fun aNoteThatNeverGotACopyDoesNotTakeTheNextNotesWords() {
        // Note 1's transcription failed: no copy. Note 3's copy is note 3's.
        val fold = VoiceNoteFold.read(listOf(note(1), text(2, "Sorry, that one was silent."), note(3), copy(4, "the real words")))
        assertEquals(mapOf("3" to "the real words"), fold.words)
    }

    @Test fun eachNoteIsPairedOnce() {
        val fold = VoiceNoteFold.read(listOf(note(1), copy(2, "first"), note(3), copy(4, "second")))
        assertEquals(mapOf("1" to "first", "3" to "second"), fold.words)
        assertEquals(setOf("2", "4"), fold.hiddenCopyRows)
    }

    @Test fun aCopyWithMoreParagraphsThanWaitingNotesStaysOnItsOwn() {
        val fold = VoiceNoteFold.read(listOf(note(1), copy(2, "one", "two")))
        assertTrue(fold.hiddenCopyRows.isEmpty())
        assertTrue(fold.words.isEmpty())
    }

    @Test fun aCopyWithNoNoteLoadedStaysOnItsOwn() {
        val fold = VoiceNoteFold.read(listOf(text(1, "hi"), copy(2, "orphan")))
        assertTrue(fold.hiddenCopyRows.isEmpty())
    }

    @Test fun aNoteMoreThanADayOlderIsNotPaired() {
        val day = 24 * 60 * 60L
        val fold = VoiceNoteFold.read(listOf(note(1, ts = 0), copy(2, "late", ts = day + 1)))
        assertTrue(fold.hiddenCopyRows.isEmpty())
        val exactlyADay = VoiceNoteFold.read(listOf(note(1, ts = 0), copy(2, "in time", ts = day)))
        assertEquals(mapOf("1" to "in time"), exactlyADay.words)
    }

    @Test fun onlyNotesWithinADayCountTowardsTheParagraphs() {
        val day = 24 * 60 * 60L
        // Note 1 is too old; note 2 alone can't cover a two-paragraph copy.
        val fold = VoiceNoteFold.read(listOf(note(1, ts = 0), note(2, ts = day), copy(3, "a", "b", ts = day + 10)))
        assertTrue(fold.hiddenCopyRows.isEmpty())
    }

    @Test fun anAudioFilePickedAsAFileIsNotAVoiceNote() {
        val picked = note(1, asFile = true)
        assertNull(picked.voiceNote)
        val fold = VoiceNoteFold.read(listOf(picked, copy(2, "words")))
        assertTrue(fold.hiddenCopyRows.isEmpty())
    }

    @Test fun someoneElsesAudioIsNotAVoiceNote() {
        val theirs = note(1, sender = "agent:box-a")
        assertNull(theirs.voiceNote)
        assertTrue(VoiceNoteFold.read(listOf(theirs, copy(2, "words"))).hiddenCopyRows.isEmpty())
    }

    @Test fun theUsersOwnTextIsNeverACopy() {
        val fold = VoiceNoteFold.read(listOf(note(1), text(2, "$prefix typed by hand", sender = "user:alice")))
        assertTrue(fold.hiddenCopyRows.isEmpty())
    }

    @Test fun theStreamingPlaceholderIsNeverACopy() {
        val streaming = JournalTimelineMapper.streamingItem("m1", "$prefix partial", Instant.ofEpochSecond(2))
        assertTrue(VoiceNoteFold.read(listOf(note(1), streaming)).hiddenCopyRows.isEmpty())
    }

    @Test fun anExpiredNoteIsPairedByTheWordsTheJournalKept() {
        val expired = map(1, "file", "user:alice", 1, buildJsonObject {
            put("name", "voice-note.m4a"); put("content_type", "audio/mp4"); put("expired", true)
            put("transcript", "kept by the journal")
        })
        assertEquals(VoiceNoteTranscript.Words("kept by the journal"), expired.voiceNote)
        val known = mapOf("1" to "kept by the journal")
        val fold = VoiceNoteFold.read(listOf(expired, note(2), copy(3, "kept by the journal", "second")), known)
        assertEquals(mapOf("1" to "kept by the journal", "2" to "second"), fold.words)
    }

    @Test fun aRecordedNoteStartsWithNoWords() {
        val item = note(1)
        assertEquals(VoiceNoteTranscript.None, item.voiceNote)
        assertTrue(item.kind is TimelineItem.Kind.File)
    }

    // --- pairing by words ---------------------------------------------------

    @Test fun twoNotesCopiedAfterTheSecondSwapByOrderAlone() {
        // Two notes seconds apart; both copies land after the second. Order
        // alone gives the first copy to the most recent note: a swap.
        val items = listOf(note(1), note(2), copy(3, "first note"), copy(4, "second note"))
        assertEquals(mapOf("2" to "first note", "1" to "second note"), VoiceNoteFold.read(items).words)
    }

    @Test fun theJournalsWordsPairEachCopyWithItsOwnNote() {
        val items = listOf(note(1), note(2), copy(3, "first note"), copy(4, "second note"))
        val known = mapOf("1" to "first note", "2" to "second note")
        val fold = VoiceNoteFold.read(items, known)
        assertEquals(mapOf("1" to "first note", "2" to "second note"), fold.words)
        assertEquals(setOf("3", "4"), fold.hiddenCopyRows)
    }

    @Test fun oneKnownNoteIsEnoughToPairBoth() {
        // Only the first note's words are known: its copy finds it by text,
        // and the second copy goes by order to the note left.
        val items = listOf(note(1), note(2), copy(3, "first note"), copy(4, "second note"))
        val fold = VoiceNoteFold.read(items, mapOf("1" to "first note"))
        assertEquals(mapOf("1" to "first note", "2" to "second note"), fold.words)
    }

    @Test fun aWordMatchTakesTheMostRecentNoteWithThoseWords() {
        val items = listOf(note(1), note(2), copy(3, "yes"))
        val fold = VoiceNoteFold.read(items, mapOf("1" to "yes", "2" to "yes"))
        assertEquals(mapOf("2" to "yes"), fold.words)
    }

    @Test fun aKnownNoteWhoseWordsMatchNothingNeverTakesAParagraphByOrder() {
        // Note 2's journal words differ from the copy: it is someone else's
        // copy, so it goes to note 1, the only note with unknown words.
        val items = listOf(note(1), note(2), copy(3, "other words"))
        val fold = VoiceNoteFold.read(items, mapOf("2" to "note two"))
        assertEquals(mapOf("1" to "other words"), fold.words)
        // With no unknown note to take it, the copy stays on its own.
        val alone = VoiceNoteFold.read(listOf(note(2), copy(3, "other words")), mapOf("2" to "note two"))
        assertTrue(alone.hiddenCopyRows.isEmpty())
    }

    @Test fun aBusyTurnsCopyMixesWordsAndOrder() {
        val items = listOf(note(1), note(2), note(3), copy(4, "one", "two", "three"))
        val fold = VoiceNoteFold.read(items, mapOf("3" to "three", "1" to "one"))
        assertEquals(mapOf("1" to "one", "2" to "two", "3" to "three"), fold.words)
    }

    @Test fun tooFewUnknownNotesLeavesTheWholeCopyAlone() {
        val items = listOf(note(1), note(2), copy(3, "one", "two"))
        val fold = VoiceNoteFold.read(items, mapOf("1" to "one", "2" to "something else"))
        assertTrue(fold.hiddenCopyRows.isEmpty())
        assertTrue(fold.words.isEmpty())
    }
}
