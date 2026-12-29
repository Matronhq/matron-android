package chat.matron.android.journal

import androidx.room.withTransaction
import chat.matron.android.journal.db.AgentEntity
import chat.matron.android.events.SpawnOutcome
import chat.matron.android.journal.db.ConversationEntity
import chat.matron.android.models.MissionRoom
import chat.matron.android.journal.db.EventEntity
import chat.matron.android.journal.db.ItemCommentEntity
import chat.matron.android.journal.db.ItemEntity
import chat.matron.android.journal.db.ItemOutboxEntity
import chat.matron.android.journal.db.MatronDatabase
import chat.matron.android.journal.db.MediaOutboxEntity
import chat.matron.android.journal.db.MetaEntity
import chat.matron.android.journal.db.MilestoneEntity
import chat.matron.android.journal.db.MissionConversationEntity
import chat.matron.android.journal.db.MissionEntity
import chat.matron.android.journal.db.OutboxEntity
import chat.matron.android.journal.db.SummaryEntryEntity
import chat.matron.android.chat.JournalChatService
import chat.matron.android.chat.SessionTag
import chat.matron.android.models.ItemsScope
import chat.matron.android.models.Milestone
import chat.matron.android.models.Mission
import chat.matron.android.models.MissionConversation
import chat.matron.android.models.MissionState
import chat.matron.android.models.SessionTagInputs
import chat.matron.android.models.TrackerComment
import chat.matron.android.models.TrackerItem
import java.time.Instant
import kotlin.math.max
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject

/// Thrown by the [JournalStore.failApplyForTesting] injection hook to simulate
/// a disk-full / SQLite I/O error without a real failing backend.
class JournalStoreWriteException : Exception("simulated write failure")

/// The two [JournalStore] reads the per-chat media & links browser needs, as
/// an interface so tests fake the store. Port of apple #142's
/// `MediaBrowserStoreReading` (a retroactive protocol conformance there;
/// Kotlin has no retroactive conformance, so [JournalStore] implements it
/// directly).
interface MediaBrowserStoreReading {
    suspend fun attachmentEvents(convoID: String): List<JournalEvent>
    suspend fun linkCandidateEvents(convoID: String): List<JournalEvent>
}

