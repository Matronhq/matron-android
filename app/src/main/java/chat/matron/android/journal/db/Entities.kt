package chat.matron.android.journal.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import chat.matron.android.journal.JournalEvent
import chat.matron.android.journal.JournalEventType
import chat.matron.android.journal.MatronJson
import chat.matron.android.journal.parseJsonObjectOrNull
import chat.matron.android.journal.stringOrNull
import chat.matron.android.models.ItemAuthor
import chat.matron.android.models.ItemAwaiting
import chat.matron.android.models.ItemHandover
import chat.matron.android.models.ItemKind
import chat.matron.android.models.ItemResolution
import chat.matron.android.models.ItemState
import chat.matron.android.models.ItemWorking
import chat.matron.android.models.MilestoneKind
import chat.matron.android.models.Contributor
import chat.matron.android.models.Mission
import chat.matron.android.models.MissionConversation
import chat.matron.android.models.MissionLastMilestone
import chat.matron.android.models.MissionState
import chat.matron.android.models.Milestone
import chat.matron.android.models.TrackerAttachment
import chat.matron.android.models.TrackerComment
import chat.matron.android.models.TrackerItem
import chat.matron.android.models.TrackerLink
import java.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.util.UUID
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import chat.matron.android.journal.objectOrNull
import kotlinx.serialization.json.JsonObject

/// Local mirror of one conversation summary. Table/column names match the
/// matron-apple GRDB schema exactly so the two clients describe the same store.
@Entity(tableName = "conversation", indices = [Index("parent_convo_id")])
data class ConversationEntity(
    @PrimaryKey
    val id: String,
    val title: String,
    @ColumnInfo(name = "session_state") val sessionState: String,
    @ColumnInfo(name = "last_seq") val lastSeq: Long,
    val snippet: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "last_activity_ts") val lastActivityTS: Long?,
    val muted: Boolean,
    /// The old one-way, local-only "Leave". Superseded by [archivedAt]: the
    /// v18 migration moved every hidden row to archived, and nothing sets
    /// it any more. The column stays so the schema keeps matching.
    val hidden: Boolean,
    @ColumnInfo(name = "read_up_to_seq") val readUpToSeq: Long,
    @ColumnInfo(name = "unread_count") val unreadCount: Int,
    /// Parent conversation id for a subagent child, else `null`. Set once at
    /// row creation and never repointed (server-side immutable). Drives the
    /// chat-list filter (`parent_convo_id IS NULL`) and `children(of:)`.
    @ColumnInfo(name = "parent_convo_id") val parentConvoID: String?,
    /// The agent box (journal device id) that manages this conversation, or
    /// `null` when the server has never recorded one (a row predating the
    /// column, or a server predating the field). Unlike [parentConvoID] this
    /// is mutable — resuming a session on another box legitimately repoints
    /// it. Drives the box chip in the chat list and header.
    @ColumnInfo(name = "agent_device_id") val agentDeviceID: Long? = null,
    /// JSON-encoded `[Long]` of every box in a multi-agent room (owner +
    /// joined participants, journal-ordered), else `null`. Stored as text so
    /// the column stays a plain additive migration; read through
    /// [participantIDs]. Replaced wholesale when the wire sends the key,
    /// untouched when it doesn't (see `ConvoSummaryDTO.participants`).
    val participants: String? = null,
    /// The `type` of the newest message-type event in this conversation
    /// (`JournalEventType.MESSAGE_TYPES`), or `null` when none has landed.
    /// Maintained on write (`applyJournal`, `insertHistory`, the sweeps) so
    /// the chat list's read-time tool-output TTL is pure column logic —
    /// before v9 it ran a `MAX(seq)` sub-query plus a row fetch on `event`
    /// per stale conversation (apple #212, GRDB v11).
    @ColumnInfo(name = "last_message_type") val lastMessageType: String? = null,
    /// What the list must show instead of [snippet] once that newest
    /// message-type event's 24 h tool-log TTL has passed: `"$ <command>"`,
    /// capped at 120 characters like every other snippet. `null` whenever
    /// substitution does not apply (not a tool_output, no command, or a
    /// legacy payload that was never a live log and is not tombstoned).
    @ColumnInfo(name = "expired_snippet") val expiredSnippet: String? = null,
    /// When the user (or the journal's idle sweep) archived the
    /// conversation, in ms, or `null`. An archived conversation is left out
    /// of the chat list and shown in Archived instead (journal protocol
    /// "Archived conversations"); nothing about it is deleted.
    @ColumnInfo(name = "archived_at") val archivedAt: Long? = null,
    /// When [chat.matron.android.journal.JournalMaintenance] dropped this
    /// conversation's stored events because it had been archived for
    /// `JournalStore.ARCHIVED_HISTORY_RETENTION_MS`, or `null`. The row
    /// stays; opening it pages the history back from the journal. Cleared by
    /// an unarchive, so a later archive purges again.
    @ColumnInfo(name = "history_purged_at") val historyPurgedAt: Long? = null,
    /// JSON-encoded `[String]` of the conversations taking part in an
    /// agent-chat room (each participant agent's own session,
    /// journal-ordered), else `null`. `[]` for a room whose participants are
    /// not known yet. Replaced wholesale when the wire sends the key,
    /// untouched when it doesn't, like [participants]. Read through
    /// [participantConvoIDs].
    @ColumnInfo(name = "participant_convos") val participantConvos: String? = null,
) {
    val isArchived: Boolean get() = archivedAt != null

    /// Decoded [participantConvos]. Empty for anything that is not a room
    /// with known participants (null column, `[]`, or a value that fails to
    /// decode).
    val participantConvoIDs: List<String>
        get() {
            val raw = participantConvos ?: return emptyList()
            return runCatching {
                MatronJson.decodeFromString(ListSerializer(String.serializer()), raw)
            }.getOrElse { emptyList() }
        }

    /// Decoded [participants]. Empty for anything that is not a known
    /// multi-agent room (null column, or a value that fails to decode).
    val participantIDs: List<Long>
        get() {
            val raw = participants ?: return emptyList()
            return runCatching {
                MatronJson.decodeFromString(ListSerializer(Long.serializer()), raw)
            }.getOrElse { emptyList() }
        }

    companion object {
        fun encodeParticipants(ids: List<Long>): String? =
            runCatching {
                MatronJson.encodeToString(ListSerializer(Long.serializer()), ids)
            }.getOrNull()

        fun encodeParticipantConvos(ids: List<String>): String? =
            runCatching {
                MatronJson.encodeToString(ListSerializer(String.serializer()), ids)
            }.getOrNull()
    }
}

