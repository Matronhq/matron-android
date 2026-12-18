package chat.matron.android.features.chat

import chat.matron.android.chat.VoiceNoteTranscript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What long-press Copy takes from a voice note's bubble. */
class VoiceNoteCopyTextTest {
    @Test fun theWordsThenTheCaption() {
        assertEquals("ship it", voiceNoteCopyText(VoiceNoteTranscript.Words("ship it"), null))
        assertEquals("ship it", voiceNoteCopyText(VoiceNoteTranscript.Words("ship it"), ""))
        assertEquals(
            "ship it\n\nhttps://example.com/orders/1",
            voiceNoteCopyText(VoiceNoteTranscript.Words("ship it"), "https://example.com/orders/1"),
        )
    }

    @Test fun noMenuWithoutWords() {
        assertNull(voiceNoteCopyText(null, "a caption"))
        assertNull(voiceNoteCopyText(VoiceNoteTranscript.Transcribing, "a caption"))
        assertNull(voiceNoteCopyText(VoiceNoteTranscript.None, null))
    }
}
