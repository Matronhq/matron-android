package chat.matron.android.viewmodels

import chat.matron.android.chat.TimelineItem
import chat.matron.android.chat.VoiceNoteTranscript
import java.time.Duration

/**
 * Pairs each of the bridge's "[Voice note transcription]: …" copies with the
 * voice note it repeats, so the words show in the note's own bubble and the
 * copy is not drawn on its own. Port of the Apple client's `VoiceNoteFold`.
 *
 * The copy names no note, so the pairing goes by its words first, then by
 * order. The bridge posts a copy once the words reach the agent: straight
 * after the note, or, while the agent is busy, at the end of the turn, with
 * one paragraph per note queued during it, in the order they were sent. It
 * copies the words the journal transcribed verbatim, so a paragraph equal to
 * a waiting note's known words (from the journal's lookup, or kept on an
 * expired note) is that note's; when several match, the most recent. The
 * paragraphs left over go, in order, to the most recent waiting notes whose
 * words are not known yet. Words alone keep two notes sent seconds apart,
 * both copied after the second, from swapping. A note whose known words
 * matched no paragraph never takes one by order.
 *
 * A note whose words never arrive (an empty recording, a failed
 * transcription) gets no copy at all. Taking the most recent notes, rather
 * than the oldest, keeps such a note from stealing the next note's words.
 *
 * A copy is folded only when every paragraph found its note. One whose note
 * is above the loaded history, or more than a day older than it, stays a
 * message of its own, as it always was.
 *
 * The copy itself stays in the journal unchanged: agents, search and the
 * journal all still read it. Only the render changes.
 */
internal data class VoiceNoteFold(
    /// Ids of the copy rows folded into a voice note.
    val hiddenCopyRows: Set<String> = emptySet(),
    /// The copied words per voice-note row id.
    val words: Map<String, String> = emptyMap(),
) {
    companion object {
        /// How long after a voice note its copy may arrive.
        val MAX_COPY_DELAY: Duration = Duration.ofHours(24)

        /// [knownWords]: the journal's words per voice-note row id, where
        /// the app knows them.
        fun read(items: List<TimelineItem>, knownWords: Map<String, String> = emptyMap()): VoiceNoteFold {
            val hidden = mutableSetOf<String>()
            val words = mutableMapOf<String, String>()
            // Voice notes not yet paired with a copy, oldest first.
            val waiting = mutableListOf<TimelineItem>()
            for (item in items) {
                if (item.isOwn) {
                    if (item.voiceNote != null && item.kind is TimelineItem.Kind.File) waiting.add(item)
                    continue
                }
                val text = item.kind as? TimelineItem.Kind.Text ?: continue
                if (item.isEphemeralStreamingPlaceholder) continue
                val copied = VoiceNoteTranscript.copiedWords(text.body) ?: continue
                val recent = waiting.filter {
                    Duration.between(it.timestamp, item.timestamp) <= MAX_COPY_DELAY
                }
                val paired = pair(copied, recent, knownWords) ?: continue
                paired.forEach { (noteID, w) -> words[noteID] = w }
                waiting.removeAll { it.id in paired }
                hidden.add(item.id)
            }
            return VoiceNoteFold(hidden, words)
        }

        /// The note each paragraph goes with (note id → words), or `null`
        /// when not every paragraph finds one. [recent]: the waiting notes in
        /// the copy's window, oldest first.
        private fun pair(
            copied: List<String>,
            recent: List<TimelineItem>,
            knownWords: Map<String, String>,
        ): Map<String, String>? {
            val paired = linkedMapOf<String, String>()
            // By words: the most recent note whose known words are this
            // paragraph.
            val leftOver = mutableListOf<String>()
            for (paragraph in copied) {
                val match = recent.lastOrNull { it.id !in paired && knownWords[it.id] == paragraph }
                if (match != null) paired[match.id] = paragraph else leftOver.add(paragraph)
            }
            // By order: the rest go to the most recent notes with no known
            // words, in send order.
            val unknown = recent.filter { it.id !in paired && it.id !in knownWords }
            if (unknown.size < leftOver.size) return null
            unknown.takeLast(leftOver.size).zip(leftOver).forEach { (note, w) -> paired[note.id] = w }
            return paired
        }
    }
}