/// One of the user's agent boxes, id → name — the local mirror of the server's
/// `agents` snapshot list (see `JournalStore.replaceAgents`) plus live
/// `device_meta` renames. The chat list joins conversations against this to
/// label rows, and its COUNT is the "does this user have ≥2 boxes" chip gate.
@Entity(tableName = "agent")
data class AgentEntity(
    @PrimaryKey
    val id: Long,
    val name: String,
    /// User-chosen roster tag character, journal-held so every device shows
    /// the same letter (apple #158). NULL = automatic (derived from the name).
    @ColumnInfo(name = "tag_char") val tagChar: String? = null,
)

/// One durable journal row. `payload` is stored as a JSON TEXT string (the
/// Apple original uses a BLOB; TEXT is the decided Android representation).
///
/// `event_type_ts` (named to match the Apple v11 index) is what makes the
/// maintenance sweeps incremental: a `(type, ts)` range scan from the last
/// watermark instead of a full-table read on every pass.
@Entity(
    tableName = "event",
    indices = [Index("convo_id"), Index(value = ["type", "ts"], name = "event_type_ts")],
)
data class EventEntity(
    @PrimaryKey
    val seq: Long,
    @ColumnInfo(name = "convo_id") val convoID: String,
    val ts: Long,
    val sender: String,
    val type: String,
    val payload: String,
) {
    fun toJournalEvent(): JournalEvent = JournalEvent(
        seq = seq,
        convoID = convoID,
        ts = Instant.ofEpochMilli(ts),
        sender = sender,
        type = type,
        payload = parseJsonObjectOrNull(payload) ?: JsonObject(emptyMap()),
    )

    companion object {
        fun from(event: JournalEvent): EventEntity = EventEntity(
            seq = event.seq,
            convoID = event.convoID,
            ts = event.ts.toEpochMilli(),
            sender = event.sender,
            type = event.type,
            payload = event.payload.toString(),
        )
    }
}

/// One TOC entry per bridge summary pass. Derived from `summary` journal
/// events; the event's own seq is the transcript anchor. Table/column names
/// match the matron-apple GRDB schema (`summary_entry`, added there in v4).
@Entity(tableName = "summary_entry", primaryKeys = ["convo_id", "seq"], indices = [Index("convo_id")])
data class SummaryEntryEntity(
    @ColumnInfo(name = "convo_id") val convoID: String,
    val seq: Long,
    val toc: String,
    val detail: String,
    /// Milliseconds since epoch, like every other Long timestamp column here.
    @ColumnInfo(name = "created_at") val createdAt: Long,
) {
    companion object {
        /// `null` unless [event] is a `summary` frame with a usable (non-empty)
        /// `toc` — the same accept/skip contract as the Apple
        /// `SummaryEntryRecord(event:)` failable init.
        fun from(event: JournalEvent): SummaryEntryEntity? {
            if (event.type != JournalEventType.SUMMARY) return null
            val toc = event.payload.stringOrNull("toc")?.takeIf { it.isNotEmpty() } ?: return null
            return SummaryEntryEntity(
                convoID = event.convoID,
                seq = event.seq,
                toc = toc,
                detail = event.payload.stringOrNull("detail") ?: "",
                createdAt = event.ts.toEpochMilli(),
            )
        }
    }
}

