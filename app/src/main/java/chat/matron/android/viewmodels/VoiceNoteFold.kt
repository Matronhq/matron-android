package chat.matron.android.viewmodels

import chat.matron.android.chat.TimelineItem
import chat.matron.android.chat.VoiceNoteTranscript
import java.time.Duration

/**
 * Pairs each of the bridge's "[Voice note transcription]: …" copies with the
 * voice note it repeats, so the words show in the note's own bubble and the
 * copy is not drawn on its own. Port of the Apple client's `VoiceNoteFold`.
 *
 * The copy names no note, so the pairing goes by order. The bridge posts a
 * copy once the words reach the agent: straight after the note, or, while the
 * agent is busy, at the end of the turn, with one paragraph per note queued
 * during it, in the order they were sent. A note whose words never arrive (an
 * empty recording, a failed transcription) gets no copy at all. So each copy
 * takes the most recent notes before it that have no words yet: as many as it
 * has paragraphs, matched in order. Taking the most recent ones, rather than
 * the oldest, keeps a note that never got a copy from stealing the next
 * note's words.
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

        fun read(items: List<TimelineItem>): VoiceNoteFold {
            val hidden = mutableSetOf<String>()
            val words = mutableMapOf<String, String>()
            // Voice notes not yet paired with a copy, oldest first.
            val waiting = mutableListOf<TimelineItem>()
            for (item in items) {
                if (item.isOwn) {
                    // A note whose audio expired carries the journal's words
                    // already, but it got its copy too: it waits like any other.
                    if (item.voiceNote != null && item.kind is TimelineItem.Kind.File) waiting.add(item)
                    continue
                }
                val text = item.kind as? TimelineItem.Kind.Text ?: continue
                if (item.isEphemeralStreamingPlaceholder) continue
                val copied = VoiceNoteTranscript.copiedWords(text.body) ?: continue
                val recent = waiting.filter {
                    Duration.between(it.timestamp, item.timestamp) <= MAX_COPY_DELAY
                }
                if (recent.size < copied.size) continue
                val notes = recent.takeLast(copied.size)
                notes.zip(copied).forEach { (note, w) -> words[note.id] = w }
                val paired = notes.map { it.id }.toSet()
                waiting.removeAll { it.id in paired }
                hidden.add(item.id)
            }
            return VoiceNoteFold(hidden, words)
        }
    }
}