/// Local mirror of the user's journal. The UI reads ONLY this store; the sync
/// engine is the only writer. `cursor` advances inside the same transaction as
/// the event insert — the wedge-proof property. Ported method-for-method from
/// matron-apple's `JournalStore` (GRDB → Room).
///
/// Methods are `suspend` (Room DAO/transaction access is asynchronous), where
/// the Swift originals were synchronous over a serial `DatabaseQueue`.
class JournalStore(
    private val db: MatronDatabase,
    private val ownSender: String,
    /// Where queued attachments' files live. A row's file is deleted with the
    /// row. `null` (hosts that queue no media) deletes rows only.
    val mediaOutboxFiles: MediaOutboxFiles? = null,
) : MediaBrowserStoreReading, MaintenanceSweeping, ItemsStoreReading, TrackerItemNumberReading, MissionsStoreReading,
    ArchiveStoring {
    private val conversationDao = db.conversationDao()
    private val eventDao = db.eventDao()
    private val metaDao = db.metaDao()
    private val outboxDao = db.outboxDao()
    private val mediaOutboxDao = db.mediaOutboxDao()
    private val agentDao = db.agentDao()
    private val summaryEntryDao = db.summaryEntryDao()
    private val itemDao = db.itemDao()
    private val itemCommentDao = db.itemCommentDao()
    private val itemOutboxDao = db.itemOutboxDao()
    private val missionDao = db.missionDao()
    private val milestoneDao = db.milestoneDao()
    private val missionConversationDao = db.missionConversationDao()

    /// Test-only failure injection, checked before the transaction opens so the
    /// cursor is left untouched on a simulated failure — the same shape a real
    /// write failure takes.
    var failApplyForTesting: ((Long) -> Boolean)? = null

    // MARK: Cursor

    /// Own messages stored as history ahead of the replay that confirmed a
    /// queued send there. The replay brings each again, and must not take a
    /// second queued send with the same words for it. One that confirmed
    /// nothing as history (its send was queued after the journal's stamp, by
    /// this device's clock) is still confirmed by the replay.
    private val historyConfirmedSeqs: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    suspend fun cursor(): Long = metaDao.value(CURSOR_KEY)?.toLongOrNull() ?: 0

    // MARK: Sync scope
    //
    // What the [SyncScope.FOR_YOU] scope needs from the mirror (protocol
    // "Sync scope"): the replay's closing `cursor` frame, and a record of how
    // far each conversation is complete, since most conversations' events no
    // longer arrive as they happen.
    //
    // The record: every conversation is complete up to `for_you_since`, the
    // cursor when this device stopped mirroring everything. A conversation
    // fetched since then is complete up to its own `synced_seq:<id>`. Both
    // live in `meta`, so [wipe] clears them with everything else.

    /// Moves the cursor forward to [seq], never back.
    suspend fun advanceCursor(seq: Long) {
        db.withTransaction {
            val current = metaDao.value(CURSOR_KEY)?.toLongOrNull() ?: 0
            if (seq > current) metaDao.upsert(MetaEntity(CURSOR_KEY, seq.toString()))
        }
    }

    /// The cursor when this device last switched to [SyncScope.FOR_YOU], or
    /// `null` when it has not since the mirror was last reset.
    suspend fun forYouSince(): Long? = metaDao.value(FOR_YOU_SINCE_KEY)?.toLongOrNull()

    /// Records the switch to [SyncScope.FOR_YOU]. Kept as it is if already
    /// set: the mirror stopped being complete at the first switch, not a
    /// later one.
    suspend fun markForYouStart() {
        db.withTransaction {
            if (metaDao.value(FOR_YOU_SINCE_KEY) != null) return@withTransaction
            val cursor = metaDao.value(CURSOR_KEY)?.toLongOrNull() ?: 0
            metaDao.upsert(MetaEntity(FOR_YOU_SINCE_KEY, cursor.toString()))
        }
    }

    /// How far [convoID] is known to be complete: its own record, else the
    /// switch point, else nothing (an empty mirror is complete up to 0).
    suspend fun syncedSeq(convoID: String): Long =
        metaDao.value(syncedSeqKey(convoID))?.toLongOrNull() ?: forYouSince() ?: 0

    /// Records that [convoID] is complete up to [seq], never moving back.
    suspend fun setSyncedSeq(convoID: String, seq: Long) {
        db.withTransaction { raiseSyncedSeq(convoID, seq) }
    }

    private suspend fun raiseSyncedSeq(convoID: String, seq: Long) {
        val key = syncedSeqKey(convoID)
        val current = metaDao.value(key)?.toLongOrNull()
        if (seq > (current ?: -1)) metaDao.upsert(MetaEntity(key, seq.toString()))
    }

    /// Lands a conversation's newest events, fetched because it was opened.
    ///
    /// With [reachesSyncedSeq] false they did not reach back to what the
    /// mirror already held, so the stored events older than them are cut off
    /// from the present by a gap. Those are dropped in the same transaction:
    /// an open timeline must never show them next to the new ones as if
    /// nothing came between. Scrolling back fetches them again from the
    /// journal (`paginateBackward` pages below the oldest stored event).
    ///
    /// Returns the seqs dropped, for the search index.
    suspend fun insertConversationTail(
        events: List<JournalEvent>,
        convoID: String,
        reachesSyncedSeq: Boolean,
        now: Long = System.currentTimeMillis(),
    ): List<Long> {
        val sorted = events.filter { it.convoID == convoID }.sortedBy { it.seq }
        val oldest = sorted.firstOrNull()?.seq ?: return emptyList()
        val newest = sorted.last().seq
        return confirmingSends { confirmedHere -> db.withTransaction {
            val dropped = if (reachesSyncedSeq) emptyList() else eventDao.seqsBefore(convoID, oldest)
            if (dropped.isNotEmpty()) {
                eventDao.deleteBefore(convoID, oldest)
                summaryEntryDao.deleteBefore(convoID, oldest)
            }
            // Nested: Room joins the open transaction.
            insertHistoryInTransaction(sorted, now, onlyIf = null, confirmedHere)
            raiseSyncedSeq(convoID, newest)
            // The chat list row learns what the fetch found: most of these
            // events never came down the socket, so nothing else moved it.
            // Its session state and read marker come from the newest stored
            // ones (a live frame newer than the fetch wins), and unread is
            // counted again against that marker.
            var convo = conversationDao.byId(convoID)
            if (convo != null) {
                val status = eventDao.newestMessageEvent(convoID, listOf(JournalEventType.SESSION_STATUS))
                    ?.toJournalEvent()?.payload?.stringOrNull("state")
                val marker = eventDao.newestMessageEvent(convoID, listOf(JournalEventType.READ_MARKER))
                    ?.toJournalEvent()?.payload?.longOrNull("up_to_seq") ?: 0
                val read = max(convo.readUpToSeq, marker)
                convo = convo.copy(
                    sessionState = status ?: convo.sessionState,
                    readUpToSeq = read,
                    unreadCount = recountUnread(convoID, read),
                )
                conversationDao.upsert(convo)
            }
            // The preview follows the newest stored message: when that is
            // one this fetch brought, the row's preview predates it. (Not
            // decided from `last_seq`, which a live bookkeeping frame can
            // move without touching the preview.)
            if (convo != null) {
                var updated = convo.copy(lastSeq = max(convo.lastSeq, newest))
                val newestMessage = eventDao.newestMessageEvent(convoID, JournalEventType.MESSAGE_TYPES)
                    ?.seq?.let { seq -> sorted.lastOrNull { it.seq == seq } }
                if (newestMessage != null) {
                    val stored = tombstonedForStorage(newestMessage, now)
                    updated = updated.copy(
                        snippet = snippet(newestMessage),
                        lastMessageType = newestMessage.type,
                        expiredSnippet = expiredSnippet(newestMessage.type, stored.payload),
                        lastActivityTS = max(convo.lastActivityTS ?: 0, newestMessage.ts.toEpochMilli()),
                    )
                }
                if (updated != convo) conversationDao.upsert(updated)
            }
            dropped
        } }
    }

    // MARK: Snapshot

    suspend fun applyColdSnapshot(convos: List<ConvoSummaryDTO>, headSeq: Long) {
        db.withTransaction {
            for (c in convos) upsertSummary(c, resetLocalState = true)
            metaDao.upsert(MetaEntity(CURSOR_KEY, headSeq.toString()))
        }
    }

    /// [adoptUnread]: take the journal's unread counts. A device on the
    /// [SyncScope.FOR_YOU] scope never sees most messages arrive, so its own
    /// count would stay at zero for every conversation it has not opened.
    ///
    /// [readMarksAtRequest]: each conversation's read marker when the
    /// snapshot was asked for ([readMarks]). A conversation read since then
    /// keeps its own count: the snapshot's predates the read. [keepUnread]
    /// names conversations whose count is never taken (the chat on screen).
    suspend fun refreshSummaries(
        convos: List<ConvoSummaryDTO>,
        adoptUnread: Boolean = false,
        readMarksAtRequest: Map<String, Long>? = null,
        keepUnread: Set<String> = emptySet(),
    ) {
        db.withTransaction {
            for (c in convos) {
                upsertSummary(
                    c, resetLocalState = false, adoptUnread = adoptUnread && c.id !in keepUnread,
                    readMarkAtRequest = readMarksAtRequest?.let { it[c.id] ?: NO_READ_MARK },
                )
            }
        }
    }

    private suspend fun upsertSummary(
        c: ConvoSummaryDTO,
        resetLocalState: Boolean,
        adoptUnread: Boolean = false,
        readMarkAtRequest: Long? = null,
    ) {
        val existing = conversationDao.byId(c.id)
        if (existing != null) {
            var updated = existing.copy(title = c.title, sessionState = c.sessionState)
            // parent_convo_id is immutable once known: set only when this row
            // doesn't have one yet, never repointed or cleared.
            if (updated.parentConvoID == null && c.parentConvoID != null) {
                updated = updated.copy(parentConvoID = c.parentConvoID)
            }
            // Absent means "this server/row doesn't say", never "clear it" —
            // same discipline as parent_convo_id. Unlike parent, a PRESENT
            // value always wins: ownership legitimately moves between boxes.
            if (c.agentDeviceID != null) {
                updated = updated.copy(agentDeviceID = c.agentDeviceID)
            }
            // Same absent-never-clears rule: only a present membership array
            // replaces the stored one (a dissolved room's snapshot omits the
            // key, and the last-known chips are still the right tags).
            if (c.participants != null) {
                updated = updated.copy(participants = ConversationEntity.encodeParticipants(c.participants))
            }
            if (c.participantConvos != null) {
                updated = updated.copy(participantConvos = ConversationEntity.encodeParticipantConvos(c.participantConvos))
            }
            if (c.lastSeq > updated.lastSeq) {
                updated = updated.copy(lastSeq = c.lastSeq, snippet = c.snippet)
                // The wire snippet may now describe an event this mirror has
                // not seen, while `last_message_type` / `expired_snippet`
                // still describe the previous local newest message — and the
                // read path trusts only those columns (Bugbot, #73). The
                // snapshot carries no event type, so the row keeps derived
                // columns only when the wire snippet provably came from the
                // local newest message-type event: [snippet] is a byte-exact
                // mirror of the server's `snippetOf`, so equality is that
                // proof (server frames after it were bookkeeping). Otherwise
                // the columns read as unknown and the wire snippet shows
                // verbatim — never a stale `$ command` over a newer text, and
                // never a fresh live log left un-hidden past its TTL by an
                // older row's columns — until the newer event lands through
                // `applyJournal` or `insertHistory`, both of which recompute.
                // (A server-side TTL already stubs a >24 h live log's wire
                // snippet to `$ command`, so that case displays correctly
                // even before the event arrives.)
                val newest = eventDao.newestMessageEvent(c.id, JournalEventType.MESSAGE_TYPES)?.toJournalEvent()
                val wireSnippetIsLocalNewest = newest != null && snippet(newest) == c.snippet
                updated = updated.copy(
                    lastMessageType = if (wireSnippetIsLocalNewest) newest?.type else null,
                    expiredSnippet = if (wireSnippetIsLocalNewest) expiredSnippet(newest!!.type, newest.payload) else null,
                )
            }
            // Monotonic max so a stale snapshot can't roll a fresher live-frame
            // timestamp backwards; a missing last_ts leaves it alone.
            val ts = c.lastTS
            if (ts != null && ts > (updated.lastActivityTS ?: 0)) {
                updated = updated.copy(lastActivityTS = ts)
            }
            val unread = c.unreadCount
            val readSinceRequest = when (readMarkAtRequest) {
                null -> false
                // No row at the request: one a read created since has a marker.
                NO_READ_MARK -> existing.readUpToSeq != 0L
                else -> readMarkAtRequest != existing.readUpToSeq
            }
            if (adoptUnread && unread != null && !readSinceRequest) updated = updated.copy(unreadCount = unread)
            conversationDao.upsert(updated)
        } else {
            conversationDao.upsert(
                ConversationEntity(
                    id = c.id, title = c.title, sessionState = c.sessionState,
                    lastSeq = c.lastSeq, snippet = c.snippet, createdAt = c.createdAt,
                    lastActivityTS = c.lastTS, muted = false, hidden = false,
                    readUpToSeq = if (resetLocalState) c.lastSeq else 0,
                    // An open chat's newest events can be stored ahead of the
                    // replay before the conversation has a row, and the replay
                    // does not count an event that is already stored: a row
                    // made here counts them.
                    unreadCount = when {
                        adoptUnread -> c.unreadCount ?: 0
                        resetLocalState -> 0
                        else -> recountUnread(c.id, 0)
                    },
                    parentConvoID = c.parentConvoID,
                    agentDeviceID = c.agentDeviceID,
                    participants = c.participants?.let(ConversationEntity::encodeParticipants),
                    participantConvos = c.participantConvos?.let(ConversationEntity::encodeParticipantConvos),
                    // A new row takes the snapshot's word, so a fresh device
                    // never flashes an archived conversation in the list. An
                    // existing row's archive state is the archive feed's
                    // alone ([ArchiveSync]): a snapshot fetched before an
                    // Archive the user just tapped would otherwise undo it.
                    archivedAt = c.archivedAt,
                )
            )
        }
    }

    // MARK: Journal apply

    /// Applies one journal frame inside a single transaction. Returns `false`
    /// (a no-op) when `seq <= cursor` (a duplicate/replayed frame); otherwise
    /// inserts the event, updates the conversation summary, advances the cursor,
    /// and returns `true`. `now` (epoch ms) is the clock the insert-time
    /// tombstone rules run against — injectable for tests only.
    suspend fun applyJournal(event: JournalEvent, now: Long = System.currentTimeMillis()): Boolean {
        if (failApplyForTesting?.invoke(event.seq) == true) throw JournalStoreWriteException()
        return removingConfirmedMediaFiles { db.withTransaction { applyOneInTransaction(event, now) } }
    }

    /// Applies a reconnect-replay batch inside ONE transaction (port of
    /// matron-apple #85): a catch-up burst previously committed — and
    /// re-triggered every Room observer — once per frame, making history
    /// load O(backlog) transactions. Returns the events actually applied
    /// (duplicates with `seq <= cursor` are skipped, same as [applyJournal])
    /// so the caller can index exactly those for search. A write failure
    /// mid-batch rolls the WHOLE batch back, leaving the cursor untouched —
    /// the same reconnect-from-cursor recovery shape as the per-frame path.
    suspend fun applyJournalBatch(
        events: List<JournalEvent>,
        now: Long = System.currentTimeMillis(),
    ): List<JournalEvent> {
        if (events.isEmpty()) return emptyList()
        return removingConfirmedMediaFiles {
            db.withTransaction {
                events.filter { event ->
                    if (failApplyForTesting?.invoke(event.seq) == true) throw JournalStoreWriteException()
                    applyOneInTransaction(event, now)
                }
            }
        }
    }

    /// Per-event apply body shared by [applyJournal] and [applyJournalBatch].
    /// MUST be called inside an open transaction.
    private suspend fun applyOneInTransaction(event: JournalEvent, now: Long): Boolean {
        val current = metaDao.value(CURSOR_KEY)?.toLongOrNull() ?: 0
        if (event.seq <= current) return false
        // Stored tombstoned when it is already past a cutoff — see
        // [tombstonedForStorage]. The derived columns below read `stored`
        // so they describe what is on disk.
        val stored = tombstonedForStorage(event, now)
        // Already stored when an open chat's newest events were fetched ahead
        // of the replay ([insertHistory]), which counted it as unread then:
        // it must not be counted twice.
        val entity = EventEntity.from(stored)
        val alreadyStored = eventDao.insertIgnoreReturningRow(entity) == -1L
        if (alreadyStored) eventDao.insertReplace(entity)
        SummaryEntryEntity.from(event)?.let { summaryEntryDao.insertIgnore(it) }

        val existing = conversationDao.byId(event.convoID)
        var convo = existing ?: ConversationEntity(
            id = event.convoID, title = "", sessionState = SessionState.RUNNING, lastSeq = 0,
            snippet = "", createdAt = event.ts.toEpochMilli(), lastActivityTS = null,
            muted = false, hidden = false, readUpToSeq = 0, unreadCount = 0, parentConvoID = null,
        )

        convo = convo.copy(lastSeq = max(convo.lastSeq, event.seq))
        // Only real message traffic counts as "activity" for the chat
        // list's timestamp; bookkeeping frames (read_marker, session_status,
        // convo_meta) must not fake aliveness. lastSeq still tracks every
        // frame (mirrors the server's last_seq for snapshot ordering).
        //
        // The item marker's old-client `fallback_for` text twin deliberately
        // counts here like any text (spec "Old-client fallback": unread and
        // snippet follow the server; Apple's store does the same): it is the
        // signal that an agent filed a question while the chat was closed,
        // and the inline marker card (#72) is what the reader then sees.
        if (event.type in JournalEventType.MESSAGE_TYPES) {
            convo = convo.copy(lastActivityTS = event.ts.toEpochMilli())
        }

        val payload = stored.payload
        when {
            event.type == JournalEventType.CONVO_META -> {
                payload.stringOrNull("title")?.takeIf { it.isNotEmpty() }?.let {
                    convo = convo.copy(title = it)
                }
                // Learn the parent linkage once; immutable, never cleared by
                // a later meta that omits it.
                if (convo.parentConvoID == null) {
                    payload.stringOrNull("parent_convo_id")?.takeIf { it.isNotEmpty() }?.let {
                        convo = convo.copy(parentConvoID = it)
                    }
                }
                // Which box owns this conversation, learned live so a
                // brand-new convo chips immediately. Re-pointed freely: a
                // session resumed on another box changes owner.
                payload.longOrNull("agent_device_id")?.let {
                    convo = convo.copy(agentDeviceID = it)
                }
                // Room membership, learned live so a room re-chips the
                // moment an agent joins or leaves (the journal fans a
                // membership-only convo_meta). Present replaces wholesale;
                // absent (a plain rename meta) leaves the stored set alone.
                payload.longArrayOrNull("participants")?.let {
                    convo = convo.copy(participants = ConversationEntity.encodeParticipants(it))
                }
                // The room's participant conversations, learned the same
                // way: present replaces, absent leaves the stored list.
                payload.stringArrayOrNull("participant_convos")?.let {
                    convo = convo.copy(participantConvos = ConversationEntity.encodeParticipantConvos(it))
                }
            }
            event.type == JournalEventType.SESSION_STATUS -> {
                payload.stringOrNull("state")?.let { convo = convo.copy(sessionState = it) }
            }
            event.type == JournalEventType.READ_MARKER -> {
                // All read_markers are the user's own (other devices included).
                val upTo = payload.longOrNull("up_to_seq") ?: 0
                val newRead = max(convo.readUpToSeq, upTo)
                convo = convo.copy(
                    readUpToSeq = newRead,
                    unreadCount = recountUnread(convo.id, newRead),
                )
            }
            event.type in JournalEventType.MESSAGE_TYPES -> {
                // `snippet` is computed from the ORIGINAL wire payload, never
                // the stored (possibly tombstoned) one: a message that expires
                // later keeps its `conversation.snippet` exactly as written —
                // the purge no longer rewrites it — and relies on
                // [applyReadTimeSnippetTTL] to hide it at read time for the
                // one type that TTL covers (`tool_output`). A message that
                // arrives ALREADY past its cutoff must behave identically
                // (in-place-expiry parity), not freeze the `[diff]`
                // placeholder [snippet]'s default case produces for a type it
                // has no case for. The two columns DO come from the stored
                // payload — they describe what's actually on disk, which is
                // what the read-time TTL substitutes in.
                convo = convo.copy(
                    snippet = snippet(event),
                    lastMessageType = event.type,
                    expiredSnippet = expiredSnippet(event.type, payload),
                )
                // A silent event is shown and never counted (protocol "Silent
                // events"); [recountUnread] leaves it out too.
                if (!alreadyStored && event.sender != ownSender && event.seq > convo.readUpToSeq &&
                    !JournalEventType.isSilent(event.payload)
                ) {
                    convo = convo.copy(unreadCount = convo.unreadCount + 1)
                }
                // A message brings an archived conversation back, as the
                // journal does in the same transaction (protocol "Archived
                // conversations"), so a missed `archive` frame loses
                // nothing. Only one newer than the archive: a replayed older
                // message must not undo it. Sub-chats are left as they are.
                val archivedAt = convo.archivedAt
                if (convo.parentConvoID == null && archivedAt != null && event.ts.toEpochMilli() > archivedAt) {
                    convo = convo.copy(archivedAt = null, historyPurgedAt = null)
                    clearPurgeMarks(convo.id)
                }
            }
        }
        // Events stored ahead of the replay before this row existed were
        // never counted ([insertHistory] counts only for a row that is
        // there), and are not counted as the replay brings them: count what
        // is stored, this event included.
        if (existing == null) convo = convo.copy(unreadCount = recountUnread(convo.id, convo.readUpToSeq))
        conversationDao.upsert(convo)
        metaDao.upsert(MetaEntity(CURSOR_KEY, event.seq.toString()))
        // Delivery confirmation for the offline outbox, in the SAME
        // transaction as the row insert: an own-text frame is a queued send
        // landing (body-match is the only signal — the server strips
        // idem_key from broadcast rows). Doing it here rather than as a
        // follow-up write means the confirming row and its outbox delete
        // commit or fail together, so a relaunch can never show a durable
        // duplicate echo beside the delivered message.
        // An item marker's `fallback_for` text twin is journal-authored under
        // the writer's sender, never a queued send — it must not confirm one.
        // Not when the same event already confirmed one as history.
        // Read, not removed: this transaction can still roll back, and the
        // replay then brings the event again.
        val confirmedAsHistory = alreadyStored && event.seq in historyConfirmedSeqs
        if (!confirmedAsHistory && event.sender == ownSender && event.type == JournalEventType.TEXT &&
            !event.isItemFallbackText()
        ) {
            event.body()?.let { deleteFirstMatchingInTransaction(event.convoID, it) }
        }
        // The same for a queued attachment: the own file or image event
        // carrying its upload is that send landing.
        if (!confirmedAsHistory && event.isOwnMedia()) {
            event.payload.stringOrNull("blob_ref")?.let { confirmMediaInTransaction(event.convoID, it) }
        }
        return true
    }

    private fun JournalEvent.isOwnMedia(): Boolean =
        sender == ownSender && (type == JournalEventType.FILE || type == JournalEventType.IMAGE)

    // MARK: History

    /// `now` (epoch ms) is the clock the insert-time tombstone rules run
    /// against — injectable for tests only.
    /// [insertHistory] for a page read below [expectedOldest] (scrolling
    /// back), in one transaction with the check that the conversation's
    /// oldest stored event is still that one. `false` when it moved (an
    /// opened chat's For you only fetch dropped the older rows meanwhile, so
    /// the page would land below a gap): nothing is written.
    suspend fun insertHistoryIfOldestIs(
        convoID: String,
        expectedOldest: Long?,
        events: List<JournalEvent>,
        now: Long = System.currentTimeMillis(),
    ): Boolean = confirmingSends { confirmedHere ->
        db.withTransaction {
            if (eventDao.minSeq(convoID) != expectedOldest) return@withTransaction false
            insertHistoryInTransaction(events, now, onlyIf = null, confirmedHere)
            true
        }
    }

    /// Each conversation's read marker (see [refreshSummaries]).
    suspend fun readMarks(): Map<String, Long> = eventDao.readMarks().associate { it.id to it.readUpToSeq }

    /// [onlyIf] is asked inside the transaction, and nothing is written (and
    /// false is returned) when it says no: a caller whose rows answer a question that a wipe or a
    /// later fetch may have overtaken checks that here, where neither can
    /// land between the check and the write.
    suspend fun insertHistory(
        events: List<JournalEvent>,
        now: Long = System.currentTimeMillis(),
        onlyIf: (() -> Boolean)? = null,
    ): Boolean = confirmingSends { insertHistoryInTransaction(events, now, onlyIf, it) }

    /// Runs [block], the outermost transaction of a history write, handing it
    /// the list [insertHistoryInTransaction] notes confirmed sends in. What a
    /// transaction doesn't cover waits for its end: a failure undoes the
    /// outbox deletes, so it takes back the [historyConfirmedSeqs] too, and
    /// the confirmed attachments' files are deleted only after a commit.
    private suspend fun <T> confirmingSends(block: suspend (confirmedHere: MutableList<Long>) -> T): T {
        val confirmedHere = mutableListOf<Long>()
        try {
            return removingConfirmedMediaFiles { block(confirmedHere) }
        } catch (e: Throwable) {
            historyConfirmedSeqs.removeAll(confirmedHere.toSet())
            throw e
        }
    }

    private suspend fun insertHistoryInTransaction(
        events: List<JournalEvent>,
        now: Long,
        onlyIf: (() -> Boolean)?,
        confirmedHere: MutableList<Long>,
    ): Boolean {
        var written = false
        db.withTransaction {
            if (onlyIf != null && !onlyIf()) return@withTransaction
            written = true
            // Only events stored by this call confirm a send below: one
            // already stored did so when it landed, and fetching it again (a
            // For you only chat opened twice) must not take a different,
            // still-failed send with the same text.
            val inserted = mutableListOf<JournalEvent>()
            for (e in events) {
                if (eventDao.insertIgnoreReturningRow(EventEntity.from(tombstonedForStorage(e, now))) != -1L) inserted += e
                SummaryEntryEntity.from(e)?.let { summaryEntryDao.insertIgnore(it) }
            }
            // A post-snapshot refill can contain the frames that confirm
            // pre-wipe outbox sends: applyColdSnapshot jumps the cursor past
            // them, so applyJournal will never see them again and the rows
            // would re-flush (idem-dedup'd, so invisibly) on every reconnect
            // forever (bugbot "Post-snapshot outbox never confirms"). Run the
            // same confirmation-delete here, timestamp-guarded so genuinely
            // old history can't eat a fresh queued send.
            for (e in inserted) {
                if (e.isOwnMedia()) {
                    val confirmed = e.payload.stringOrNull("blob_ref")?.let {
                        confirmMediaInTransaction(e.convoID, it, journaledAtMs = e.ts.toEpochMilli())
                    }
                    if (confirmed != null) {
                        confirmedHere += e.seq
                        historyConfirmedSeqs.add(e.seq)
                    }
                    continue
                }
                if (e.sender != ownSender || e.type != JournalEventType.TEXT || e.isItemFallbackText()) continue
                val confirmed = e.body()?.let {
                    deleteFirstMatchingInTransaction(e.convoID, it, journaledAtMs = e.ts.toEpochMilli())
                }
                if (confirmed != null) {
                    confirmedHere += e.seq
                    historyConfirmedSeqs.add(e.seq)
                }
            }
            // Paginated rows can include unread messages (e.g. the refill after
            // a snapshot_required wipe). Live applyJournal counts unread
            // incrementally; recount here so the list doesn't under-report.
            //
            // Backfilled rows can also become a conversation's newest
            // message-type event without moving `last_seq`, so the two TTL
            // columns are recomputed in the same pass — one indexed lookup
            // per touched conversation, exactly like the recount (see
            // [historyColumns] for the row whose columns are unknown).
            for (convoID in events.map { it.convoID }.toSet()) {
                val convo = conversationDao.byId(convoID) ?: continue
                val columns = historyColumns(convo)
                conversationDao.upsert(
                    convo.copy(
                        unreadCount = recountUnread(convoID, convo.readUpToSeq),
                        lastMessageType = columns.first,
                        expiredSnippet = columns.second,
                    )
                )
            }
        }
        return written
    }

    // MARK: Reads

    /// `now` (epoch ms) is injectable for tests; production callers take the
    /// wall clock so every read reflects the current time (read-time TTL).
    suspend fun conversations(now: Long = System.currentTimeMillis()): List<ConversationEntity> =
        conversationDao.visibleTopLevel().map { applyReadTimeSnippetTTL(it, now) }

    /// Every conversation id, most recent activity first — the search
    /// backfill sweep's walk order (see [chat.matron.android.search.SearchBackfillCoordinator]).
    suspend fun allConversationIDs(): List<String> = conversationDao.allConversationIDs()

    suspend fun children(parentConvoID: String): List<ConversationEntity> =
        conversationDao.children(parentConvoID)

    suspend fun parentConvoID(convoID: String): String? = conversationDao.parentConvoID(convoID)

    /// Live parent linkage: emits again when convo_meta / a snapshot upsert
    /// teaches the mirror that [convoID] is a subagent child. Immutable once
    /// set, so consumers only ever see null → parent, never a repoint.
    fun parentConvoIDFlow(convoID: String): Flow<String?> =
        conversationDao.parentConvoIDFlow(convoID).distinctUntilChanged()

    /// Live durable turn state for one conversation — "running" flipped at turn
    /// start, "waiting"/"done" at turn end, via the `session_status` frames the
    /// mirror already applies. Unlike the ephemeral activity indicator (deduped
    /// by the bridge, swept after 30s quiet) this covers the WHOLE turn, so
    /// it can carry always-on affordances like the floating stop button. A row
    /// not yet mirrored reads as [SessionState.DONE] (nothing running).
    fun sessionStateFlow(convoID: String): Flow<String> =
        conversationDao.sessionStateFlow(convoID)
            .map { it ?: SessionState.DONE }
            .distinctUntilChanged()

    /// The answers stored for [convoID] after [afterSeq] (a prompt's own
    /// seq): what a queued answer checks before it is sent again.
    suspend fun promptRepliesAfter(convoID: String, afterSeq: Long): List<JournalEvent> =
        eventDao.ofTypeAfter(convoID, JournalEventType.PROMPT_REPLY, afterSeq).map { it.toJournalEvent() }

    suspend fun events(convoID: String): List<JournalEvent> =
        eventDao.forConversation(convoID).map { it.toJournalEvent() }

    /// One conversation by id, or null when this device has never seen it.
    /// (Port of matron-apple's `conversation(id:)`, added for the box-name
    /// resolution tests — the list reads go through [conversations].)
    suspend fun conversation(id: String): ConversationEntity? = conversationDao.byId(id)
    /// `image`/`file` events for one conversation, newest first — the
    /// media & links browser's Media and Files tabs. Reads the full local
    /// history: the timeline's 120-row window cannot see older attachments.
    /// Port of apple #142's `attachmentEvents`.
    override suspend fun attachmentEvents(convoID: String): List<JournalEvent> =
        eventDao.ofTypesNewestFirst(convoID, listOf(JournalEventType.IMAGE, JournalEventType.FILE))
            .map { it.toJournalEvent() }

    /// `text` events that plausibly contain a URL, newest first — a cheap
    /// SQL prefilter; precise extraction happens in Kotlin (`LinkExtractor`).
    /// Port of apple #142's `linkCandidateEvents`.
    override suspend fun linkCandidateEvents(convoID: String): List<JournalEvent> =
        eventDao.textEventsContainingNewestFirst(convoID, "http").map { it.toJournalEvent() }

    suspend fun conversationExists(convoID: String): Boolean = conversationDao.exists(convoID)

    /// TOC entries for one conversation, newest first — the summaries sheet's
    /// one-shot read. Port of the Apple `summaryEntries(convoID:)`.
    suspend fun summaryEntries(convoID: String): List<SummaryEntryEntity> =
        summaryEntryDao.forConversation(convoID)

    suspend fun minSeq(convoID: String): Long? = eventDao.minSeq(convoID)

    suspend fun maxSeq(convoID: String): Long? = eventDao.maxSeq(convoID)

    /// Seq of the newest message the user themself sent in [convoID] — a
    /// `text`, `image` or `file` row from [ownSender] — or null when they
    /// never wrote there. The chat view's "jump to my last message" control
    /// lands on it (apple #202, item #60). Skips the journal's `fallback_for`
    /// text mirrors of item markers: those carry the user's sender but were
    /// never typed. The mirror check reads the payload in Kotlin rather than
    /// via `json_extract` (the Apple original's reason is a BLOB column; here
    /// it keeps the query free of the JSON1 extension), so the scan walks own
    /// rows newest-first in batches until it finds a real message or runs out
    /// (CodeRabbit, apple #202: a fixed cut-off could be exhausted by mirrors
    /// alone).
    suspend fun newestOwnMessageSeq(convoID: String): Long? {
        var before = Long.MAX_VALUE
        while (true) {
            val batch = eventDao.ownMessagesBeforeNewestFirst(
                convoID, ownSender, OWN_MESSAGE_TYPES, before, OWN_MESSAGE_SCAN_BATCH,
            )
            batch.firstOrNull { row ->
                (parseJsonObjectOrNull(row.payload) ?: JsonObject(emptyMap()))["fallback_for"] == null
            }?.let { return it.seq }
            if (batch.size < OWN_MESSAGE_SCAN_BATCH) return null
            before = batch.last().seq
        }
    }

    suspend fun setMuted(muted: Boolean, convoID: String) = conversationDao.setMuted(muted, convoID)

    // MARK: Archive (journal protocol "Archived conversations")

    /// The archive feed's cursor, or `null` when this device has not synced
    /// the archive with the journal yet. [wipe] clears it with the rest of
    /// `meta`, so a re-bootstrapped mirror asks for the whole set again.
    override suspend fun archiveSince(): Long? = metaDao.value(ARCHIVE_SINCE_KEY)?.toLongOrNull()

    /// Stores the cursor. Only ever moves it forward.
    override suspend fun setArchiveSince(at: Long) {
        db.withTransaction { advanceArchiveSince(at, creating = true) }
    }

    private suspend fun advanceArchiveSince(at: Long, creating: Boolean) {
        val current = archiveSince()
        if (current == null && !creating) return
        if (at <= (current ?: -1)) return
        metaDao.upsert(MetaEntity(ARCHIVE_SINCE_KEY, at.toString()))
    }

    /// The user's Archive (`archived`, stamped [now]) or Unarchive. A row
    /// already in that state is left as it is, so archiving twice keeps the
    /// first time.
    override suspend fun setArchived(convoIDs: List<String>, archived: Boolean, now: Long) {
        if (convoIDs.isEmpty()) return
        db.withTransaction {
            for (id in convoIDs) writeArchive(id, if (archived) now else null, keepEarlier = true)
        }
    }

    /// Changes from the journal's archive feed, in order, and the cursor
    /// moved to [advancingSinceTo] once they are saved — only when one is
    /// stored already (the first sync stores it after its carry-over, see
    /// [ArchiveSync]). Conversations this device does not have are skipped.
    override suspend fun applyArchiveChanges(changes: List<ArchiveChange>, advancingSinceTo: Long?) {
        db.withTransaction {
            for (change in changes) writeArchive(change.convoID, change.archivedAt, keepEarlier = false)
            if (advancingSinceTo != null) advanceArchiveSince(advancingSinceTo, creating = false)
        }
    }

    /// The first sync's adoption of the journal's set: each conversation the
    /// journal reports ends in the journal's final state, and what is
    /// archived only here (the journal says nothing about it) stays
    /// archived. Returns those local-only ids, for the caller to send to the
    /// journal.
    override suspend fun adoptArchiveSet(changes: List<ArchiveChange>): List<String> = db.withTransaction {
        val final = LinkedHashMap<String, Long?>()
        for (change in changes) final[change.convoID] = change.archivedAt
        for ((id, archivedAt) in final.toSortedMap()) writeArchive(id, archivedAt, keepEarlier = false)
        conversationDao.archivedTopLevelIDs().filter { it !in final }
    }

    /// An unarchive also clears the purge marks of the conversation and its
    /// sub-chats: archived again later, it is purged again in its turn, and
    /// search backfill may index it meanwhile.
    private suspend fun writeArchive(convoID: String, archivedAt: Long?, keepEarlier: Boolean) {
        if (archivedAt != null) conversationDao.archive(convoID, archivedAt, keepEarlier)
        else if (conversationDao.unarchive(convoID) > 0) clearPurgeMarks(convoID)
    }

    private suspend fun clearPurgeMarks(convoID: String) {
        withSubChats(listOf(convoID)).chunked(SQL_VARIABLE_CHUNK).forEach { conversationDao.clearHistoryPurged(it) }
    }

    /// Each conversation's archive state as it stands, with the purge marks
    /// of it and its sub-chats: what [restoreArchiveStates] puts back when
    /// the journal refuses a change.
    override suspend fun archiveStates(convoIDs: List<String>): Map<String, ArchiveState> = db.withTransaction {
        convoIDs.associateWith { id ->
            val rooms = withSubChats(listOf(id))
            ArchiveState(conversationDao.archivedAt(id), rooms.associateWith { conversationDao.historyPurgedAt(it) })
        }
    }

    override suspend fun restoreArchiveStates(states: Map<String, ArchiveState>) {
        db.withTransaction {
            for ((id, state) in states) {
                conversationDao.setArchivedAt(id, state.archivedAt)
                for ((room, purgedAt) in state.purgedAt) conversationDao.setHistoryPurgedAt(room, purgedAt)
            }
        }
    }

    /// Live Archived list, newest activity first, with the same read-time
    /// tool-output TTL as [conversationsFlow].
    fun archivedConversationsFlow(now: () -> Long = { System.currentTimeMillis() }): Flow<List<ConversationEntity>> =
        conversationDao.archivedTopLevelFlow().map { list -> list.map { applyReadTimeSnippetTTL(it, now()) } }

    // MARK: Purging long-archived history

    /// Top-level conversations archived for longer than
    /// [ARCHIVED_HISTORY_RETENTION_MS] whose history is still stored, oldest
    /// archive first.
    override suspend fun archivedHistoryPurgeCandidates(now: Long): List<String> =
        conversationDao.archivedHistoryPurgeCandidates(now - ARCHIVED_HISTORY_RETENTION_MS)

    /// Drops the stored events of [convoIDs] and of their sub-chats, at any
    /// depth, and stamps `history_purged_at`. The conversation rows, their
    /// summaries and the tracker cache stay: the lists still show them, and
    /// opening one pages its history back from the journal
    /// (`JournalTimelineService.paginateBackward` finds no local rows and
    /// asks the server). A conversation no longer archived by the time its
    /// chunk runs is skipped, and so is one with a room in [keeping] (open on
    /// screen). Runs in chunks, one transaction each, each
    /// adding its rooms to the search rows still to remove
    /// ([pendingSearchRoomPurges]). Returns the rooms whose events went.
    override suspend fun purgeArchivedHistory(convoIDs: List<String>, now: Long, keeping: Set<String>): List<String> {
        val purged = mutableListOf<String>()
        for (chunk in convoIDs.chunked(ARCHIVE_PURGE_CHUNK_SIZE)) {
            currentCoroutineContext().ensureActive()
            db.withTransaction {
                // A conversation with any room of its tree open on screen
                // waits for a later pass.
                val trees = conversationDao.stillPurgeable(chunk)
                    .map { withSubChats(listOf(it)) }
                    .filter { tree -> tree.none { it in keeping } }
                if (trees.isEmpty()) return@withTransaction
                val rooms = trees.flatten()
                rooms.chunked(SQL_VARIABLE_CHUNK).forEach { eventDao.deleteForConversations(it) }
                // Sub-chats are marked too, so search backfill skips them.
                rooms.chunked(SQL_VARIABLE_CHUNK).forEach { conversationDao.markHistoryPurged(it, now) }
                val pending = readPendingSearchRoomPurges()
                writePendingSearchRoomPurges(pending + rooms.filter { it !in pending })
                purged += rooms
            }
        }
        return purged
    }

    private suspend fun withSubChats(convoIDs: List<String>): List<String> {
        val all = convoIDs.toMutableList()
        val seen = convoIDs.toMutableSet()
        var frontier = convoIDs
        while (frontier.isNotEmpty()) {
            frontier = frontier.chunked(SQL_VARIABLE_CHUNK)
                .flatMap { conversationDao.childIDs(it) }
                .filter { seen.add(it) }
            all += frontier
        }
        return all
    }

    /// Rooms whose events a purge dropped and whose search rows have not
    /// been removed yet.
    override suspend fun pendingSearchRoomPurges(): List<String> = readPendingSearchRoomPurges()

    /// The search rows of [rooms] are gone.
    override suspend fun clearPendingSearchRoomPurges(rooms: List<String>) {
        val done = rooms.toSet()
        db.withTransaction { writePendingSearchRoomPurges(readPendingSearchRoomPurges().filter { it !in done }) }
    }

    private suspend fun readPendingSearchRoomPurges(): List<String> {
        val raw = metaDao.value(ARCHIVE_SEARCH_PURGE_KEY) ?: return emptyList()
        return runCatching { MatronJson.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrElse { emptyList() }
    }

    private suspend fun writePendingSearchRoomPurges(rooms: List<String>) {
        if (rooms.isEmpty()) {
            metaDao.delete(ARCHIVE_SEARCH_PURGE_KEY)
        } else {
            metaDao.upsert(MetaEntity(ARCHIVE_SEARCH_PURGE_KEY, MatronJson.encodeToString(ListSerializer(String.serializer()), rooms)))
        }
    }

    /// Inserts a placeholder conversation row for a convo id learned
    /// out-of-band (a `start` RPC answer that beat the convo's first journal
    /// frame). Never touches an existing row.
    suspend fun ensureConversation(id: String, title: String, now: Long = System.currentTimeMillis()) {
        db.withTransaction {
            if (conversationDao.byId(id) != null) return@withTransaction
            conversationDao.upsert(
                ConversationEntity(
                    id = id, title = title, sessionState = SessionState.RUNNING, lastSeq = 0,
                    snippet = "", createdAt = now, lastActivityTS = now, muted = false,
                    hidden = false, readUpToSeq = 0, unreadCount = 0, parentConvoID = null,
                )
            )
        }
    }

    /// Clears the journal mirror (events, conversations, cursor) but NOT the
    /// outbox: this runs on `snapshot_required` (replay gap too large), and a
    /// mirror wipe must not eat the user's unsent messages. Sign-out calls
    /// [wipeOutbox] separately.
    suspend fun wipe() {
        db.withTransaction { wipeInTransaction() }
        historyConfirmedSeqs.clear()
    }

    /// Replaces the whole mirror with a fresh snapshot in ONE transaction:
    /// what [wipe] clears goes and the snapshot's conversations, cursor and
    /// agent roster come in together, so a reader never sees an empty
    /// mirror, and a failure part-way leaves the old one exactly as it was.
    /// The caller fetches the snapshot first; with no snapshot there is
    /// nothing to call this with, and the old data stays. Like [wipe], the
    /// outboxes are kept.
    suspend fun replaceWithSnapshot(convos: List<ConvoSummaryDTO>, headSeq: Long, agents: List<AgentDTO>?) {
        db.withTransaction {
            wipeInTransaction()
            for (c in convos) upsertSummary(c, resetLocalState = true)
            metaDao.upsert(MetaEntity(CURSOR_KEY, headSeq.toString()))
            replaceAgents(agents)
        }
        // Only once the swap has committed: after a rollback the old events
        // are still there, and so must be what is known about them.
        historyConfirmedSeqs.clear()
    }

    private suspend fun wipeInTransaction() {
        eventDao.deleteAll()
        conversationDao.deleteAll()
        metaDao.deleteAll()
        summaryEntryDao.deleteAll()
        // The roster goes too: a `snapshot_required` re-snapshot refills it
        // in the same pass, and a server that predates `agents` must not
        // keep stale box names holding chips (and the ≥2-boxes gate) open
        // against an otherwise-empty mirror (Bugbot, #38).
        agentDao.deleteAll()
        // The tracker cache goes with the mirror (the next refresh is a
        // full fetch — `meta` above took the per-scope watermarks with
        // it), but `item_outbox` stays: a replay-gap wipe must not eat a
        // reply written offline any more than a queued text message.
        itemCommentDao.deleteAll()
        itemDao.deleteAll()
        // Mission cache — same rule as the tracker cache above; one
        // bootstrap later, `GET /missions` refills it.
        wipeMissionTables()
    }

    // MARK: Read markers owed

    /// Remembers that [convoID] was read up to [upToSeq] while there was no
    /// connection to say so. Kept in `meta`, so it survives a relaunch; only
    /// the furthest read per conversation is kept.
    suspend fun oweReadMarker(convoID: String, upToSeq: Long) {
        db.withTransaction {
            val key = READ_OWED_PREFIX + convoID
            val owed = metaDao.value(key)?.toLongOrNull() ?: 0L
            if (upToSeq > owed) metaDao.upsert(MetaEntity(key, upToSeq.toString()))
        }
    }

    /// Every read marker still to be sent: conversation to sequence.
    suspend fun owedReadMarkers(): Map<String, Long> =
        metaDao.withPrefix(READ_OWED_PREFIX).mapNotNull { row ->
            row.value.toLongOrNull()?.let { row.key.removePrefix(READ_OWED_PREFIX) to it }
        }.toMap()

    /// The marker for [convoID] went out up to [upToSeq]; a later read made
    /// meanwhile stays owed.
    suspend fun clearOwedReadMarker(convoID: String, upToSeq: Long) {
        db.withTransaction {
            val key = READ_OWED_PREFIX + convoID
            val owed = metaDao.value(key)?.toLongOrNull() ?: return@withTransaction
            if (owed <= upToSeq) metaDao.delete(key)
        }
    }

    // MARK: Outbox

    /// Enqueues one unsent text message. Idempotent on [localID] so a retry
    /// racing the original insert can't duplicate the row.
    suspend fun outboxInsert(localID: String, convoID: String, body: String, now: Long = System.currentTimeMillis()) {
        outboxDao.insertIgnore(
            OutboxEntity(
                localID = localID, convoID = convoID, body = body, createdAt = now,
                state = OutboxEntity.STATE_QUEUED, attempts = 0, lastError = null,
            )
        )
    }

    /// Every queued row across all conversations, oldest first — the flush
    /// order. Failed rows are excluded: they only move again via an explicit
    /// user retry ([outboxRequeue]).
    suspend fun outboxPending(): List<OutboxEntity> = outboxDao.pending()

    /// All outbox rows for one conversation (queued AND failed), oldest first —
    /// what the timeline renders as pending/failed echoes.
    suspend fun outboxRows(convoID: String): List<OutboxEntity> = outboxDao.forConversation(convoID)

    suspend fun outboxRow(localID: String): OutboxEntity? = outboxDao.row(localID)

    suspend fun outboxMarkAttempt(localID: String) = outboxDao.markAttempt(localID)

    suspend fun outboxMarkFailed(localID: String, error: String?) = outboxDao.markFailed(localID, error)

    /// Puts a failed row back in the flush set (tap-to-retry).
    suspend fun outboxRequeue(localID: String) = outboxDao.requeue(localID)

    suspend fun outboxDelete(localID: String) = outboxDao.delete(localID)

    /// Delivery confirmation: an own-text journal frame with [body] landed for
    /// [convoID] — delete the OLDEST attempted row with that body and return
    /// its `localID` (null when nothing matches). The server strips the
    /// idem_key from broadcast rows, so body-match is the only signal (mirrors
    /// the echo-suppression heuristic in `JournalTimelineService`). Only rows
    /// with `attempts > 0` qualify: a never-sent row can't be the one the frame
    /// confirms — deleting it would silently eat a message that never went out
    /// (e.g. the same text sent from another device). Queued rows are preferred
    /// over failed ones ("prefer a pending echo so a delivered copy's ack can't
    /// retire an undelivered one — but when only a failed copy matches, this
    /// own-row IS its successful retry landing").
    ///
    /// [applyJournal] runs the same deletion INSIDE its own transaction so a
    /// confirming row and its outbox delete commit atomically. This public
    /// wrapper remains for tests and non-transactional callers.
    suspend fun outboxDeleteFirstMatching(convoID: String, body: String): String? =
        db.withTransaction { deleteFirstMatchingInTransaction(convoID, body) }

    /// [journaledAtMs] (the confirming event's server timestamp), when given,
    /// restricts candidates to rows created at or before it: a history event
    /// can only confirm a send that already existed when the server journaled
    /// it, so an OLD identical message replayed by pagination can't delete a
    /// fresh queued send.
    private suspend fun deleteFirstMatchingInTransaction(
        convoID: String,
        body: String,
        journaledAtMs: Long? = null,
    ): String? {
        val candidates = outboxDao.matching(convoID, body)
            .filter { journaledAtMs == null || it.createdAt <= journaledAtMs }
        val row = candidates.firstOrNull { it.state == OutboxEntity.STATE_QUEUED }
            ?: candidates.firstOrNull()
            ?: return null
        outboxDao.delete(row.localID)
        return row.localID
    }

    /// Sign-out hygiene: the next account on this database file must not
    /// inherit (or send) the previous user's queued messages — tracker
    /// comments and creates included.
    suspend fun wipeOutbox() {
        db.withTransaction {
            outboxDao.deleteAll()
            itemOutboxDao.deleteAll()
            mediaOutboxDao.deleteAll()
        }
        mediaOutboxFiles?.removeAll()
    }

    // MARK: Media outbox

    /// Files of rows removed inside a transaction, deleted once it is over
    /// (see [removingConfirmedMediaFiles]).
    private val removedMediaFiles: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /// Runs [block] (the outermost transaction, which may confirm queued attachments), then
    /// deletes the files of the rows it removed. A file is deleted only when
    /// no row names it any more, so a transaction that rolled back keeps its
    /// files.
    private suspend fun <T> removingConfirmedMediaFiles(block: suspend () -> T): T {
        try {
            return block()
        } finally {
            if (removedMediaFiles.isNotEmpty()) {
                val names = removedMediaFiles.toList()
                removedMediaFiles.removeAll(names.toSet())
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    val stillQueued = runCatching { mediaOutboxDao.files().toSet() }.getOrNull()
                    if (stillQueued != null) names.filter { it !in stillQueued }.forEach { mediaOutboxFiles?.remove(it) }
                }
            }
        }
    }

    /// Enqueues the attachments of one message, in one transaction.
    /// Idempotent on `local_id`.
    suspend fun mediaOutboxInsert(rows: List<MediaOutboxEntity>) = mediaOutboxDao.insertAllIgnore(rows)

    /// Every queued attachment across all conversations, oldest first.
    suspend fun mediaOutboxPending(): List<MediaOutboxEntity> = mediaOutboxDao.pending()

    suspend fun mediaOutboxRow(localID: String): MediaOutboxEntity? = mediaOutboxDao.row(localID)

    suspend fun mediaOutboxSetBlobRef(localID: String, blobRef: String) = mediaOutboxDao.setBlobRef(localID, blobRef)

    suspend fun mediaOutboxMarkAttempt(localID: String) = mediaOutboxDao.markAttempt(localID)

    suspend fun mediaOutboxMarkFailed(localID: String, error: String?) = mediaOutboxDao.markFailed(localID, error)

    suspend fun mediaOutboxRequeue(localID: String) = mediaOutboxDao.requeue(localID)

    /// Removes a row and its file (the user discarded the send).
    suspend fun mediaOutboxDelete(localID: String) {
        val row = mediaOutboxDao.row(localID) ?: return
        mediaOutboxDao.delete(localID)
        mediaOutboxFiles?.remove(row.file)
    }

    /// The names of the files queued rows still need.
    suspend fun mediaOutboxFileNames(): Set<String> = mediaOutboxDao.files().toSet()

    /// Delivery confirmation: the own file or image event carrying [blobRef]
    /// has been stored, so the row that sent that upload is done. Only a row
    /// that has been written to a socket qualifies. With [journaledAtMs] (an
    /// event that came back through history rather than live), only a row
    /// created at or before it: an old event can't confirm a newer send.
    private suspend fun confirmMediaInTransaction(
        convoID: String,
        blobRef: String,
        journaledAtMs: Long? = null,
    ): String? {
        val row = mediaOutboxDao.matching(convoID, blobRef)
            .firstOrNull { journaledAtMs == null || it.createdAt <= journaledAtMs }
            ?: return null
        mediaOutboxDao.delete(row.localID)
        removedMediaFiles.add(row.file)
        return row.localID
    }

    /// [confirmMediaInTransaction] in a transaction of its own, for tests.
    suspend fun mediaOutboxConfirm(convoID: String, blobRef: String): String? =
        removingConfirmedMediaFiles { db.withTransaction { confirmMediaInTransaction(convoID, blobRef) } }

    /// Live stream of one conversation's queued and failed attachments,
    /// oldest first. The timeline draws them as pending bubbles.
    fun mediaOutboxFlow(convoID: String): Flow<List<MediaOutboxEntity>> = mediaOutboxDao.forConversationFlow(convoID)

    // MARK: Task & decision tracker
    //
    // Tracker cache (spec 2026-09-08-items-tracker-apps, task 4). Filled from
    // GET /items responses (ItemsSync), never from the event log — the `item`
    // marker event is only an invalidation signal. Ported from matron-apple's
    // `JournalStore+Items.swift`.

    suspend fun upsertItems(items: List<TrackerItem>) {
        if (items.isEmpty()) return
        itemDao.upsertAll(items.map(ItemEntity::from))
    }

    suspend fun replaceComments(itemID: String, comments: List<TrackerComment>) {
        db.withTransaction {
            itemCommentDao.deleteForItem(itemID)
            itemCommentDao.upsertAll(comments.map(ItemCommentEntity::from))
        }
    }

    /// Idempotent upsert for one or more comments — unlike [replaceComments],
    /// this does NOT delete existing rows for the affected item(s) first. Used
    /// by `ItemsSync`'s outbox drain to keep a just-posted reply visible
    /// locally the instant the server accepts it, without waiting on (or being
    /// erased by) the coalesced `refreshItem` GET that follows.
    suspend fun insertComments(comments: List<TrackerComment>) {
        if (comments.isEmpty()) return
        itemCommentDao.upsertAll(comments.map(ItemCommentEntity::from))
    }

    suspend fun item(id: String): TrackerItem? = itemDao.byId(id)?.toItem()

    /// Lookup by the human-facing item NUMBER (`#65`) rather than its id —
    /// what a tapped `[#65](matron://item/65)` link has to resolve. `null`
    /// when this device has never synced that item; `TrackerItemLinkResolver`
    /// turns that into one refresh and then a "not on this device yet"
    /// alert, never a navigation change.
    override suspend fun item(num: Int): TrackerItem? = itemDao.byNum(num)?.toItem()

    suspend fun items(scope: ItemsScope): List<TrackerItem> = when (scope) {
        ItemsScope.All -> itemDao.all()
        is ItemsScope.Convo -> itemDao.forConversation(scope.id)
    }.map { it.toItem() }

    override fun itemsFlow(scope: ItemsScope): Flow<List<TrackerItem>> = when (scope) {
        ItemsScope.All -> itemDao.allFlow()
        is ItemsScope.Convo -> itemDao.forConversationFlow(scope.id)
    }.map { list -> list.map { it.toItem() } }.distinctUntilChanged()

    override fun itemOwnerSessionStateFlow(convoID: String): Flow<String?> =
        conversationDao.sessionStateFlow(convoID).distinctUntilChanged()

    override fun consentEventsFlow(convoID: String): Flow<List<JournalEvent>> =
        eventDao.ofTypesFlow(convoID, listOf(JournalEventType.PERMISSION_REQUEST, JournalEventType.SPAWN_OUTCOME))
            .distinctUntilChanged().map { list -> list.map { it.toJournalEvent() } }
    override fun queuedReleaseEventsFlow(convoID: String): Flow<List<JournalEvent>> =
        eventDao.queuedReleaseFlow(convoID).distinctUntilChanged().map { list -> list.map { it.toJournalEvent() } }

    override fun itemFlow(id: String): Flow<TrackerItem?> =
        itemDao.byIdFlow(id).map { it?.toItem() }.distinctUntilChanged()

    /// One-shot read of an item's thread, in the same order as [commentsFlow].
    override suspend fun comments(itemID: String): List<TrackerComment> =
        itemCommentDao.forItem(itemID).map { it.toComment() }

    override fun commentsFlow(itemID: String): Flow<List<TrackerComment>> =
        itemCommentDao.forItemFlow(itemID).map { list -> list.map { it.toComment() } }.distinctUntilChanged()

    override fun knownConversationIDsFlow(ids: Set<String>): Flow<Set<String>> =
        if (ids.isEmpty()) flowOf(emptySet())
        else conversationDao.knownIDsFlow(ids).map { it.toSet() }.distinctUntilChanged()

    /// Origin-convo-id → count of open items awaiting the user, live. Feeds
    /// `ChatSummary.needsUserCount` (apple #187): the journal has no such
    /// endpoint, so the badge is app-local and derived from the tracker
    /// cache. Conversations with nothing awaiting the user are absent.
    fun needsUserCountsFlow(): Flow<Map<String, Int>> =
        itemDao.needsUserCountsFlow().map { rows -> rows.associate { it.convoID to it.count } }.distinctUntilChanged()

    /// `meta` key for the per-scope refresh watermark. A shared GLOBAL
    /// `MAX(updated_at)` watermark was wrong on two counts — a `.convo`
    /// refresh using it could skip older items of a convo that had never
    /// been fetched before, and a mid-pagination failure would still leave
    /// whatever partial rows DID land, so a "read MAX from the table"
    /// watermark silently believed it was caught up past a gap it never
    /// actually fetched. Each scope gets its own persisted key, advanced by
    /// `ItemsSync.refresh` only after a full, successful pagination run.
    private fun itemsWatermarkKey(scope: ItemsScope): String = when (scope) {
        ItemsScope.All -> ITEMS_WATERMARK_ALL_KEY
        is ItemsScope.Convo -> "$ITEMS_WATERMARK_CONVO_PREFIX${scope.id}"
    }

    /// The persisted refresh watermark for this scope, or `null` if it has
    /// never completed a full pagination run (⇒ the next refresh is a full fetch).
    suspend fun itemsWatermark(scope: ItemsScope): Instant? =
        metaDao.value(itemsWatermarkKey(scope))?.toLongOrNull()?.let(Instant::ofEpochMilli)

    suspend fun setItemsWatermark(value: Instant, scope: ItemsScope) =
        metaDao.upsert(MetaEntity(itemsWatermarkKey(scope), value.toEpochMilli().toString()))

    suspend fun itemOutboxInsert(row: ItemOutboxEntity) = itemOutboxDao.insertIgnore(row)

    /// Several rows in one transaction (the parts of one reply).
    suspend fun itemOutboxInsertAll(rows: List<ItemOutboxEntity>) = itemOutboxDao.insertAllIgnore(rows)

    /// The rows the drain sends — every queued row the journal has not refused.
    suspend fun itemOutboxPending(): List<ItemOutboxEntity> = itemOutboxDao.pending()

    suspend fun itemOutboxRow(localID: String): ItemOutboxEntity? = itemOutboxDao.row(localID)

    suspend fun itemOutboxMarkRejected(localID: String, reason: String) = itemOutboxDao.markRejected(localID, reason)

    suspend fun itemOutboxClearRejection(localID: String) = itemOutboxDao.clearRejection(localID)

    /// Deletes a row only while it is refused; `false` when it was not (gone,
    /// or queued to send).
    suspend fun itemOutboxDeleteRejected(localID: String): Boolean = itemOutboxDao.deleteRejected(localID) > 0

    /// Swaps a refused row for [rows] (the same reply re-split into parts the
    /// journal will take) in one transaction.
    suspend fun itemOutboxReplace(localID: String, rows: List<ItemOutboxEntity>) {
        db.withTransaction {
            itemOutboxDao.delete(localID)
            itemOutboxDao.insertAllIgnore(rows)
        }
    }

    override suspend fun itemOutboxRows(itemID: String): List<ItemOutboxEntity> = itemOutboxDao.forItem(itemID)

    override fun itemOutboxFlow(itemID: String): Flow<List<ItemOutboxEntity>> = itemOutboxDao.forItemFlow(itemID)

    override fun itemOutboxCreatesFlow(): Flow<List<ItemOutboxEntity>> = itemOutboxDao.createsFlow()
    override fun itemOutboxCommentsFlow(): Flow<List<ItemOutboxEntity>> = itemOutboxDao.commentsFlow()

    suspend fun itemOutboxMarkAttempt(localID: String, error: String?) = itemOutboxDao.markAttempt(localID, error)

    /// The rows behind a send that did not get through are waiting too.
    suspend fun itemOutboxMarkUntriedWaiting(error: String) = itemOutboxDao.markUntriedWaiting(error)

    suspend fun itemOutboxDelete(localID: String) = itemOutboxDao.delete(localID)

    /// One transaction for a drained outbox row: the server's item (and
    /// comment, for replies) lands in the same write that removes the pending
    /// row, so the flows never show the item in the "Pending" section and its
    /// real section for one tick.
    suspend fun commitOutboxResult(item: TrackerItem, comment: TrackerComment? = null, deletingLocalID: String) {
        db.withTransaction {
            itemDao.upsertAll(listOf(ItemEntity.from(item)))
            if (comment != null) {
                itemCommentDao.upsertAll(listOf(ItemCommentEntity.from(comment)))
                // A landed tap on a comment's button: mark that comment's
                // choice in the same write. The pending row that drew it as
                // chosen goes below, and the refetch that would bring the
                // journal's `chosen_action` down can fail.
                // A multi-select answer marks every label it ticked.
                val asked = comment.replyTo
                val labels = comment.answerLabels
                if (asked != null && labels.isNotEmpty()) {
                    itemCommentDao.forItem(comment.itemID).firstOrNull { it.id == asked }?.toComment()
                        ?.takeIf { it.actions.containsAll(labels) }
                        ?.let {
                            val marked = it.copy(chosenAction = labels.first(), chosenActions = labels)
                            itemCommentDao.upsertAll(listOf(ItemCommentEntity.from(marked)))
                        }
                }
            }
            itemOutboxDao.delete(deletingLocalID)
        }
    }

    /// Clears the whole tracker cache AND its outbox — the sign-out path
    /// (`wipe()`, the replay-gap path, clears the cache but keeps the outbox).
    suspend fun wipeItems() {
        db.withTransaction {
            itemCommentDao.deleteAll()
            itemDao.deleteAll()
            itemOutboxDao.deleteAll()
            // The cache is gone, so any persisted refresh watermark is stale
            // too — clearing it forces the next refresh to be a full fetch.
            metaDao.deleteWithPrefix(ITEMS_WATERMARK_PREFIX)
        }
    }

    /// `"<box name> · <title>"` when a conversation has a known, non-empty
    /// agent box name, else the title alone. The one place this formatting
    /// happens, so the list rows and the item-detail origin button can never
    /// drift apart on separator or fallback rule.
    private fun originLabel(title: String, agentName: String?): String =
        if (agentName.isNullOrEmpty()) title else "$agentName \u00B7 $title"

    /// Every conversation's origin label, keyed by id: feeds the "All" scope's
    /// origin captions. Rows with an empty (not yet set) title are omitted so
    /// a miss reads the same whether the conversation is unknown or just
    /// untitled — the list's "Another chat" fallback covers both.
    suspend fun conversationOriginLabels(): Map<String, String> =
        conversationDao.originLabelRows()
            .filter { it.title.isNotEmpty() }
            .associate { it.id to originLabel(it.title, it.agentName) }

    /// Same label as [conversationOriginLabels], for one conversation — feeds
    /// the item-detail origin button. `null` when unknown or untitled.
    suspend fun conversationOriginLabel(id: String): String? =
        conversationDao.originLabelRow(id)?.takeIf { it.title.isNotEmpty() }?.let { originLabel(it.title, it.agentName) }

    // MARK: Missions & milestones
    //
    // Mission cache (spec 2026-09-10 missions-milestones). Filled from
    // GET /missions and GET /missions/:id by `MissionsSync` — never from the
    // event log. Ported from matron-apple's `JournalStore+Missions.swift`.

    /// Closed is terminal (protocol: no reopen route, `PATCH` / `join` /
    /// `POST /milestones` all 409 on a closed mission), so an incoming OPEN
    /// row never overwrites a cached CLOSED one: a detail `GET` issued
    /// before a user close but answered after it would otherwise flip the
    /// just-closed mission back to open until the next refresh (Bugbot,
    /// #79 — a window Apple's actor has too). The cached row is kept as is;
    /// the next list refresh carries the closed row with fresh counts.
    suspend fun upsertMissions(missions: List<Mission>) {
        if (missions.isEmpty()) return
        db.withTransaction { upsertMissionsGuarded(missions) }
    }

    private suspend fun upsertMissionsGuarded(missions: List<Mission>) {
        val reopening = missions.filter { it.state == MissionState.OPEN }.map { it.id }
        val closed = if (reopening.isEmpty()) emptySet() else missionDao.closedAmong(reopening).toSet()
        val rows = missions.filter { it.state == MissionState.CLOSED || it.id !in closed }
        if (rows.isNotEmpty()) missionDao.upsertAll(rows.map(MissionEntity::from))
    }

    /// The full-list refresh's write (`MissionsSync.refreshOnce`) IS
    /// authoritative — `GET /missions` always answers with the complete
    /// set — so unlike [upsertMissions] (used by the detail/marker path,
    /// which only ever touches one mission at a time) a mission cached
    /// locally but absent from [missions] no longer exists for this device
    /// and must not linger (CodeRabbit apple #209). One transaction: upsert
    /// the given rows, then delete every cached `mission` row outside that
    /// set along with its dependent cache rows — `milestone` /
    /// `mission_conversation` have no `ON DELETE CASCADE`, so those two
    /// tables are swept explicitly — and clear the mission off any tracker
    /// row still pointing at it, or the item's `#num` badge and the mission
    /// page's item lookup would resolve a dangling id.
    ///
    /// [protectedIDs]: a list `GET` can be in flight when a mission that
    /// didn't exist yet at request time is created and a marker-driven
    /// detail fetch for it completes FIRST — without an exclusion this call
    /// would see that mission absent from [missions] (the response predates
    /// it) and delete the row the detail fetch just wrote. Such an id is
    /// neither deleted NOR upserted: the stale list row must not revert the
    /// fields the detail fetch (or a user close) just wrote either.
    suspend fun replaceMissions(missions: List<Mission>, protectedIDs: Set<String> = emptySet()) {
        db.withTransaction {
            val fresh = missions.filter { it.id !in protectedIDs }
            if (fresh.isNotEmpty()) upsertMissionsGuarded(fresh)
            val keep = missions.map { it.id }.toSet() + protectedIDs
            val stale = missionDao.idsNotIn(keep.toList())
            if (stale.isEmpty()) return@withTransaction
            missionDao.deleteByIds(stale)
            milestoneDao.deleteForMissions(stale)
            missionConversationDao.deleteForMissions(stale)
            itemDao.clearMission(stale)
        }
    }

    suspend fun missions(state: MissionState?): List<Mission> = when (state) {
        MissionState.OPEN -> missionDao.open()
        MissionState.CLOSED -> missionDao.closed()
        null -> missionDao.all()
    }.map { it.toMission() }

    override fun missionsFlow(state: MissionState?): Flow<List<Mission>> = when (state) {
        MissionState.OPEN -> missionDao.openFlow()
        MissionState.CLOSED -> missionDao.closedFlow()
        null -> missionDao.allFlow()
    }.map { list -> list.map { it.toMission() } }.distinctUntilChanged()

    suspend fun mission(id: String): Mission? = missionDao.byId(id)?.toMission()

    /// Lookup by the human-facing `#N`. Numbers are unique across items,
    /// missions and milestones, so at most one row can match.
    suspend fun mission(num: Int): Mission? = missionDao.byNum(num)?.toMission()

    override fun missionFlow(id: String): Flow<Mission?> =
        missionDao.byIdFlow(id).map { it?.toMission() }.distinctUntilChanged()

    /// Wholesale replace for one mission, mirroring [replaceComments]: the
    /// detail fetch is the authority, so a milestone the server no longer
    /// returns (sieved, or the mission repointed) must not linger.
    suspend fun replaceMilestones(missionID: String, milestones: List<Milestone>) {
        db.withTransaction {
            milestoneDao.deleteForMission(missionID)
            milestoneDao.upsertAll(milestones.map(MilestoneEntity::from))
        }
    }

    suspend fun milestones(missionID: String): List<Milestone> = milestoneDao.forMission(missionID).map { it.toMilestone() }

    override fun milestonesFlow(missionID: String): Flow<List<Milestone>> =
        milestoneDao.forMissionFlow(missionID).map { list -> list.map { it.toMilestone() } }.distinctUntilChanged()

    /// The per-conversation view (`GET /milestones?convo=`), newest first.
    suspend fun milestonesForConversation(convoID: String): List<Milestone> = milestoneDao.forConversation(convoID).map { it.toMilestone() }

    suspend fun replaceMissionConversations(missionID: String, conversations: List<MissionConversation>) {
        db.withTransaction {
            missionConversationDao.deleteForMission(missionID)
            missionConversationDao.upsertAll(conversations.map { MissionConversationEntity.from(missionID, it) })
        }
    }

    suspend fun missionConversations(missionID: String): List<MissionConversation> =
        missionConversationDao.forMission(missionID).map { it.toConversation() }

    override fun missionConversationsFlow(missionID: String): Flow<List<MissionConversation>> =
        missionConversationDao.forMissionFlow(missionID).map { list -> list.map { it.toConversation() } }.distinctUntilChanged()

    /// The mission page's open items, awaiting-you first (see `ItemDao.forMission`).
    suspend fun missionItems(missionID: String): List<TrackerItem> = itemDao.forMission(missionID).map { it.toItem() }

    override fun missionItemsFlow(missionID: String): Flow<List<TrackerItem>> =
        itemDao.forMissionFlow(missionID).map { list -> list.map { it.toItem() } }.distinctUntilChanged()

    /// Which mission a conversation belongs to, derived locally — see
    /// `MissionDao.missionIDForConversation`. `null` until the first
    /// missions refresh lands, which is exactly when the title-tap
    /// affordance should appear.
    suspend fun missionID(convoID: String): String? = missionDao.missionIDForConversation(convoID)

    fun missionIDFlow(convoID: String): Flow<String?> =
        missionDao.missionIDForConversationFlow(convoID).distinctUntilChanged()

    /// Derived from reads the store already has: the conversation row, the
    /// box roster ([agentNames]) and the journal-held tag overrides
    /// ([agentTags]) — the latter two hoisted out of the per-conversation
    /// loop. This is the same derivation `JournalChatService.summary` runs
    /// for a chat-list row, including its two gates: a box letter only means
    /// something when the user has two or more boxes, and the session short
    /// is peeled off the stored title by `SessionTag.splitTitle`. Room tags
    /// come from the same `roomTags` rule the chat list uses, so a
    /// multi-agent room renders `A↔B:bc` on the mission page too.
    override suspend fun sessionTags(convoIDs: Set<String>): Map<String, SessionTagInputs> {
        if (convoIDs.isEmpty()) return emptyMap()
        val names = agentNames()
        val letters = SessionTag.boxLetters(names, agentTags())
        val tags = mutableMapOf<String, SessionTagInputs>()
        for (convoID in convoIDs) {
            val record = conversationDao.byId(convoID) ?: continue
            val boxName = JournalChatService.boxName(record, names)
            val boxLetter = if (boxName != null) record.agentDeviceID?.let(letters::get) else null
            val sessionShort = SessionTag.splitTitle(record.title).first
            val room = JournalChatService.roomTags(record, names, letters)
            if (boxLetter == null && sessionShort == null && room.isEmpty()) continue
            tags[convoID] = SessionTagInputs(
                boxLetter = boxLetter, boxName = boxName, sessionShort = sessionShort,
                roomBoxNames = room.map { it.first }, roomBoxShorts = room.map { it.second },
            )
        }
        return tags
    }

    /// Sign-out clear for the mission cache alone. [wipe] clears the same
    /// tables inline — both go through [wipeMissionTables], so "the mission
    /// cache" is defined once.
    suspend fun wipeMissions() {
        db.withTransaction { wipeMissionTables() }
    }

    private suspend fun wipeMissionTables() {
        missionDao.deleteAll()
        milestoneDao.deleteAll()
        missionConversationDao.deleteAll()
    }

    // MARK: Agent roster

    /// Mirrors `GET /snapshot`'s `agents` list. Wholesale replace so a box
    /// revoked server-side stops resolving here too. Presence-aware
    /// (diverging from the Swift original, which ignores an empty list):
    /// `null` means the server predates the field — keep what we have,
    /// wiping would silently drop every chip; an EMPTY list is the server
    /// saying the user has no boxes — clear the roster, or revoking the
    /// last box would leave stale chips forever.
    suspend fun replaceAgents(agents: List<AgentDTO>?) {
        if (agents == null) return
        db.withTransaction {
            // A snapshot from a server predating tags says nothing about
            // them: keep each row's standing letter rather than wiping a
            // migration-seeded one on every snapshot (apple #158).
            val standing = agentDao.all().associate { it.id to it.tagChar }
            agentDao.deleteAll()
            for (a in agents) {
                val tag = if (a.tagCharKnown) a.tagChar else standing[a.id]
                agentDao.upsert(AgentEntity(id = a.id, name = a.name, tagChar = tag))
            }
        }
    }

    /// Applies one live `device_meta` frame: the name always, the tag only
    /// when the frame carried the key. Update-only like [renameAgent].
    suspend fun applyDeviceMeta(id: Long, name: String, tagChar: String?, tagCharKnown: Boolean) =
        agentDao.applyMeta(id, name, tagChar, tagCharKnown)

    /// id → journal-held tag character for every box that has one.
    suspend fun agentTags(): Map<Long, String> =
        agentDao.all().mapNotNull { row -> row.tagChar?.let { row.id to it } }.toMap()

    /// Live roster (names and tags together, in lockstep) — the chat list
    /// derives box letters from both.
    fun agentRosterFlow(): Flow<List<AgentEntity>> = agentDao.allFlow()

    /// Applies one live `device_meta` rename. Update-only, NOT an upsert
    /// (deliberate divergence from matron-apple, which upserts): the frame
    /// carries only `device_id` + `name` and the server fans it out for ANY
    /// device kind, so renaming a phone would otherwise insert a client into
    /// the agent roster and flip the ≥2-boxes chip gate for a single-box
    /// user. An id not in the table is ignored — a genuinely new box gets
    /// its name from the next `agents` snapshot instead.
    suspend fun renameAgent(id: Long, name: String) = agentDao.rename(id, name)

    /// id → name for every known box. The chat list joins against this to
    /// label rows, and its COUNT is the "does this user have ≥2 boxes" gate.
    suspend fun agentNames(): Map<Long, String> = agentDao.all().associate { it.id to it.name }

    /// Live id → name map of the user's agent boxes. Deliberately separate
    /// from [conversationsFlow]: Room's invalidation tracker only re-fires a
    /// Flow for the tables its query reads, and the conversations query never
    /// touches `agent` — so a `device_meta` rename landing mid-session would
    /// otherwise leave every open chip on the old label until some unrelated
    /// conversation write happened to re-fire the list.
    fun agentNamesFlow(): Flow<Map<Long, String>> =
        agentDao.allFlow().map { list -> list.associate { it.id to it.name } }

    // MARK: Observation
    //
    // Room's invalidation-tracker Flows are the ValueObservation analog. Unlike
    // GRDB's ValueObservation, a Room Flow can't error out (no observation
    // failure to self-heal from), so the Apple original's re-subscribe-on-error
    // wrapper is intentionally omitted.

    fun conversationsFlow(now: () -> Long = { System.currentTimeMillis() }): Flow<List<ConversationEntity>> =
        // Fresh now() per emission: a subscriber open a while still gets TTL
        // re-evaluated against current wall time. Re-fires on conversation-table
        // changes (which every meaningful event write also triggers via the
        // summary upsert).
        // The query reads ONLY the `conversation` table: the TTL is pure
        // column logic (see applyReadTimeSnippetTTL), so Room's invalidation
        // tracker re-fires the list for conversation-row writes alone.
        conversationDao.visibleTopLevelFlow().map { list -> list.map { applyReadTimeSnippetTTL(it, now()) } }

    fun childrenFlow(parentConvoID: String): Flow<List<ConversationEntity>> =
        conversationDao.childrenFlow(parentConvoID)

    /// Every room whose participant conversations this device knows, titles
    /// clean (session short and room marker peeled off), deduplicated so an
    /// unrelated conversation write does not re-emit. A chat keeps the ones
    /// it takes part in ([chat.matron.android.models.ConversationRoomsRule]).
    fun roomsFlow(): Flow<List<MissionRoom>> =
        conversationDao.roomsFlow().map { rows -> MissionRoom.fromRows(rows) }.distinctUntilChanged()

    fun eventsFlow(convoID: String): Flow<List<JournalEvent>> =
        eventDao.forConversationFlow(convoID).map { list -> list.map { it.toJournalEvent() } }

    /// The conversation's rows at or after [sinceSeq], observed. Deduplicated:
    /// Room re-fires on every commit touching the table, and most of those
    /// change nothing in this window (apple #171).
    fun eventsFlow(convoID: String, sinceSeq: Long): Flow<List<JournalEvent>> =
        eventDao.forConversationSinceFlow(convoID, sinceSeq)
            .map { list -> list.map { it.toJournalEvent() } }
            .distinctUntilChanged()

    /// Where a tail window of [limit] rows starts: the seq of the [limit]-th
    /// newest row, or 0 when the conversation holds fewer (so the window is
    /// the whole history).
    suspend fun tailWindowStart(convoID: String, limit: Int): Long =
        eventDao.seqAtNewestOffset(convoID, (limit - 1).coerceAtLeast(0)) ?: 0L

    /// Up to [limit] rows strictly older than [beforeSeq], ascending — the
    /// local page a backward paginate reveals before it reaches for the
    /// network.
    suspend fun eventsBefore(convoID: String, beforeSeq: Long, limit: Int): List<JournalEvent> =
        eventDao.beforeSeqNewestFirst(convoID, beforeSeq, limit).asReversed().map { it.toJournalEvent() }

    /// Live stream of one conversation's outbox rows (queued + failed, oldest
    /// first). The timeline renders these as pending/failed echoes; re-fires on
    /// enqueue, state change, and delivery-confirmed delete.
    fun outboxFlow(convoID: String): Flow<List<OutboxEntity>> = outboxDao.forConversationFlow(convoID)

    // MARK: Background maintenance sweeps

    /// Rewrites aged-out `tool_output` payloads to the tombstone shape,
    /// incrementally: everything at or below `meta.snippet_ttl_ts` was
    /// covered by an earlier sweep and is skipped, and the range scan uses
    /// the `event_type_ts` index rather than reading the whole table.
    ///
    /// Same name and signature as the boot-time sweep it replaces — the
    /// difference is that nothing calls it from the composition root at
    /// store creation any more (`JournalMaintenance` owns it, off the launch
    /// path). The first run after the update has no watermark and therefore
    /// scans every tool-output row older than 24 h once, in the background.
    /// `now` (epoch ms) is injectable for tests.
    override suspend fun purgeExpiredToolOutputSnippets(now: Long) {
        sweepTombstones(
            types = listOf(JournalEventType.TOOL_OUTPUT),
            watermarkKey = SNIPPET_TTL_WATERMARK_KEY,
            cutoffMs = now - EventTombstone.TOOL_LOG_TTL_MS,
            now = now,
        )
    }

    /// Local retention (spec §3.4 / §4 decision 1): tool-output and diff
    /// BODIES older than 30 days are tombstoned on this device. The server
    /// still has them; recovering them locally means a wipe + re-sync, which
    /// is the existing `snapshot_required` path.
    ///
    /// Returns every `tool_output`/`diff` seq this pass VISITED inside the
    /// retention range — not just the ones it rewrote. A row the 24 h sweep
    /// already tombstoned is typically a no-op for the 30-day rule, so it
    /// would never appear in a rewrite-only list — but the watermark
    /// guarantees exactly one visit, so this is the caller's one chance to
    /// learn about it. Search retirement runs off its own watermark
    /// ([pendingSearchRetirements]); this return value is reported, not
    /// anyone's only path to the index.
    override suspend fun applyRetention(now: Long): List<Long> =
        sweepTombstones(
            types = listOf(JournalEventType.TOOL_OUTPUT, JournalEventType.DIFF),
            watermarkKey = RETENTION_WATERMARK_KEY,
            cutoffMs = now - EventTombstone.RETENTION_WINDOW_MS,
            now = now,
            returnAllVisited = true,
        )

    /// The shared sweep engine: walk `(type, ts)` forward from the watermark
    /// to [cutoffMs] in chunks of [SWEEP_CHUNK_SIZE] rows per write
    /// transaction (so UI reads interleave), rewrite what [EventTombstone]
    /// changes, then move the watermark to the cutoff.
    ///
    /// Cancellation is observed at chunk boundaries: a cancelled sweep
    /// leaves the chunks already committed (idempotent, durable) and skips
    /// the watermark write, so the next call resumes over the same range.
    /// `JournalMaintenance.stop()` relies on this to await an in-flight pass
    /// instead of waiting one out.
    private suspend fun sweepTombstones(
        types: List<String>,
        watermarkKey: String,
        cutoffMs: Long,
        now: Long,
        returnAllVisited: Boolean = false,
    ): List<Long> {
        val tombstoned = mutableListOf<Long>()
        val visited = mutableListOf<Long>()
        var afterTS = metaDao.value(watermarkKey)?.toLongOrNull() ?: 0L
        // A persisted watermark can sit ABOVE this call's own cutoff (an
        // injected or stepped clock in tests, or a caller stepping `now`
        // backwards). A watermark only certifies the range it was computed
        // against, so treat "past our cutoff" as no coverage for THIS range
        // rather than letting it blind the scan.
        if (afterTS > cutoffMs) afterTS = 0L
        // `Long.MAX_VALUE` on the first page makes the seed behave as
        // `ts > watermark`, so a row exactly at the watermark is not re-swept.
        var afterSeq = Long.MAX_VALUE
        while (true) {
            if (!currentCoroutineContext().isActive) return if (returnAllVisited) visited else tombstoned
            val chunk = db.withTransaction {
                val rows = eventDao.sweepPage(types, cutoffMs, afterTS, afterSeq, SWEEP_CHUNK_SIZE)
                val touched = mutableSetOf<String>()
                for (row in rows) {
                    visited += row.seq
                    val payload = parseJsonObjectOrNull(row.payload) ?: continue
                    val rewritten = EventTombstone.apply(payload, row.type, row.ts, now) ?: continue
                    eventDao.updatePayload(row.seq, rewritten.toString())
                    tombstoned += row.seq
                    touched += row.convoID
                }
                // A tombstoned row can be its conversation's newest message —
                // and a payload that was never a live log had no
                // `expired_snippet` at insert time, so the list would keep
                // showing a body that is no longer on disk. One indexed
                // lookup per touched conversation, and no write at all when
                // the columns already agree (so the chat-list observation
                // does not re-fire for a sweep that changed nothing it shows).
                for (convoID in touched) refreshLastMessageColumns(convoID)
                rows
            }
            val last = chunk.lastOrNull() ?: break
            afterTS = last.ts
            afterSeq = last.seq
        }
        metaDao.upsert(MetaEntity(watermarkKey, cutoffMs.toString()))
        return if (returnAllVisited) visited else tombstoned
    }

    /// Recomputes `last_message_type` / `expired_snippet` for one
    /// conversation, writing only when a value actually changed.
    ///
    /// Skipped for a row whose `last_message_type` is NULL: the columns are
    /// non-null exactly when the row's `snippet` was derived from the local
    /// newest message-type event (`applyJournal`, `insertHistory`), and the
    /// snapshot path clears them when a wire snippet advances the row past
    /// that event. Re-deriving from the local event here would put an old
    /// `$ command` stub back over a newer text preview the sweep knows
    /// nothing about (Bugbot, #73); the next `applyJournal`/`insertHistory`
    /// for that conversation repairs the columns from real rows.
    private suspend fun refreshLastMessageColumns(convoID: String) {
        val convo = conversationDao.byId(convoID) ?: return
        if (convo.lastMessageType == null) return
        val (type, expiredSnippet) = newestMessageColumns(convoID)
        if (convo.lastMessageType == type && convo.expiredSnippet == expiredSnippet) return
        conversationDao.setLastMessageColumns(convoID, type, expiredSnippet)
    }

    /// When the maintenance sweeps last completed a full pass (epoch ms), or
    /// `null` when none has — the Settings › Storage "Last maintenance" row,
    /// and the scheduler's due-check.
    override suspend fun maintenanceLastRun(): Long? = metaDao.value(MAINTENANCE_LAST_RUN_KEY)?.toLongOrNull()

    override suspend fun recordMaintenanceRun(at: Long) = metaDao.upsert(MetaEntity(MAINTENANCE_LAST_RUN_KEY, at.toString()))

    /// `tool_output`/`diff` seqs whose bodies have aged past the retention
    /// window and have not yet been retired from the search index, plus the
    /// cutoff this call actually finished scanning up to.
    ///
    /// A read-only sibling of the retention sweep over the same
    /// `event_type_ts` range and the same 30-day cutoff, but gated on its
    /// own `search_retention_ts` watermark rather than `retention_ts`: the
    /// tombstone sweep runs whether or not a search index is attached, and
    /// sharing one watermark would let a pass with no search silently skip
    /// rows past that nothing ever removed from the index. Paged the same
    /// way so a large backlog doesn't hold one long read.
    ///
    /// On cancellation the returned cutoff is the watermark the scan started
    /// from, so a caller persisting it via [recordSearchRetirement] writes
    /// back exactly what was already there and the next call re-scans the
    /// same, still-outstanding range. (A cutoff derived from the last row
    /// seen is unsafe: a full chunk never proves every same-millisecond
    /// sibling was fetched.)
    override suspend fun pendingSearchRetirements(now: Long): SearchRetirements {
        val cutoffMs = now - EventTombstone.RETENTION_WINDOW_MS
        val types = listOf(JournalEventType.TOOL_OUTPUT, JournalEventType.DIFF)
        var afterTS = metaDao.value(SEARCH_RETENTION_WATERMARK_KEY)?.toLongOrNull() ?: 0L
        if (afterTS > cutoffMs) afterTS = 0L
        val startTS = afterTS
        var afterSeq = Long.MAX_VALUE
        val seqs = mutableListOf<Long>()
        while (true) {
            if (!currentCoroutineContext().isActive) return SearchRetirements(seqs, startTS)
            val chunk = eventDao.sweepPageKeys(types, cutoffMs, afterTS, afterSeq, SWEEP_CHUNK_SIZE)
            val last = chunk.lastOrNull() ?: break
            seqs += chunk.map { it.seq }
            afterTS = last.ts
            afterSeq = last.seq
        }
        return SearchRetirements(seqs, cutoffMs)
    }

    /// Advances the search-retention watermark. Callers must only invoke
    /// this after `SearchService.removeAll` has actually succeeded for the
    /// seqs that came with this cutoff from [pendingSearchRetirements].
    override suspend fun recordSearchRetirement(upTo: Long) =
        metaDao.upsert(MetaEntity(SEARCH_RETENTION_WATERMARK_KEY, upTo.toString()))

    /// Row counts for the Settings › Storage section. On demand only, never
    /// on the launch path; SQLite answers `COUNT(*)` from the smallest
    /// covering index, so this is an index-only scan.
    suspend fun rowCounts(): RowCounts = RowCounts(events = eventDao.count(), conversations = conversationDao.count())

    /// The form of [event] that actually goes to disk: a `tool_output` or
    /// `diff` that is ALREADY past one of [EventTombstone]'s cutoffs when it
    /// arrives is stored tombstoned, never in full.
    ///
    /// This is what makes the sweeps' watermarks complete. A sweep skips
    /// everything at or below its watermark, so a row older than that can
    /// only be correct if the two insert paths applied the identical rule on
    /// the way in — which is why both of them, and both sweeps, call
    /// [EventTombstone.apply] and nothing else.
    private fun tombstonedForStorage(event: JournalEvent, now: Long): JournalEvent {
        val rewritten = EventTombstone.apply(event.payload, event.type, event.ts.toEpochMilli(), now) ?: return event
        return event.copy(payload = rewritten)
    }

    /// The newest message-type event's derived facts for [convoID] as
    /// `(lastMessageType, expiredSnippet)`, or `(null, null)` when the
    /// conversation has no message-type event. One indexed lookup on
    /// `convo_id`; called only from write paths, never from a read.
    private suspend fun newestMessageColumns(convoID: String): Pair<String?, String?> {
        val row = eventDao.newestMessageEvent(convoID, JournalEventType.MESSAGE_TYPES) ?: return null to null
        return row.type to expiredSnippet(row.type, parseJsonObjectOrNull(row.payload))
    }

    /// Unread = message rows from someone else above the read marker, less
    /// the silent ones ([JournalEventType.isSilent]). Only rows whose payload
    /// mentions the flag are parsed.
    private suspend fun recountUnread(convoID: String, afterSeq: Long): Int {
        val types = JournalEventType.MESSAGE_TYPES
        val total = eventDao.countUnread(convoID, afterSeq, types, ownSender)
        val silent = eventDao.unreadMentioningSilent(convoID, afterSeq, types, ownSender)
            .count { JournalEventType.isSilent(it.toJournalEvent().payload) }
        return max(0, total - silent)
    }

    /// The TTL columns after a history insert touched [convo]. A row whose
    /// columns are known re-derives them from the local newest message-type
    /// event as usual. A row whose columns are UNKNOWN (NULL — a snapshot
    /// advanced it past every event this mirror holds, see [upsertSummary])
    /// stays unknown unless this insert landed the very event the wire
    /// snippet describes, proven the same way [upsertSummary] proves it: the
    /// local newest message's [snippet] equals the row's. Paginating OLDER
    /// history under such a row must not put the previous newest message's
    /// `$ command` stub back over the newer preview the list is showing —
    /// the read path would then hide that preview behind the stub, the same
    /// failure [refreshLastMessageColumns] already skips (Bugbot, #73).
    private suspend fun historyColumns(convo: ConversationEntity): Pair<String?, String?> {
        if (convo.lastMessageType != null) return newestMessageColumns(convo.id)
        val newest = eventDao.newestMessageEvent(convo.id, JournalEventType.MESSAGE_TYPES)?.toJournalEvent()
            ?: return null to null
        if (snippet(newest) != convo.snippet) return null to null
        return newest.type to expiredSnippet(newest.type, newest.payload)
    }

    /// Read-time mirror of the tool-output tombstone, applied WITHOUT a
    /// write and WITHOUT reading `event`.
    ///
    /// An app left running past the 24 h tool-output TTL (docs/protocol.md
    /// Retention) must stop surfacing an expired `live_log` snippet in the
    /// conversation list the next time it is read, exactly as
    /// `JournalTimelineMapper` already hides it in the open thread. Before
    /// v9 that answer came from a `MAX(seq)` sub-query plus an event fetch
    /// per stale conversation — two `event` reads per stale row on every
    /// list read. Both facts now live on the conversation row, maintained on
    /// write ([applyJournal], [insertHistory], and the sweeps), so the list
    /// read is one `conversation` query regardless of how stale it is.
    private fun applyReadTimeSnippetTTL(record: ConversationEntity, now: Long): ConversationEntity {
        if (record.lastMessageType != JournalEventType.TOOL_OUTPUT) return record
        val expiredSnippet = record.expiredSnippet ?: return record
        val activityTS = record.lastActivityTS ?: return record
        if (activityTS > now - TTL_MS) return record
        return record.copy(snippet = expiredSnippet)
    }

    /// Mirrors the server's snippetOf (matron-journal src/journal.js).
    private fun snippet(event: JournalEvent): String = when (event.type) {
        JournalEventType.TEXT -> (event.body() ?: "").take(120)
        JournalEventType.PROMPT -> "? " + (event.payload.stringOrNull("question") ?: "").take(110)
        JournalEventType.PERMISSION_REQUEST ->
            // The agent-chat/agent-spawn consent cards carry no `description`,
            // so the generic branch produced a bare "permission: " in the chat
            // list — and disagreed with the server, whose snippetOf returns
            // these strings for the same events. A snapshot and a live frame
            // must not render the same row two different ways.
            when (event.payload.stringOrNull("kind")) {
                "agent_chat" -> "🤝 Agent chat request"
                "agent_spawn" -> "🤝 Agent spawn request"
                "contact_request" -> "🤝 Contact request"
                "mission_share" -> "🤝 Mission share request"
                "mission_handover" -> "🤝 Hand-over request"
                "person_room" -> "🤝 Room with another person"
                "session_share" -> "🤝 Session share request"
                else -> "permission: " + (event.payload.stringOrNull("description") ?: "").take(100)
            }
        // baseSnippet, NOT displayLine: this path also renders snapshot rows
        // whose snippet the server itself minted via its byte-exact
        // snippetOf (bare "❌ Spawn failed", "[spawn_outcome]" for an
        // unrecognised outcome) — displayLine's errorCode suffix and neutral
        // "resolved" copy are for the live-mapped timeline row only, and
        // would flip-flop this row between renders if used here.
        JournalEventType.SPAWN_OUTCOME ->
            SpawnOutcome.parse(event.payload)?.let { SpawnOutcome.baseSnippet(it.outcome) }
                ?: (event.snippet()?.take(120) ?: "[${event.type}]")
        else -> event.snippet()?.take(120) ?: "[${event.type}]"
    }

    /// Result of [pendingSearchRetirements]: the seqs to retire from the
    /// search index and the cutoff (epoch ms) to record once that succeeded.
    data class SearchRetirements(val seqs: List<Long>, val cutoffMs: Long)

    data class RowCounts(val events: Int, val conversations: Int)

    companion object {
        private const val CURSOR_KEY = "cursor"
        private const val READ_OWED_PREFIX = "read_owed:"

        /// `meta` key of the cursor when this device switched to
        /// [SyncScope.FOR_YOU].
        internal const val FOR_YOU_SINCE_KEY = "for_you_since"

        /// A conversation with no row when a snapshot was asked for.
        private const val NO_READ_MARK = -1L

        /// `meta` key of how far a fetched conversation is complete.
        internal fun syncedSeqKey(convoID: String) = "synced_seq:$convoID"

        /// `meta` key of the archive feed's cursor ([ArchiveSync]). Absent
        /// until this device first synced the archive with the journal.
        internal const val ARCHIVE_SINCE_KEY = "archive_since"

        /// `meta` key of the rooms whose events a purge dropped and whose
        /// search rows are still to go (a JSON array), written in the purge's
        /// own transaction so a removal that fails, or a pass with no index,
        /// is picked up by a later pass.
        internal const val ARCHIVE_SEARCH_PURGE_KEY = "archive_search_purge_pending"

        /// How long a conversation stays archived before its stored events
        /// (and their search rows) are dropped from this device. Its row stays.
        const val ARCHIVED_HISTORY_RETENTION_MS: Long = 90L * 24 * 60 * 60 * 1000

        /// Conversations whose history one purge transaction drops: small
        /// enough that a first pass over thousands of long-archived chats
        /// never holds the writer for long.
        internal const val ARCHIVE_PURGE_CHUNK_SIZE = 25

        /// Ids per `IN (...)` list, under SQLite's bound-variable limit.
        private const val SQL_VARIABLE_CHUNK = 500
        private const val TTL_MS = EventTombstone.TOOL_LOG_TTL_MS

        /// `meta` keys written by the sweeps. None is written by a migration;
        /// [wipe]'s `DELETE FROM meta` resets all four, which is exactly
        /// right — a re-bootstrapped mirror must re-sweep from scratch.
        internal const val SNIPPET_TTL_WATERMARK_KEY = "snippet_ttl_ts"
        internal const val RETENTION_WATERMARK_KEY = "retention_ts"
        internal const val SEARCH_RETENTION_WATERMARK_KEY = "search_retention_ts"
        internal const val MAINTENANCE_LAST_RUN_KEY = "maintenance_last_run"

        /// Rows per sweep write transaction. A sweep that took one
        /// transaction for the whole range would hold Room's single write
        /// connection for its duration; 500 keeps each transaction short
        /// enough for UI reads to interleave.
        internal const val SWEEP_CHUNK_SIZE = 500

        /// The chat-list preview a tool_output falls back to once its output
        /// is gone — the server's own `"$ <command>"` shape, capped at the
        /// same 120 characters as [snippet].
        ///
        /// Returns `null` unless the payload is a tool_output that is either
        /// a live log (the only shape the 24 h TTL applies to) or already
        /// tombstoned (`expired: true`, server-side or by the retention
        /// sweep). A legacy/offloaded tool_output with a durable snippet and
        /// no `live_log` keeps showing that snippet forever, which is the
        /// behaviour `purgeLeavesYoungAndNonLiveLogRows` pins. Shared by the
        /// v9 migration backfill and the write path.
        internal fun expiredSnippet(type: String, payload: JsonObject?): String? {
            if (type != JournalEventType.TOOL_OUTPUT || payload == null) return null
            if (payload.boolOrNull("live_log") != true && payload.boolOrNull("expired") != true) return null
            val command = payload.stringOrNull("command")?.takeIf { it.isNotEmpty() } ?: return null
            return "$ $command".take(120)
        }

        private const val ITEMS_WATERMARK_PREFIX = "items_watermark_"
        private const val ITEMS_WATERMARK_ALL_KEY = "items_watermark_all"
        private const val ITEMS_WATERMARK_CONVO_PREFIX = "items_watermark_convo_"

        /// The event types a person produces from the composer.
        private val OWN_MESSAGE_TYPES = listOf(JournalEventType.TEXT, JournalEventType.IMAGE, JournalEventType.FILE)

        /// Rows per batch in [newestOwnMessageSeq]'s scan. Mirrors are rare —
        /// one per item marker at most — so the first batch almost always
        /// answers; the loop exists for correctness, not throughput.
        internal const val OWN_MESSAGE_SCAN_BATCH = 50
    }
}