/// One attachment waiting to be sent: the media twin of [OutboxEntity].
///
/// A row is written before anything touches the network, with the file moved
/// into the queue's own folder (`MediaOutboxFiles`), so a photo, file or voice
/// note sent with no connection (or a flaky one) is kept across relaunches and
/// goes out by itself when the connection returns. Every attempt uses the
/// row's own `local_id`: the server folds it into the event's idempotency key,
/// so a resend of something that did land is dropped there. The row is
/// deleted only when the own-sender journal frame carrying its `blob_ref` is
/// applied.
///
/// Several attachments sent as one message are one row each, sharing
/// [createdAt] and ordered by [position]; their batch fields tell the
/// receiving side to gather them back into one message.
@Entity(tableName = "media_outbox", indices = [Index("convo_id")])
data class MediaOutboxEntity(
    @PrimaryKey
    @ColumnInfo(name = "local_id") val localID: String,
    @ColumnInfo(name = "convo_id") val convoID: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    /// Order inside one message (rows that share [createdAt]).
    val position: Int,
    /// The file's name inside the queue's folder. A name, not a path.
    val file: String,
    /// The wire kind: `"image"` or `"file"`.
    val type: String,
    val name: String,
    @ColumnInfo(name = "content_type") val contentType: String,
    val size: Long,
    val caption: String?,
    @ColumnInfo(name = "batch_id") val batchID: String?,
    @ColumnInfo(name = "batch_index") val batchIndex: Int?,
    @ColumnInfo(name = "batch_total") val batchTotal: Int?,
    /// Set once the bytes are uploaded, so a later attempt sends the same
    /// upload again instead of making another.
    @ColumnInfo(name = "blob_ref") val blobRef: String?,
    /// [OutboxEntity.STATE_QUEUED] or [OutboxEntity.STATE_FAILED].
    val state: String,
    val attempts: Int,
    @ColumnInfo(name = "last_error") val lastError: String?,
) {
    val created: Instant get() = Instant.ofEpochMilli(createdAt)

    val isImage: Boolean get() = type == "image"

    /// A recording the app made: the same test the timeline applies to a
    /// delivered row (an own audio file).
    val isVoiceNote: Boolean get() = type == "file" && contentType.lowercase().startsWith("audio/")
}

/// Key/value scalar store (holds the sync cursor). Value is TEXT and parsed by
/// callers, matching GRDB's `Int64.fetchOne` coercion of a TEXT column.
@Entity(tableName = "meta")
data class MetaEntity(
    @PrimaryKey
    val key: String,
    val value: String,
)

/// One unsent text message in the offline send queue. Rows are created by
/// `JournalSyncEngine.sendMessage`, flushed FIFO on (re)connect with the same
/// `local_id` every attempt (the server folds it into the row's idem_key, so
/// at-least-once resends are dedup-safe — protocol.md "Publishes and sends are
/// at-least-once"), and deleted only when the own-text journal frame confirming
/// delivery is applied. Table/column names match the matron-apple GRDB schema.
@Entity(tableName = "outbox", indices = [Index("convo_id")])
data class OutboxEntity(
    @PrimaryKey
    @ColumnInfo(name = "local_id") val localID: String,
    @ColumnInfo(name = "convo_id") val convoID: String,
    val body: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    /// [STATE_QUEUED] (waiting for a connection / the next flush pass) or
    /// [STATE_FAILED] (rejected or given up — resent only via explicit retry).
    val state: String,
    val attempts: Int,
    @ColumnInfo(name = "last_error") val lastError: String?,
) {
    val created: Instant get() = Instant.ofEpochMilli(createdAt)

    companion object {
        const val STATE_QUEUED = "queued"
        const val STATE_FAILED = "failed"
    }
}

// MARK: Task & decision tracker (matron-apple GRDB v9)

/// Local mirror of one tracker item, filled from `GET /items` responses
/// (`ItemsSync`) — never from the event log; the `item` marker event is only
/// an invalidation signal. Column names match matron-apple's `ItemRecord`.
/// JSON-list columns (labels, links, attachments) are stored as text so the
/// schema stays flat and additive, exactly like `conversation.participants`.
/// This launch's stamp on the `working` states it stores.
private val itemWorkingLaunch: String = UUID.randomUUID().toString()

