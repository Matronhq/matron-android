package chat.matron.android.chat

import chat.matron.android.journal.PendingPromptReply
import chat.matron.android.journal.QueuedMediaAttachment
import chat.matron.android.models.AttachmentBatchTag
import chat.matron.android.models.SessionStatusUpdate
import chat.matron.android.models.SyncConnectionState
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext

/// Per-room timeline access, one instance per open room. Ported from
/// matron-apple's `TimelineService` protocol. `items()` is the read side (full
/// snapshots, newest last); the rest are the write side.
interface TimelineService {
    /// Whether the conversation's newest events are being fetched because it
    /// was opened (the For you only sync scope): the chat says it is loading.
    fun isFetchingLatest(): Flow<Boolean> = flowOf(false)

    /// Full timeline snapshots, newest item last.
    fun items(): Flow<List<TimelineItem>>

    /// Sends a plain text message (markdown allowed). When [inReplyTo] is a
    /// numeric journal seq the send becomes a `prompt_reply` targeting it.
    suspend fun sendText(body: String, inReplyTo: String?)

    /// Sends a `prompt_reply` with `choice=` — the answer to a choice/multi-choice
    /// prompt. [inReplyTo] is the prompt's journal seq.
    suspend fun sendButtonResponse(selectedValues: List<String>, inReplyTo: String)

    /// Answers a busy-queue card with an edit choice (`edit`, `edit_save`,
    /// `edit_cancel`; see `AskUserEvent.QueuedEdit`), carrying the edited
    /// text with `edit_save`. [inReplyTo] is the card's journal seq.
    suspend fun sendQueuedEdit(choice: String, text: String?, inReplyTo: String): Unit =
        throw UnsupportedOperationException("queued edits are not supported here")

    /// Sends an image attachment. [caption] rides on the event itself.
    suspend fun sendImage(data: ByteArray, filename: String, mimeType: String, caption: String?)

    /// Sends a file attachment. [caption] behaves as for [sendImage].
    suspend fun sendFile(data: ByteArray, filename: String, mimeType: String, caption: String?)

    /// Progress-reporting variants: [progress] receives the uploaded fraction
    /// (0…1), off-main. Defaults drop the handler and forward to the plain
    /// sends so fakes and outbox-less implementations compile unchanged;
    /// [JournalTimelineService] overrides both.
    suspend fun sendImage(
        data: ByteArray, filename: String, mimeType: String, caption: String?, progress: ((Double) -> Unit)?,
    ) = sendImage(data, filename, mimeType, caption)

    suspend fun sendFile(
        data: ByteArray, filename: String, mimeType: String, caption: String?, progress: ((Double) -> Unit)?,
    ) = sendFile(data, filename, mimeType, caption)

    /// Batch-tagged variants, used by the composer when one send carries
    /// several attachments. [batch] marks each upload's place in that send so
    /// the journal bridge can gather the frames back into one prompt
    /// ([AttachmentBatchTag]). The defaults drop the tag and forward to the
    /// progress sends, so fakes and transports without batch delivery (where
    /// each attachment simply arrives as its own message, today's behavior)
    /// compile unchanged; [JournalTimelineService] overrides both.
    suspend fun sendImage(
        data: ByteArray, filename: String, mimeType: String, caption: String?,
        batch: AttachmentBatchTag?, progress: ((Double) -> Unit)?,
    ) = sendImage(data, filename, mimeType, caption, progress)

    suspend fun sendFile(
        data: ByteArray, filename: String, mimeType: String, caption: String?,
        batch: AttachmentBatchTag?, progress: ((Double) -> Unit)?,
    ) = sendFile(data, filename, mimeType, caption, progress)

    /// Sends a staged attachment straight from [file] — as an image when
    /// [isImage], otherwise as a file. [JournalTimelineService] streams the
    /// upload from disk so a large attachment is never held in memory whole;
    /// the default reads the file and forwards to the byte sends, so fakes
    /// compile unchanged.
    suspend fun sendAttachment(
        file: File, filename: String, mimeType: String, isImage: Boolean, caption: String?,
        batch: AttachmentBatchTag?, progress: ((Double) -> Unit)?,
    ) {
        val data = withContext(Dispatchers.IO) { file.readBytes() }
        if (isImage) sendImage(data, filename, mimeType, caption, batch, progress)
        else sendFile(data, filename, mimeType, caption, batch, progress)
    }

    /// This conversation's answers to prompts that the journal has not
    /// confirmed yet: given offline and waiting to be sent, or refused.
    /// Default: none (a transport with no answer queue).
    fun pendingPromptReplies(): Flow<List<PendingPromptReply>> = flowOf(emptyList())

    /// Whether [queueMedia] is available: attachments are then kept on the
    /// device and sent when there is a connection, instead of being uploaded
    /// while the composer waits.
    val queuesMedia: Boolean get() = false

    /// Hands a message's attachments to the offline queue, with [caption] on
    /// the first. Returns once they are stored (the files are moved out of
    /// where the caller had them); the upload and the send happen later.
    /// Throws only when they could not be stored, with the files left where
    /// they were.
    suspend fun queueMedia(attachments: List<QueuedMediaAttachment>, caption: String?): Unit =
        throw UnsupportedOperationException("this timeline has no media queue")

    /// Retries a pending/failed own-message (the timeline's tap-to-retry
    /// affordance). [itemID] is the timeline item's id. Implementations
    /// without an offline outbox inherit the default no-op.
    suspend fun retrySend(itemID: String) {}

    /// Discards an unsent own-message. Default no-op, same as [retrySend].
    suspend fun discardSend(itemID: String) {}

    /// Paginates older history. Returns `true` if the fetched page had new rows.
    suspend fun paginateBackward(requestSize: Int): Boolean

    /// Marks the most recent visible event as read.
    suspend fun markAsRead()

    /// Seq of the newest message the user themself sent in this conversation,
    /// across the whole locally-mirrored history — not just the loaded window
    /// — or null when the transport can't say. `ChatViewModel.jumpToLastOwnMessage()`
    /// asks this before scanning loaded rows, so an hours-long agent run can't
    /// hide the answer behind pagination (apple #202, item #60). Default: no
    /// mirror to ask — the view model falls back to the rows it has loaded;
    /// [JournalTimelineService] overrides.
    suspend fun newestOwnMessageSeq(): Long? = null

    /// Per-convo stream of session-status updates. Default: an empty stream, so
    /// fakes without a status source need no override.
    fun sessionStatus(): Flow<SessionStatusUpdate> = emptyFlow()

    /// Durable turn state for this conversation ("running" / "waiting" /
    /// "done"), flipped by the bridge at turn boundaries. Covers the whole
    /// turn, unlike the ephemeral activity indicator — drives the floating
    /// stop button. Default: an empty stream, same rationale as
    /// [sessionStatus].
    fun sessionState(): Flow<String> = emptyFlow()

    /// The underlying sync engine's connection state. Default: an empty stream,
    /// so fakes without a connectivity source need no override. Lets a VM cheaply
    /// observe connectivity without a new dependency of its own.
    fun connectionState(): Flow<SyncConnectionState> = emptyFlow()

    /// Plain send with no reply relation.
    suspend fun sendText(body: String) = sendText(body, null)
}
