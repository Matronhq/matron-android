package chat.matron.android.viewmodels

import chat.matron.android.chat.FakeTimelineService
import chat.matron.android.chat.JournalTimelineMapper
import chat.matron.android.chat.MediaService
import chat.matron.android.chat.TimelineItem
import chat.matron.android.chat.TimelineService
import chat.matron.android.chat.VoiceNoteTranscript
import chat.matron.android.chat.VoiceTranscriptAnswer
import chat.matron.android.journal.JournalEvent
import java.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A voice note and its words, through the view model's render rows. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatVoiceNoteTimelineTest {
    private val sentAt = 1_000L

    private fun note(seq: Long, ts: Long = sentAt + seq, caption: String? = null) = JournalTimelineMapper.timelineItem(
        JournalEvent(seq, "room-1", Instant.ofEpochSecond(ts), "user:alice", "file", buildJsonObject {
            put("blob_ref", "b$seq"); put("name", "voice-note.m4a"); put("content_type", "audio/mp4")
            caption?.let { put("caption", it) }
        }),
        "user:alice", "https://example.com".toHttpUrl(),
    )!!

    private fun copy(seq: Long, words: String) = JournalTimelineMapper.timelineItem(
        JournalEvent(seq, "room-1", Instant.ofEpochSecond(sentAt + seq), "agent:box-a", "text", buildJsonObject {
            put("body", "${VoiceNoteTranscript.COPY_PREFIX} $words")
        }),
        "user:alice", "https://example.com".toHttpUrl(),
    )!!

    /** Answers each transcript request from a queue the test feeds, or per
     *  note from [byURL] when it has an answer for that note. */
    private class ScriptedMedia(
        val byURL: Map<String, VoiceTranscriptAnswer> = emptyMap(),
        /// Holds a cancelled request until its answer comes, as a network
        /// call that is slow to notice the cancel would.
        val slowToCancel: Boolean = false,
    ) : MediaService {
        val asked = mutableListOf<Pair<String, Int>>()
        val answers = Channel<VoiceTranscriptAnswer>(Channel.UNLIMITED)
        override suspend fun image(url: String): ByteArray? = null
        override suspend fun voiceTranscript(url: String, waitSeconds: Int): VoiceTranscriptAnswer {
            asked += url to waitSeconds
            byURL[url]?.let { return it }
            return if (slowToCancel) withContext(NonCancellable) { answers.receive() } else answers.receive()
        }
    }

    private suspend fun TestScope.startVM(
        items: List<TimelineItem>,
        media: MediaService = ScriptedMedia(),
        nowSeconds: Long = sentAt + 60,
    ): Pair<ChatViewModel, MutableStateFlow<List<TimelineItem>>> {
        val snapshots = MutableStateFlow(items)
        val timeline = object : TimelineService by FakeTimelineService() {
            override fun items() = snapshots
        }
        val vm = ChatViewModel("room-1", timeline, media, backgroundScope, InMemoryKeyValueStore())
        vm.now = { Instant.ofEpochSecond(nowSeconds) }
        vm.start()
        runCurrent()
        return vm to snapshots
    }

    private fun ChatViewModel.messages() = rows.value.filterIsInstance<TimelineRow.Message>().map { it.item }

    @Test fun theCopyFoldsIntoTheNotesBubble() = runTest {
        val (vm) = startVM(listOf(note(1, caption = "and the invoice"), copy(2, "please ship order 42")))
        val shown = vm.messages()
        assertEquals(listOf("1"), shown.map { it.id })
        assertEquals(VoiceNoteTranscript.Words("please ship order 42"), shown.single().voiceNote)
        assertEquals("and the invoice", (shown.single().kind as TimelineItem.Kind.File).caption)
    }

    @Test fun beforeTheCopyLandsTheJournalsWordsShow() = runTest {
        val media = ScriptedMedia()
        val (vm, snapshots) = startVM(listOf(note(1)), media)
        // Asked straight away, without waiting; fresh, so "Transcribing…".
        assertEquals(listOf("https://example.com/media/b1" to 0), media.asked)
        assertEquals(VoiceNoteTranscript.Transcribing, vm.messages().single().voiceNote)
        media.answers.send(VoiceTranscriptAnswer.Words("from the journal"))
        runCurrent()
        assertEquals(VoiceNoteTranscript.Words("from the journal"), vm.messages().single().voiceNote)
        // The copy, when it lands (the same words, verbatim), is not drawn on
        // its own, and the note is not asked about again.
        snapshots.value = listOf(note(1), copy(2, "from the journal"))
        runCurrent()
        assertEquals(listOf("1"), vm.messages().map { it.id })
        assertEquals(VoiceNoteTranscript.Words("from the journal"), vm.messages().single().voiceNote)
        assertEquals(1, media.asked.size)
    }

    @Test fun aNoteStillTranscribingIsAskedAgainWithALongPoll() = runTest {
        val media = ScriptedMedia()
        val (vm) = startVM(listOf(note(1)), media)
        media.answers.send(VoiceTranscriptAnswer.Transcribing)
        runCurrent()
        assertEquals(VoiceNoteTranscript.Transcribing, vm.messages().single().voiceNote)
        assertEquals(listOf(0, ChatViewModel.VOICE_LOOKUP_WAIT_SECONDS), media.asked.map { it.second })
        media.answers.send(VoiceTranscriptAnswer.Words("done now"))
        runCurrent()
        assertEquals(VoiceNoteTranscript.Words("done now"), vm.messages().single().voiceNote)
    }

    @Test fun noWordsFromTheJournalShowsJustTheChip() = runTest {
        val media = ScriptedMedia()
        val (vm) = startVM(listOf(note(1)), media)
        media.answers.send(VoiceTranscriptAnswer.None)
        runCurrent()
        assertEquals(VoiceNoteTranscript.None, vm.messages().single().voiceNote)
    }

    @Test fun anOldNoteWaitsForTheAnswerSilently() = runTest {
        val (vm) = startVM(listOf(note(1)), nowSeconds = sentAt + 3600)
        assertEquals(VoiceNoteTranscript.None, vm.messages().single().voiceNote)
    }

    @Test fun atMostThreeNotesAreAskedAboutAtOnce() = runTest {
        val media = ScriptedMedia()
        val (vm) = startVM((1L..5L).map { note(it) }, media)
        assertEquals(3, media.asked.size)
        // As answers come back, the rest are asked about on the next redraw.
        repeat(5) { media.answers.send(VoiceTranscriptAnswer.None) }
        runCurrent()
        assertEquals((1..5).map { "https://example.com/media/b$it" }, media.asked.map { it.first })
        assertTrue(vm.messages().all { it.voiceNote == VoiceNoteTranscript.None })
    }

    @Test fun theJournalsWordsUndoASwapMadeByOrder() = runTest {
        // Two notes seconds apart, both copied after the second: by order
        // alone the words swap. The fresh notes are looked up even though
        // paired, and their journal words put each copy back.
        val media = ScriptedMedia()
        val items = listOf(note(1), note(2), copy(3, "first note"), copy(4, "second note"))
        val (vm) = startVM(items, media)
        assertEquals(
            listOf(VoiceNoteTranscript.Words("second note"), VoiceNoteTranscript.Words("first note")),
            vm.messages().map { it.voiceNote },
        )
        assertEquals(listOf("https://example.com/media/b1", "https://example.com/media/b2"), media.asked.map { it.first })
        media.answers.send(VoiceTranscriptAnswer.Words("first note"))
        media.answers.send(VoiceTranscriptAnswer.Words("second note"))
        runCurrent()
        assertEquals(listOf("1", "2"), vm.messages().map { it.id })
        assertEquals(
            listOf(VoiceNoteTranscript.Words("first note"), VoiceNoteTranscript.Words("second note")),
            vm.messages().map { it.voiceNote },
        )
    }

    @Test fun anOlderPairedNoteIsNotLookedUp() = runTest {
        val media = ScriptedMedia()
        val (vm) = startVM(listOf(note(1), copy(2, "words")), media, nowSeconds = sentAt + 3600)
        assertTrue(media.asked.isEmpty())
        assertEquals(VoiceNoteTranscript.Words("words"), vm.messages().single().voiceNote)
    }

    @Test fun aLookupWithNoAnswerIsAskedAgainLater() = runTest {
        val media = ScriptedMedia()
        val (vm, snapshots) = startVM(listOf(note(1)), media)
        media.answers.send(VoiceTranscriptAnswer.NoAnswer)
        runCurrent()
        assertEquals(1, media.asked.size)
        // Not settled: a redraw soon after does not ask again...
        snapshots.value = listOf(note(1), copy(9, "unrelated"))
        runCurrent()
        assertEquals(1, media.asked.size)
        // ...but one after the wait does.
        advanceTimeBy(ChatViewModel.VOICE_LOOKUP_RETRY_AFTER.toMillis() + 1)
        snapshots.value = listOf(note(1))
        runCurrent()
        assertEquals(2, media.asked.size)
        media.answers.send(VoiceTranscriptAnswer.Words("got it"))
        runCurrent()
        assertEquals(VoiceNoteTranscript.Words("got it"), vm.messages().single().voiceNote)
    }

    @Test fun aLookupWithNoAnswerIsAskedAgainWithoutARedraw() = runTest {
        // A quiet chat: nothing else redraws the rows, and the note is still
        // asked again once the wait is over.
        val media = ScriptedMedia()
        val (vm) = startVM(listOf(note(1)), media)
        media.answers.send(VoiceTranscriptAnswer.NoAnswer)
        runCurrent()
        assertEquals(1, media.asked.size)
        advanceTimeBy(ChatViewModel.VOICE_LOOKUP_RETRY_AFTER.toMillis() + 1)
        runCurrent()
        assertEquals(2, media.asked.size)
        media.answers.send(VoiceTranscriptAnswer.Words("got it"))
        runCurrent()
        assertEquals(VoiceNoteTranscript.Words("got it"), vm.messages().single().voiceNote)
    }

    @Test fun leavingTheChatStopsTheLookupAndAReopenAsksAgain() = runTest {
        val media = ScriptedMedia()
        val (vm) = startVM(listOf(note(1)), media)
        assertEquals(1, media.asked.size)
        vm.stop()
        runCurrent()
        vm.start()
        runCurrent()
        assertEquals(2, media.asked.size)
        media.answers.send(VoiceTranscriptAnswer.Words("got it"))
        runCurrent()
        assertEquals(VoiceNoteTranscript.Words("got it"), vm.messages().single().voiceNote)
    }

    @Test fun leavingTheChatForgetsAnUnansweredLookup() = runTest {
        val media = ScriptedMedia()
        val (vm) = startVM(listOf(note(1)), media)
        media.answers.send(VoiceTranscriptAnswer.NoAnswer)
        runCurrent()
        vm.stop()
        runCurrent()
        // The retry timer went with the chat; a reopen asks straight away.
        vm.start()
        runCurrent()
        assertEquals(2, media.asked.size)
    }

    @Test fun aReopenAsksAgainBeforeTheCancelledLookupsHaveFinished() = runTest {
        // The lookups cancelled by leaving have not wound up yet when the
        // chat reopens: the reopen still asks at once, with every slot free.
        val media = ScriptedMedia(slowToCancel = true)
        val (vm) = startVM((1L..3L).map { note(it) }, media)
        assertEquals(3, media.asked.size)
        vm.stop()
        vm.start()
        runCurrent()
        assertEquals(6, media.asked.size)
        // Three answers wind up the cancelled lookups; three more answer
        // the reopen's.
        repeat(6) { media.answers.send(VoiceTranscriptAnswer.Words("w")) }
        runCurrent()
        assertTrue(vm.messages().all { it.voiceNote == VoiceNoteTranscript.Words("w") })
    }

    @Test fun leavingBeforeALookupHasStartedFreesItsSlot() = runTest {
        // Three notes, each paired with its copy and too old to look up.
        val items = (1L..3L).flatMap { listOf(note(it), copy(it + 10, "w$it")) }
        val media = ScriptedMedia()
        val (vm) = startVM(items, media, nowSeconds = sentAt + 3600)
        assertTrue(media.asked.isEmpty())
        // Seen as fresh, a redraw run here and now asks about all three: the
        // lookups are launched but have not started when the chat stops.
        vm.now = { Instant.ofEpochSecond(sentAt + 60) }
        vm.zone = java.time.ZoneOffset.UTC
        vm.stop()
        vm.start()
        runCurrent()
        // The reopen asks about every note, with every slot free.
        assertEquals((1..3).map { "https://example.com/media/b$it" }, media.asked.map { it.first })
    }

    @Test fun theJournalsNoneSettlesTheLookup() = runTest {
        val media = ScriptedMedia()
        val (_, snapshots) = startVM(listOf(note(1)), media)
        media.answers.send(VoiceTranscriptAnswer.None)
        runCurrent()
        advanceTimeBy(ChatViewModel.VOICE_LOOKUP_RETRY_AFTER.toMillis() + 1)
        snapshots.value = listOf(note(1), note(2))
        runCurrent()
        assertEquals(listOf("https://example.com/media/b1", "https://example.com/media/b2"), media.asked.map { it.first })
    }
}