/// An item's `working` state as the `item.working_json` column holds it:
/// stamped with the launch that fetched it. A turn starting or ending does
/// not touch the item, so a copy left by an earlier launch says nothing about
/// now and reads back ([storedItemWorking]) as no state at all.
internal fun storedItemWorkingJson(working: ItemWorking, launch: String = itemWorkingLaunch): String =
    buildJsonObject { put("launch", launch); put("working", working.toJson()) }.toString()

internal fun storedItemWorking(json: String): ItemWorking? {
    val stored = parseJsonObjectOrNull(json) ?: return null
    if (stored.stringOrNull("launch") != itemWorkingLaunch) return null
    return ItemWorking.fromJson(stored.objectOrNull("working"))
}

@Entity(tableName = "item", indices = [Index("origin_convo_id"), Index("mission_id", "state", "awaiting")])
data class ItemEntity(
    @PrimaryKey val id: String,
    val num: Int,
    val kind: String,
    val state: String,
    val resolution: String?,
    val awaiting: String?,
    val rank: Double,
    val title: String,
    val body: String,
    @ColumnInfo(name = "labels_json") val labelsJson: String,
    @ColumnInfo(name = "links_json") val linksJson: String,
    @ColumnInfo(name = "attachments_json") val attachmentsJson: String,
    val supersedes: String?,
    @ColumnInfo(name = "origin_convo_id") val originConvoID: String,
    @ColumnInfo(name = "created_by") val createdBy: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "closed_at") val closedAt: Long?,
    @ColumnInfo(name = "comment_count") val commentCount: Int,
    @ColumnInfo(name = "last_comment_at") val lastCommentAt: Long?,
    @ColumnInfo(name = "has_image") val hasImage: Boolean,
    @ColumnInfo(name = "mission_id") val missionID: String? = null,
    @ColumnInfo(name = "mission_num") val missionNum: Int? = null,
    /// The item's own action buttons as a JSON list (v11), `null` when it
    /// offers none — rows cached before v11 read as "no buttons" until the
    /// item's next refetch.
    @ColumnInfo(name = "actions_json") val actionsJson: String? = null,
    @ColumnInfo(name = "chosen_action") val chosenAction: String? = null,
    /// The journal's title for the origin conversation (v12); rows cached
    /// before v12 read `null` until the item's next refetch, which opening
    /// the item always runs.
    @ColumnInfo(name = "origin_convo_title") val originConvoTitle: String? = null,
    /// The item's `working` state as JSON (v13), with the launch that
    /// fetched it ([storedItemWorkingJson]); `null` when it has none.
    @ColumnInfo(name = "working_json") val workingJson: String? = null,
    /// When the user last acted on the item (v15), the order of For you's
    /// Done tab; rows cached before v15 read `null` and sort by their close
    /// time until their next refetch.
    @ColumnInfo(name = "last_user_input_at") val lastUserInputAt: Long? = null,
    /// The pending offer as JSON (v16); null until the first refetch after upgrading.
    @ColumnInfo(name = "handover_json") val handoverJson: String? = null,
    /// The contributor who filed the item (v17); null on everything else.
    @ColumnInfo(name = "contributor_json") val contributorJson: String? = null,
    /// Approval keys (v20): the step-up mark and its subject as JSON. Rows
    /// cached before v20 read "not step-up" until their next refetch; a tap
    /// that needs a signature reads the item afresh before signing anyway.
    @ColumnInfo(name = "step_up") val stepUp: Boolean? = null,
    @ColumnInfo(name = "subject_json") val subjectJson: String? = null,
    /// Whether the item's own buttons are a multi-select question (v19);
    /// rows cached before v19 read `false` until their next refetch.
    @ColumnInfo(name = "multi_select", defaultValue = "0") val multiSelect: Boolean = false,
    /// Every label of the latest answer as a JSON list (v19), `null` when
    /// there is none.
    @ColumnInfo(name = "chosen_actions_json") val chosenActionsJson: String? = null,
) {
    fun toItem(): TrackerItem = TrackerItem(
        id = id, num = num, kind = ItemKind.fromWire(kind) ?: ItemKind.TASK,
        state = ItemState.fromWire(state) ?: ItemState.OPEN,
        resolution = ItemResolution.fromWire(resolution), awaiting = ItemAwaiting.fromWire(awaiting),
        rank = rank, title = title, body = body,
        labels = decodeList(labelsJson, ListSerializer(String.serializer())),
        links = decodeList(linksJson, ListSerializer(TrackerLink.serializer())),
        attachments = decodeList(attachmentsJson, ListSerializer(TrackerAttachment.serializer())),
        supersedes = supersedes, originConvoID = originConvoID, originConvoTitle = originConvoTitle,
        createdBy = ItemAuthor.fromWire(createdBy) ?: ItemAuthor.AGENT,
        createdAt = Instant.ofEpochMilli(createdAt), updatedAt = Instant.ofEpochMilli(updatedAt),
        closedAt = closedAt?.let(Instant::ofEpochMilli), commentCount = commentCount,
        lastCommentAt = lastCommentAt?.let(Instant::ofEpochMilli), hasImage = hasImage,
        missionID = missionID, missionNum = missionNum,
        actions = actionsJson?.let { decodeList(it, ListSerializer(String.serializer())) } ?: emptyList(),
        chosenAction = chosenAction,
        multiSelect = multiSelect,
        chosenActions = chosenActionsJson?.let { decodeList(it, ListSerializer(String.serializer())) } ?: emptyList(),
        lastUserInputAt = lastUserInputAt?.let(Instant::ofEpochMilli),
        working = workingJson?.let(::storedItemWorking),
        handover = ItemHandover.fromJson(handoverJson?.let(::parseJsonObjectOrNull)),
        contributor = Contributor.fromJson(contributorJson?.let(::parseJsonObjectOrNull)),
        stepUp = stepUp ?: false,
        subject = subjectJson?.let { TrackerItem.stringMapOrNull(parseJsonObjectOrNull(it)) },
    )

    companion object {
        fun from(i: TrackerItem): ItemEntity = ItemEntity(
            id = i.id, num = i.num, kind = i.kind.wire, state = i.state.wire, resolution = i.resolution?.wire,
            awaiting = i.awaiting?.wire, rank = i.rank, title = i.title, body = i.body,
            labelsJson = MatronJson.encodeToString(ListSerializer(String.serializer()), i.labels),
            linksJson = MatronJson.encodeToString(ListSerializer(TrackerLink.serializer()), i.links),
            attachmentsJson = MatronJson.encodeToString(ListSerializer(TrackerAttachment.serializer()), i.attachments),
            supersedes = i.supersedes, originConvoID = i.originConvoID, createdBy = i.createdBy.wire,
            createdAt = i.createdAt.toEpochMilli(), updatedAt = i.updatedAt.toEpochMilli(),
            closedAt = i.closedAt?.toEpochMilli(), commentCount = i.commentCount,
            lastCommentAt = i.lastCommentAt?.toEpochMilli(), hasImage = i.hasImage,
            missionID = i.missionID, missionNum = i.missionNum,
            actionsJson = i.actions.takeIf { it.isNotEmpty() }
                ?.let { MatronJson.encodeToString(ListSerializer(String.serializer()), it) },
            chosenAction = i.chosenAction,
            multiSelect = i.multiSelect,
            chosenActionsJson = i.chosenActions.takeIf { it.isNotEmpty() }
                ?.let { MatronJson.encodeToString(ListSerializer(String.serializer()), it) },
            originConvoTitle = i.originConvoTitle,
            workingJson = i.working?.let(::storedItemWorkingJson),
            lastUserInputAt = i.lastUserInputAt?.toEpochMilli(),
            handoverJson = i.handover?.toJson()?.toString(),
            contributorJson = i.contributor?.toJson()?.toString(),
            stepUp = if (i.stepUp) true else null,
            subjectJson = i.subject?.let { MatronJson.encodeToString(MapSerializer(String.serializer(), String.serializer()), it) },
        )
    }
}

/// One row of an item's thread. `meta_json` holds the `{from, to}` status
/// snapshots of a synthetic `status` row, and a comment's action buttons
/// (`actions`, `chosen`, `multi_select`, `chosen_all`) or the answer it
/// records (`action`, `reply_to`, `selected`) —
/// plus its author attribution (`device_name`, `convo_id`, `convo_title`)
/// and the cancelled reply an edit stands in for (`replaces`).
/// `null` for an ordinary comment with none of those. These ride in
/// this existing column rather than in new ones so they need no migration:
/// rows cached before this version read as "no buttons" until the thread's
/// next refetch, which opening the item always runs.
@Entity(tableName = "item_comment", indices = [Index("item_id")])
data class ItemCommentEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "item_id") val itemID: String,
    val author: String,
    @ColumnInfo(name = "device_id") val deviceID: Long,
    val kind: String,
    val body: String,
    @ColumnInfo(name = "attachments_json") val attachmentsJson: String,
    @ColumnInfo(name = "meta_json") val metaJson: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
) {
    @Serializable
    private data class Snap(val state: String? = null, val resolution: String? = null, val awaiting: String? = null)

    @Serializable
    private data class Meta(
        val from: Snap? = null,
        val to: Snap? = null,
        val actions: List<String>? = null,
        val chosen: String? = null,
        @SerialName("multi_select") val multiSelect: Boolean? = null,
        @SerialName("chosen_all") val chosenAll: List<String>? = null,
        val action: String? = null,
        @SerialName("reply_to") val replyTo: String? = null,
        val selected: List<String>? = null,
        @SerialName("device_name") val deviceName: String? = null,
        @SerialName("convo_id") val convoID: String? = null,
        @SerialName("convo_title") val convoTitle: String? = null,
        @SerialName("contributor_name") val contributorName: String? = null,
        @SerialName("contributor_via") val contributorVia: String? = null,
        val attribution: String? = null,
        val replaces: String? = null,
        @SerialName("step_up") val stepUp: Boolean? = null,
        val subject: Map<String, String>? = null,
    )

    fun toComment(): TrackerComment {
        val meta = metaJson?.let { runCatching { MatronJson.decodeFromString(Meta.serializer(), it) }.getOrNull() }
        fun snap(s: Snap?): TrackerItem.StatusSnapshot? = s?.let {
            TrackerItem.StatusSnapshot(
                state = ItemState.fromWire(it.state), resolution = ItemResolution.fromWire(it.resolution),
                awaiting = ItemAwaiting.fromWire(it.awaiting),
            )
        }
        return TrackerComment(
            id = id, itemID = itemID, author = ItemAuthor.fromWire(author) ?: ItemAuthor.AGENT, deviceID = deviceID,
            kind = TrackerComment.Kind.fromWire(kind) ?: TrackerComment.Kind.COMMENT, body = body,
            attachments = decodeList(attachmentsJson, ListSerializer(TrackerAttachment.serializer())),
            statusFrom = snap(meta?.from), statusTo = snap(meta?.to), createdAt = Instant.ofEpochMilli(createdAt),
            actions = meta?.actions ?: emptyList(), chosenAction = meta?.chosen,
            multiSelect = meta?.multiSelect == true,
            chosenActions = meta?.chosenAll ?: emptyList(),
            action = meta?.action, replyTo = meta?.replyTo,
            selected = meta?.selected ?: emptyList(),
            deviceName = meta?.deviceName, convoID = meta?.convoID, convoTitle = meta?.convoTitle,
            contributor = meta?.contributorName?.let {
                Contributor(it, Contributor.Via.parse(meta.contributorVia) ?: Contributor.Via.USER)
            },
            attribution = meta?.attribution,
            replaces = meta?.replaces,
            stepUp = meta?.stepUp ?: false,
            subject = meta?.subject,
        )
    }

    companion object {
        fun from(c: TrackerComment): ItemCommentEntity {
            fun snap(s: TrackerItem.StatusSnapshot?): Snap? =
                s?.let { Snap(it.state?.wire, it.resolution?.wire, it.awaiting?.wire) }
            val hasButtons = c.actions.isNotEmpty() || c.chosenAction != null || c.action != null || c.replyTo != null ||
                c.multiSelect || c.chosenActions.isNotEmpty() || c.selected.isNotEmpty()
            val hasAuthor = c.deviceName != null || c.convoID != null || c.convoTitle != null ||
                c.contributor != null || c.attribution != null
            val meta = if (c.statusFrom != null || c.statusTo != null || hasButtons || hasAuthor || c.replaces != null ||
                c.stepUp || c.subject != null
            ) {
                MatronJson.encodeToString(
                    Meta.serializer(),
                    Meta(
                        snap(c.statusFrom), snap(c.statusTo),
                        actions = c.actions.takeIf { it.isNotEmpty() }, chosen = c.chosenAction,
                        multiSelect = c.multiSelect.takeIf { it },
                        chosenAll = c.chosenActions.takeIf { it.isNotEmpty() },
                        action = c.action, replyTo = c.replyTo,
                        selected = c.selected.takeIf { it.isNotEmpty() },
                        deviceName = c.deviceName, convoID = c.convoID, convoTitle = c.convoTitle,
                        contributorName = c.contributor?.name, contributorVia = c.contributor?.via?.wire,
                        attribution = c.attribution,
                        replaces = c.replaces,
                        stepUp = if (c.stepUp) true else null,
                        subject = c.subject,
                    ),
                )
            } else {
                null
            }
            return ItemCommentEntity(
                id = c.id, itemID = c.itemID, author = c.author.wire, deviceID = c.deviceID, kind = c.kind.wire,
                body = c.body,
                attachmentsJson = MatronJson.encodeToString(ListSerializer(TrackerAttachment.serializer()), c.attachments),
                metaJson = meta, createdAt = c.createdAt.toEpochMilli(),
            )
        }
    }
}

/// One tracker write made offline (or still in flight): a comment on an
/// existing item (`op = "comment"`, [itemID] set) or a brand-new item
/// (`op = "create"`, [itemID] null). Drained by `ItemsSync` whenever the
/// connection is running, with [localID] as the request's Idempotency-Key
/// so at-least-once resends are dedup-safe. Like the text [OutboxEntity],
/// rows survive the `snapshot_required` mirror wipe and are cleared only at
/// sign-out.
///
/// [rejectedReason] is set when the journal refused the row outright (a 4xx
/// that is not about the session): the words shown under the failed reply.
/// A rejected row stays in the thread but is no longer drained — it goes
/// again only when the user retries it, or leaves when they discard it.
@Entity(tableName = "item_outbox")
data class ItemOutboxEntity(
    @PrimaryKey @ColumnInfo(name = "local_id") val localID: String,
    @ColumnInfo(name = "item_id") val itemID: String?,
    val op: String,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    val attempts: Int,
    @ColumnInfo(name = "last_error") val lastError: String?,
    @ColumnInfo(name = "rejected_reason") val rejectedReason: String? = null,
) {
    val isRejected: Boolean get() = rejectedReason != null

    companion object {
        const val OP_COMMENT = "comment"
        const val OP_CREATE = "create"
    }
}

/// A JSON-list text column, decoded leniently: a value that fails to decode
/// reads as empty rather than poisoning the whole row.
private fun <T> decodeList(raw: String, serializer: kotlinx.serialization.KSerializer<List<T>>): List<T> =
    runCatching { MatronJson.decodeFromString(serializer, raw) }.getOrElse { emptyList() }

// MARK: Missions & milestones (matron-apple GRDB v10)

/// Local mirror of one mission row plus the `GET /missions` list counts,
/// filled from `GET /missions` / `GET /missions/:id` by `MissionsSync` —
/// never from the event log: the `mission`/`milestone` markers are
/// invalidation signals, and the journal omits their titles when they cross
/// the privacy boundary, so a marker is never a source of truth for a name.
/// Column names match matron-apple's `MissionRecord`; `last_milestone_json`
/// holds the wire-shaped `last_milestone` object as text, like the other
/// JSON columns here.
@Entity(
    tableName = "mission",
    indices = [Index("state", "last_milestone_at"), Index("origin_convo_id")],
)
data class MissionEntity(
    @PrimaryKey val id: String,
    val num: Int,
    val state: String,
    val title: String,
    val body: String,
    @ColumnInfo(name = "close_summary") val closeSummary: String?,
    @ColumnInfo(name = "closed_by") val closedBy: String?,
    @ColumnInfo(name = "closed_over_open_items") val closedOverOpenItems: Int,
    @ColumnInfo(name = "origin_convo_id") val originConvoID: String,
    @ColumnInfo(name = "origin_device_id") val originDeviceID: Long,
    @ColumnInfo(name = "created_by") val createdBy: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "last_milestone_at") val lastMilestoneAt: Long?,
    @ColumnInfo(name = "closed_at") val closedAt: Long?,
    @ColumnInfo(name = "open_items") val openItems: Int,
    @ColumnInfo(name = "needs_you") val needsYou: Int,
    @ColumnInfo(name = "conversation_count") val conversationCount: Int,
    @ColumnInfo(name = "milestone_count") val milestoneCount: Int,
    @ColumnInfo(name = "last_milestone_json") val lastMilestoneJson: String?,
    /// The mission's optional short name (v12); rows cached before v12 read
    /// `null` until the next list or detail fetch fills it in.
    val name: String? = null,
    /// The mission's status and the contributor who set it (v17); rows
    /// cached before v17 read null until their next fetch.
    val status: String? = null,
    @ColumnInfo(name = "status_contributor") val statusContributor: String? = null,
    /// The project the mission is filed in and its number (v22); rows cached
    /// before v22 read null until their next fetch.
    @ColumnInfo(name = "project_id") val projectID: String? = null,
    @ColumnInfo(name = "project_num") val projectNum: Int? = null,
) {
    /// Serializable mirror of `MissionLastMilestone` with wire-shaped keys,
    /// so the stored JSON reads the same as the payload it came from.
    @Serializable
    private data class LastMilestone(
        val num: Int,
        val title: String,
        val kind: String,
        @kotlinx.serialization.SerialName("created_at") val createdAt: Long,
    )

    fun toMission(): Mission {
        val last = lastMilestoneJson
            ?.let { runCatching { MatronJson.decodeFromString(LastMilestone.serializer(), it) }.getOrNull() }
            ?.let { l ->
                val kind = MilestoneKind.fromWire(l.kind) ?: return@let null
                MissionLastMilestone(num = l.num, title = l.title, kind = kind, createdAt = Instant.ofEpochMilli(l.createdAt))
            }
        return Mission(
            id = id, num = num, state = MissionState.fromWire(state) ?: MissionState.OPEN, title = title, name = name, body = body,
            closeSummary = closeSummary, closedBy = ItemAuthor.fromWire(closedBy), closedOverOpenItems = closedOverOpenItems,
            originConvoID = originConvoID, originDeviceID = originDeviceID,
            createdBy = ItemAuthor.fromWire(createdBy) ?: ItemAuthor.AGENT,
            createdAt = Instant.ofEpochMilli(createdAt), updatedAt = Instant.ofEpochMilli(updatedAt),
            lastMilestoneAt = lastMilestoneAt?.let(Instant::ofEpochMilli), closedAt = closedAt?.let(Instant::ofEpochMilli),
            openItems = openItems, needsYou = needsYou, conversationCount = conversationCount,
            milestoneCount = milestoneCount, lastMilestone = last,
            status = status, statusContributor = statusContributor,
            projectID = projectID, projectNum = projectNum,
        )
    }

    companion object {
        fun from(m: Mission): MissionEntity = MissionEntity(
            id = m.id, num = m.num, state = m.state.wire, title = m.title, name = m.name, body = m.body,
            closeSummary = m.closeSummary, closedBy = m.closedBy?.wire, closedOverOpenItems = m.closedOverOpenItems,
            originConvoID = m.originConvoID, originDeviceID = m.originDeviceID, createdBy = m.createdBy.wire,
            createdAt = m.createdAt.toEpochMilli(), updatedAt = m.updatedAt.toEpochMilli(),
            lastMilestoneAt = m.lastMilestoneAt?.toEpochMilli(), closedAt = m.closedAt?.toEpochMilli(),
            openItems = m.openItems, needsYou = m.needsYou, conversationCount = m.conversationCount,
            milestoneCount = m.milestoneCount,
            status = m.status, statusContributor = m.statusContributor,
            projectID = m.projectID, projectNum = m.projectNum,
            lastMilestoneJson = m.lastMilestone?.let {
                MatronJson.encodeToString(
                    LastMilestone.serializer(),
                    LastMilestone(it.num, it.title, it.kind.wire, it.createdAt.toEpochMilli()),
                )
            },
        )
    }
}

/// One milestone of a mission. `seq` is the anchor — the `milestone` marker
/// event's own seq in `convo_id`.
@Entity(
    tableName = "milestone",
    indices = [Index("mission_id", "created_at"), Index("convo_id", "seq")],
)
data class MilestoneEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "mission_id") val missionID: String,
    val num: Int,
    val kind: String,
    val title: String,
    val body: String,
    @ColumnInfo(name = "convo_id") val convoID: String,
    val seq: Long,
    @ColumnInfo(name = "device_id") val deviceID: Long,
    @ColumnInfo(name = "created_by") val createdBy: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    /// The contributor who posted it (v17); null on everything else.
    @ColumnInfo(name = "contributor_json") val contributorJson: String? = null,
) {
    fun toMilestone(): Milestone = Milestone(
        id = id, missionID = missionID, num = num, kind = MilestoneKind.fromWire(kind) ?: MilestoneKind.PROGRESS,
        title = title, body = body, convoID = convoID, seq = seq, deviceID = deviceID,
        createdBy = ItemAuthor.fromWire(createdBy) ?: ItemAuthor.AGENT, createdAt = Instant.ofEpochMilli(createdAt),
        contributor = Contributor.fromJson(contributorJson?.let(::parseJsonObjectOrNull)),
    )

    companion object {
        fun from(m: Milestone): MilestoneEntity = MilestoneEntity(
            id = m.id, missionID = m.missionID, num = m.num, kind = m.kind.wire, title = m.title, body = m.body,
            convoID = m.convoID, seq = m.seq, deviceID = m.deviceID, createdBy = m.createdBy.wire,
            createdAt = m.createdAt.toEpochMilli(),
            contributorJson = m.contributor?.toJson()?.toString(),
        )
    }
}

/// A conversation belonging to a mission, as `GET /missions/:id` lists it —
/// the authoritative membership list (origin, joined, inherited), which the
/// snapshot never carries.
@Entity(tableName = "mission_conversation", primaryKeys = ["mission_id", "convo_id"])
data class MissionConversationEntity(
    @ColumnInfo(name = "mission_id") val missionID: String,
    @ColumnInfo(name = "convo_id") val convoID: String,
    val title: String,
    val box: String?,
    val state: String,
    @ColumnInfo(name = "auto_title") val autoTitle: String? = null,
) {
    fun toConversation(): MissionConversation =
        MissionConversation(id = convoID, title = title, box = box, state = state, autoTitle = autoTitle)

    companion object {
        fun from(missionID: String, c: MissionConversation): MissionConversationEntity =
            MissionConversationEntity(
                missionID = missionID, convoID = c.id, title = c.title, box = c.box, state = c.state, autoTitle = c.autoTitle,
            )
    }
}
