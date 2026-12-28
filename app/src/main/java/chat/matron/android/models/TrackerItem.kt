package chat.matron.android.models

import chat.matron.android.journal.arrayOrNull
import chat.matron.android.journal.boolOrNull
import chat.matron.android.journal.intOrNull
import chat.matron.android.journal.longOrNull
import chat.matron.android.journal.doubleOrNull
import chat.matron.android.journal.objectOrNull
import chat.matron.android.journal.objects
import chat.matron.android.journal.stringOrNull
import java.net.URI
import java.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// The task & decision tracker's model layer (spec
// `2026-09-08-task-decision-tracker-design.md`, protocol.md "## Items").
// Ported from matron-apple's `Models/TrackerItem.swift`. Wire decoding is
// `fromJson` on each type (the Swift failable `init?(json:)`): a row missing
// a required key, or carrying an enum value this client doesn't know,
// decodes to `null` and is skipped by the caller — never a crash, never a
// half-built row.

/// [NOTICE] is an FYI the user should read but not decide: filed awaiting
/// the user with the one item-level action [TrackerItem.SEEN_ACTION], whose
/// tap closes it as done. The journal only sends `notice` to clients that ask
/// for it ([chat.matron.android.journal.JournalApi.ITEM_KINDS_HEADER]); older
/// clients see those items as tasks.
enum class ItemKind(val wire: String) {
    TASK("task"), QUESTION("question"), DECISION("decision"), NOTICE("notice");

    companion object {
        fun fromWire(raw: String?): ItemKind? = entries.firstOrNull { it.wire == raw }
    }
}

enum class ItemState(val wire: String) {
    OPEN("open"), CLOSED("closed");

    companion object {
        fun fromWire(raw: String?): ItemState? = entries.firstOrNull { it.wire == raw }
    }
}

enum class ItemResolution(val wire: String) {
    DONE("done"), ANSWERED("answered"), DECIDED("decided"), REVERSED("reversed"), CANCELLED("cancelled");

    companion object {
        fun fromWire(raw: String?): ItemResolution? = entries.firstOrNull { it.wire == raw }
    }
}

enum class ItemAwaiting(val wire: String) {
    USER("user"), AGENT("agent");

    companion object {
        fun fromWire(raw: String?): ItemAwaiting? = entries.firstOrNull { it.wire == raw }
    }
}

enum class ItemAuthor(val wire: String) {
    USER("user"), AGENT("agent");

    companion object {
        fun fromWire(raw: String?): ItemAuthor? = entries.firstOrNull { it.wire == raw }
    }
}

/// Which items a list/query covers: one origin conversation, or every
/// conversation. Lives in `models` (not `journal`) so the design-system views
/// can take it without depending on the journal layer — same layering rule
/// as the Swift original.
sealed interface ItemsScope {
    data class Convo(val id: String) : ItemsScope
    data object All : ItemsScope
}

private fun msInstant(ms: Long?): Instant? = ms?.let { Instant.ofEpochMilli(it) }

/// One attachment on an item body or a comment. `@Serializable` (with the
/// wire's snake_case names) because the Room mirror stores attachment lists
/// as a JSON text column and the item outbox round-trips them the same way.
@Serializable
data class TrackerAttachment(
    @SerialName("blob_ref") val blobRef: String,
    val mime: String,
    val name: String = "",
    val size: Long = 0,
    val transcript: String? = null,
    /// The journal's own transcription job for this voice note: `"pending"`
    /// while it runs, then `"done"` or `"failed"`. `null` when the journal
    /// never took the job (the origin bridge transcribes instead) — which,
    /// like `"pending"`, still reads as "Transcribing…" until words arrive.
    @SerialName("transcript_status") val transcriptStatus: String? = null,
) {
    val isImage: Boolean get() = mime.startsWith("image/")
    val isAudio: Boolean get() = mime.startsWith("audio/")

    /// Nobody produced words and nobody is still trying: the journal's job
    /// failed. (A bridge that then transcribes it itself flips this back to
    /// `"done"` server-side, and the next refresh shows the words.)
    val transcriptionFailed: Boolean
        get() = isAudio && transcript.isNullOrEmpty() && transcriptStatus == "failed"

    /// The full wire shape, transcript included — what the local mirror
    /// stores. Outgoing requests use [outgoingJson] instead.
    fun toJson(): JsonObject = buildJsonObject {
        put("blob_ref", blobRef); put("mime", mime); put("name", name); put("size", size)
        transcript?.let { put("transcript", it) }
        transcriptStatus?.let { put("transcript_status", it) }
    }

    /// Attachments never carry a transcript out of the app: the journal strips
    /// the field on the way in anyway, and only the bridge is allowed to set
    /// transcripts. Deliberately not [toJson] — this always drops it, even if
    /// a caller's local attachment happens to have one set.
    fun outgoingJson(): JsonObject = buildJsonObject {
        put("blob_ref", blobRef); put("mime", mime); put("name", name); put("size", size)
    }

    companion object {
        fun fromJson(json: JsonObject): TrackerAttachment? {
            val blobRef = json.stringOrNull("blob_ref") ?: return null
            val mime = json.stringOrNull("mime") ?: return null
            return TrackerAttachment(
                blobRef = blobRef, mime = mime, name = json.stringOrNull("name") ?: "",
                size = json.longOrNull("size") ?: 0, transcript = json.stringOrNull("transcript"),
                transcriptStatus = json.stringOrNull("transcript_status"),
            )
        }

        fun listFromJson(array: JsonArray?): List<TrackerAttachment> =
            array?.objects()?.mapNotNull(::fromJson) ?: emptyList()
    }
}

@Serializable
data class TrackerLink(val url: String, val title: String? = null) {
    fun toJson(): JsonObject = buildJsonObject {
        put("url", url)
        title?.let { put("title", it) }
    }

    /// Whether this is the link the journal puts on a consent ask's mirror
    /// item: `matron://consent/<kind>/…` (spawn, chat, contact, share).
    /// Scheme and host compare case-insensitively; anything after the host
    /// must be a non-empty path with no query or fragment.
    val isConsentLink: Boolean
        get() {
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            if (!uri.scheme.equals("matron", ignoreCase = true)) return false
            if (!uri.host.equals("consent", ignoreCase = true)) return false
            if (uri.rawQuery != null || uri.rawFragment != null) return false
            val path = uri.rawPath ?: return false
            return path.length > 1 && path.startsWith("/")
        }

    /// The request id of a `matron://consent/spawn/<request_id>` link, or
    /// null for any other link. Exactly two non-empty path segments.
    val spawnConsentRequestID: String?
        get() {
            if (!isConsentLink) return null
            val segments = URI(url).rawPath.removePrefix("/").split("/")
            if (segments.size != 2 || segments[0] != "spawn" || segments[1].isEmpty()) return null
            return segments[1]
        }

    companion object {
        fun fromJson(json: JsonObject): TrackerLink? {
            val url = json.stringOrNull("url") ?: return null
            return TrackerLink(url, json.stringOrNull("title"))
        }
    }
}

/// Whether the session that owns an item is busy (protocol.md "Working
/// indicator"), so the item's thread can show the indicator a chat shows for
/// its own conversation. The journal derives it each time the item is read;
/// a turn starting or ending does not change the item's `updated_at`.
data class ItemWorking(
    val state: State,
    /// When the turn started ([State.RUNNING], `null` when not recorded) or
    /// when the user wrote ([State.QUEUED]).
    val since: Instant? = null,
    /// When a [State.QUEUED] state lapses if nothing else happens; `null`
    /// while [State.RUNNING], and while [behindTurn].
    val until: Instant? = null,
    /// [State.QUEUED] only: the session is mid-turn on something that
    /// started before the user wrote, so the reply waits for that turn to
    /// end. The journal's `behind_turn`; false from a journal without it.
    val behindTurn: Boolean = false,
) {
    enum class State(val wire: String) {
        /// The owning conversation is mid-turn, whether or not the turn is
        /// about this item.
        RUNNING("running"),

        /// The user wrote something on the item that reaches the agent as a
        /// turn, and no turn has started since: the box is being started,
        /// the session resumed, or the reply is waiting behind the turn in
        /// flight ([behindTurn]).
        QUEUED("queued");

        companion object {
            fun fromWire(raw: String?): State? = entries.firstOrNull { it.wire == raw }
        }
    }

    /// Whether the state still stands at [now]: a queued state stops showing
    /// at [until] without the item being read again.
    fun isCurrent(now: Instant): Boolean = until == null || now.isBefore(until)

    /// The wire shape, which is also what the local mirror stores.
    fun toJson(): JsonObject = buildJsonObject {
        put("state", state.wire)
        since?.let { put("since", it.toEpochMilli()) }
        until?.let { put("until", it.toEpochMilli()) }
        if (behindTurn) put("behind_turn", true)
    }

    companion object {
        fun fromJson(json: JsonObject?): ItemWorking? {
            val state = State.fromWire(json?.stringOrNull("state")) ?: return null
            val behind = state == State.QUEUED && json?.boolOrNull("behind_turn") == true
            return ItemWorking(state, msInstant(json?.longOrNull("since")), msInstant(json?.longOrNull("until")), behind)
        }
    }
}

/// The indicator an item's thread draws at its foot while the agent behind
/// it is busy: the chat's dots, with a [label].
enum class ItemWorkingIndicator(val label: String) {
    /// The reply is on its way to the agent; its turn has not started.
    STARTING("Starting…"),

    /// The agent is mid-turn on something that started before the reply,
    /// which waits for that turn to end and then goes next.
    BUSY_ELSEWHERE("Busy with something else. Yours is next."),

    /// The agent is mid-turn.
    WORKING("Working…"),
}

/// A pending offer to move an item. Its current owner stays in place until acceptance.
data class ItemHandover(
    val state: State,
    val toConvoID: String,
    val toConvoTitle: String?,
    val expiresAt: Instant,
) {
    enum class State(val wire: String) {
        AWAITING_USER("awaiting_user"), OFFERED("offered");

        companion object {
            fun fromWire(raw: String?): State? = entries.firstOrNull { it.wire == raw }
        }
    }

    fun caption(now: Instant): String? {
        if (!now.isBefore(expiresAt)) return null
        val target = toConvoTitle?.trim()?.takeIf(String::isNotEmpty) ?: "Conversation"
        val waiting = when (state) {
            State.AWAITING_USER -> "waiting for your OK"
            State.OFFERED -> "waiting for them to accept"
        }
        return "Offered to $target · $waiting"
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("state", state.wire)
        put("to_convo_id", toConvoID)
        put("to_convo_title", toConvoTitle)
        put("expires_at", expiresAt.toEpochMilli())
    }

    companion object {
        fun fromJson(json: JsonObject?): ItemHandover? {
            if (json == null) return null
            val state = State.fromWire(json.stringOrNull("state")) ?: return null
            val target = json.stringOrNull("to_convo_id")?.takeIf(String::isNotBlank) ?: return null
            val expiresAt = msInstant(json.longOrNull("expires_at")) ?: return null
            return ItemHandover(state, target, json.stringOrNull("to_convo_title"), expiresAt)
        }
    }
}

/// The non-empty strings of a JSON array, in order; empty when absent.
private fun stringsOf(array: JsonArray?): List<String> =
    array?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.takeIf(String::isNotEmpty) }
        ?: emptyList()


/// One tracker item — a task, a question or a decision (spec: Data model).
data class TrackerItem(
    val id: String,
    val num: Int,
    val kind: ItemKind,
    val state: ItemState = ItemState.OPEN,
    val resolution: ItemResolution? = null,
    val awaiting: ItemAwaiting? = null,
    val rank: Double = 1024.0,
    val title: String,
    val body: String = "",
    val labels: List<String> = emptyList(),
    val links: List<TrackerLink> = emptyList(),
    val attachments: List<TrackerAttachment> = emptyList(),
    val supersedes: String? = null,
    val originConvoID: String,
    /// The origin conversation's title as the journal knows it
    /// (`origin_convo_title`) — the item detail's fallback label for a
    /// conversation this device has no cached row for. `null` when the
    /// conversation is untitled or gone, and on granted items (whose
    /// [originConvoID] is empty).
    val originConvoTitle: String? = null,
    val createdBy: ItemAuthor = ItemAuthor.AGENT,
    val createdAt: Instant = Instant.now(),
    val updatedAt: Instant = Instant.now(),
    val closedAt: Instant? = null,
    val commentCount: Int = 0,
    val lastCommentAt: Instant? = null,
    val hasImage: Boolean = false,
    /// The mission this item belongs to, defaulted by the journal from the
    /// origin conversation. The apps only ever DISPLAY it; both are `null`
    /// for an item filed in a conversation with no mission — and the id can
    /// be present while the mission itself is invisible to this caller, so
    /// never assume a local mission row exists for it.
    val missionID: String? = null,
    val missionNum: Int? = null,
    /// The item's own one-tap answers (protocol.md "Action buttons") — a
    /// notice's `["Seen"]`, an agent's `["Go"]`. Empty when it offers none,
    /// and on a journal that predates the contract.
    val actions: List<String> = emptyList(),
    /// The label of the user's latest tap on [actions]; `null` until one.
    /// On a [multiSelect] question, the first label of the latest answer.
    val chosenAction: String? = null,
    /// The item's [actions] are a multi-select question: the user ticks any
    /// number of them and sends them as one answer, instead of tapping one.
    /// `false` on a one-tap question and on a journal that predates it.
    val multiSelect: Boolean = false,
    /// Every label of the user's latest answer on [actions], in the order
    /// offered; empty until one, and from a journal that predates the key
    /// ([answeredLabels] falls back to [chosenAction] there).
    val chosenActions: List<String> = emptyList(),
    /// When the user last acted on the item, as the journal derives it: their
    /// latest comment, action tap, close or reopen, else the filing time of
    /// an item they filed. `null` when only agents have touched it, and on a
    /// journal that predates the field.
    val lastUserInputAt: Instant? = null,
    /// Whether the session that owns the item is busy, as the journal derived
    /// it when the item was read; `null` when there is nothing to show, on
    /// an item another person shares, and on a journal that predates the
    /// field.
    val working: ItemWorking? = null,
    /// Null when no handover waits, and on journals that predate handovers.
    val handover: ItemHandover? = null,
    /// The contact who filed this item into a mission they contribute to;
    /// null on everything else (the journal leaves the key out).
    val contributor: Contributor? = null,
    /// Approval keys: a tap on any of this item's buttons (a follow-up
    /// question's included) must be signed by the user's approval key, once
    /// the account has one (protocol "Approval keys (step-up)").
    val stepUp: Boolean = false,
    /// What such a tap signs, shown line by line on the confirm sheet;
    /// `null` when none was given (the subject signed is then `{}`).
    val subject: Map<String, String>? = null,
    /// The journal's own mark on a consent request's item (`consent`:
    /// "spawn", "chat", "transfer", …), which only the journal sets. Read
    /// from a fresh fetch; not kept in the local cache.
    val consentKind: String? = null,
) {
    /// Every label of the latest answer: [chosenActions], or the one
    /// [chosenAction] where the journal sent no list.
    val answeredLabels: List<String> get() = chosenActions.ifEmpty { listOfNotNull(chosenAction) }

    /// "by bob" / "by bob's agent" for a contributor's item, else null.
    val attributionText: String? get() = attributionLine(contributor, null)

    /// The `from`/`to` halves of a status comment's `meta`.
    data class StatusSnapshot(
        val state: ItemState?,
        val resolution: ItemResolution?,
        val awaiting: ItemAwaiting?,
    ) {
        companion object {
            fun fromJson(json: JsonObject?): StatusSnapshot? {
                if (json == null) return null
                return StatusSnapshot(
                    state = ItemState.fromWire(json.stringOrNull("state")),
                    resolution = ItemResolution.fromWire(json.stringOrNull("resolution")),
                    awaiting = ItemAwaiting.fromWire(json.stringOrNull("awaiting")),
                )
            }
        }
    }

    /// Whether this item is the journal's mirror of a consent card, decided
    /// by its link, never by the `consent` label (which an agent could put on
    /// any item). The journal refuses to reopen one: the card it mirrors has
    /// been answered or has expired, and reopening cannot undo that.
    val isConsentAsk: Boolean
        get() = links.any { it.isConsentLink }

    /// A consent request in any form the journal files one: marked as one,
    /// carrying a consent link, or labelled. Its own buttons are answered at
    /// once or not at all, never queued for later.
    val isConsentRequest: Boolean
        get() = consentKind != null || isConsentAsk || CONSENT_LABEL in labels

    /// The spawn request this item mirrors, from its
    /// `matron://consent/spawn/<request_id>` link: the key
    /// `POST /agent-spawn/answer` takes and the `spawn_outcome` names. Null on
    /// every other item.
    val spawnConsentRequestID: String?
        get() = links.firstNotNullOfOrNull { it.spawnConsentRequestID }

    /// `awaiting='user'` on an open item is the "Needs you" set across all kinds.
    val needsUser: Boolean get() = state == ItemState.OPEN && awaiting == ItemAwaiting.USER

    /// Where a closed item sorts on For you's Done tab, and the time its row
    /// shows: the user's own last input when the journal reports one, else
    /// when it was closed. An agent often closes an item long after the user
    /// answered it, so the close time alone buries a decision just made.
    val closedSortDate: Instant get() = lastUserInputAt ?: closedAt ?: updatedAt

    /// An open notice the user can still mark as read with one tap — the For
    /// you row's Seen button and swipe, and the detail screen's button.
    val canMarkSeen: Boolean get() = kind == ItemKind.NOTICE && state == ItemState.OPEN

    /// An open task in the spare-allowance backlog: heavy, non-urgent work
    /// started on a box whose weekly limit is about to reset with room left.
    val isSpareAllowanceTask: Boolean
        get() = kind == ItemKind.TASK && state == ItemState.OPEN && SPARE_ALLOWANCE_LABEL in labels

    /// A consent request's one-tap answers for its For you row: its own
    /// Approve and Decline (or Accept and Decline) while it waits on the
    /// user, so it is answered without finding the request card — the
    /// journal answers the tap exactly as the card. Decided by the
    /// `consent` label the journal files every request's item with (a
    /// file transfer's item has no consent link): an agent putting the
    /// label on its own question only gets that question answered. Empty
    /// when any button needs more than a tap (a hand-over's "Pick a box").
    val rowConsentAnswers: List<String>
        get() {
            if (kind != ItemKind.QUESTION || !needsUser || CONSENT_LABEL !in labels) return emptyList()
            return if (actions.isNotEmpty() && actions.all { it in ROW_ANSWERS }) actions else emptyList()
        }

    companion object {
        /// The label the journal puts on every consent request's item.
        const val CONSENT_LABEL = "consent"
        /// The label that puts a task in the spare-allowance backlog.
        const val SPARE_ALLOWANCE_LABEL = "spare-allowance"
        /// The answers a For you row may offer in place: each is final in one tap.
        val ROW_ANSWERS = setOf("Approve", "Accept", "Decline")
        /// Whether a consent answer says yes, for the filled button.
        fun isAffirmativeAnswer(label: String): Boolean = label == "Approve" || label == "Accept"

        /// The label of a notice's one action. Tapping it closes the notice
        /// as done on the journal, in the same write as the tap comment.
        const val SEEN_ACTION = "Seen"

        fun fromJson(json: JsonObject): TrackerItem? {
            val id = json.stringOrNull("id") ?: return null
            val num = json.intOrNull("num") ?: return null
            val kind = ItemKind.fromWire(json.stringOrNull("kind")) ?: return null
            val state = ItemState.fromWire(json.stringOrNull("state")) ?: return null
            val title = json.stringOrNull("title") ?: return null
            val origin = json.stringOrNull("origin_convo_id") ?: return null
            val createdAt = msInstant(json.longOrNull("created_at")) ?: return null
            val updatedAt = msInstant(json.longOrNull("updated_at")) ?: return null
            // SQLite hands `has_image` back as 0/1; a JSON boolean is accepted too.
            val hasImage = json.boolOrNull("has_image") ?: ((json.intOrNull("has_image") ?: 0) != 0)
            return TrackerItem(
                id = id, num = num, kind = kind, state = state,
                resolution = ItemResolution.fromWire(json.stringOrNull("resolution")),
                awaiting = ItemAwaiting.fromWire(json.stringOrNull("awaiting")),
                rank = json.doubleOrNull("rank") ?: 0.0, title = title,
                body = json.stringOrNull("body") ?: "",
                labels = json.arrayOrNull("labels")?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                    ?: emptyList(),
                links = json.arrayOrNull("links")?.objects()?.mapNotNull(TrackerLink::fromJson) ?: emptyList(),
                attachments = TrackerAttachment.listFromJson(json.arrayOrNull("attachments")),
                supersedes = json.stringOrNull("supersedes"), originConvoID = origin,
                originConvoTitle = json.stringOrNull("origin_convo_title")?.takeIf(String::isNotBlank),
                createdBy = ItemAuthor.fromWire(json.stringOrNull("created_by")) ?: ItemAuthor.AGENT,
                createdAt = createdAt, updatedAt = updatedAt, closedAt = msInstant(json.longOrNull("closed_at")),
                commentCount = json.intOrNull("comment_count") ?: 0,
                lastCommentAt = msInstant(json.longOrNull("last_comment_at")),
                hasImage = hasImage,
                missionID = json.stringOrNull("mission_id"),
                missionNum = json.intOrNull("mission_num"),
                actions = json.arrayOrNull("actions")
                    ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.takeIf(String::isNotEmpty) }
                    ?: emptyList(),
                chosenAction = json.stringOrNull("chosen_action"),
                multiSelect = json.boolOrNull("multi_select") == true,
                chosenActions = stringsOf(json.arrayOrNull("chosen_actions")),
                lastUserInputAt = msInstant(json.longOrNull("last_user_input_at")),
                working = ItemWorking.fromJson(json.objectOrNull("working")),
                handover = ItemHandover.fromJson(json.objectOrNull("handover")),
                contributor = Contributor.on(json),
                stepUp = json.boolOrNull("step_up") ?: false,
                subject = stringMapOrNull(json.objectOrNull("subject")),
                consentKind = json.stringOrNull("consent")?.takeIf { it.isNotEmpty() },
            )
        }

        /// A flat object of strings (an approval subject), or null when it
        /// is absent or holds anything else.
        fun stringMapOrNull(obj: JsonObject?): Map<String, String>? {
            if (obj == null) return null
            val out = LinkedHashMap<String, String>()
            for ((key, value) in obj) {
                val primitive = value as? JsonPrimitive ?: return null
                if (!primitive.isString) return null
                out[key] = primitive.content
            }
            return out
        }
    }
}

/// One row of an item's thread: a person's comment, or the synthetic
/// `status` row a close/reopen writes (with `statusFrom`/`statusTo`).
data class TrackerComment(
    val id: String,
    val itemID: String,
    val author: ItemAuthor,
    val deviceID: Long = 0,
    val kind: Kind = Kind.COMMENT,
    val body: String,
    val attachments: List<TrackerAttachment> = emptyList(),
    val statusFrom: TrackerItem.StatusSnapshot? = null,
    val statusTo: TrackerItem.StatusSnapshot? = null,
    val createdAt: Instant = Instant.now(),
    /// The one-tap answers this comment offers — an agent's follow-up
    /// question in the thread (protocol.md "Comment action buttons"). Empty on
    /// every other comment, and on a journal that predates the contract.
    val actions: List<String> = emptyList(),
    /// The label of the user's latest tap on [actions]; `null` until one.
    /// On a [multiSelect] question, the first label of the latest answer.
    val chosenAction: String? = null,
    /// This comment's [actions] are a multi-select question ([TrackerItem.multiSelect]).
    val multiSelect: Boolean = false,
    /// Every label of the user's latest answer on [actions]; empty until one.
    val chosenActions: List<String> = emptyList(),
    /// Set on the user's tap comment: the tapped label, and the id of the
    /// comment it answers (`null` when it answered the item's own buttons).
    /// On a multi-select answer [action] is the first of [selected].
    val action: String? = null,
    val replyTo: String? = null,
    /// Set on the user's answer to a multi-select question: every label
    /// ticked, in the order offered. Empty on every other comment.
    val selected: List<String> = emptyList(),
    /// The journal's attribution for an agent comment. Absent on older rows
    /// and on the user's own comments.
    val deviceName: String? = null,
    val convoID: String? = null,
    val convoTitle: String? = null,
    /// A contributor's comment, close or reopen; null on everything else.
    val contributor: Contributor? = null,
    /// The journal's words for who wrote it — "bob" or "bob's agent" — on a
    /// contributor's comment and on every comment copied by a hand-over
    /// (which carries only this). Null on everything else.
    val attribution: String? = null,
    /// The id of the user's own reply this one is the edited version of:
    /// that reply was cancelled before it reached the agent and this one sent
    /// in its place, so the thread shows this reply alone. Null on every
    /// other comment.
    val replaces: String? = null,
    /// Approval keys: a tap on this follow-up question's buttons must be
    /// signed (the item's own mark covers them too).
    val stepUp: Boolean = false,
    /// What a tap on this comment's buttons signs, when it is step-up.
    val subject: Map<String, String>? = null,
) {
    /// "by bob" / "by bob's agent" when someone other than this user's own
    /// side wrote it; null otherwise.
    val attributionText: String? get() = attributionLine(contributor, attribution)

    /// The labels this comment answers with: every one of a multi-select
    /// answer, the one of a tap, else none.
    val answerLabels: List<String> get() = selected.ifEmpty { listOfNotNull(action) }

    /// Every label of the latest answer to this comment's [actions]:
    /// [chosenActions], or the one [chosenAction] where there is no list.
    val answeredLabels: List<String> get() = chosenActions.ifEmpty { listOfNotNull(chosenAction) }

    val authorName: String
        get() = if (author == ItemAuthor.USER) "You" else deviceName?.trim()?.takeIf { it.isNotEmpty() } ?: "Agent"

    data class AuthorConversation(val id: String, val title: String)

    /// A named conversation, flattened to one line; the view separately
    /// checks whether this device has it before offering a tap.
    val authorConversation: AuthorConversation?
        get() {
            if (author != ItemAuthor.AGENT || convoID.isNullOrBlank()) return null
            val title = convoTitle.orEmpty().map { if (it.isWhitespace()) ' ' else it }.joinToString("")
                .splitToSequence(' ').filter { it.isNotEmpty() }.joinToString(" ")
            return title.takeIf { it.isNotEmpty() }?.let { AuthorConversation(convoID, it) }
        }

    enum class Kind(val wire: String) {
        COMMENT("comment"), STATUS("status");

        companion object {
            fun fromWire(raw: String?): Kind? = entries.firstOrNull { it.wire == raw }
        }
    }

    companion object {
        fun fromJson(json: JsonObject): TrackerComment? {
            val id = json.stringOrNull("id") ?: return null
            val itemID = json.stringOrNull("item_id") ?: return null
            val author = ItemAuthor.fromWire(json.stringOrNull("author")) ?: return null
            val kind = Kind.fromWire(json.stringOrNull("kind")) ?: return null
            val createdAt = msInstant(json.longOrNull("created_at")) ?: return null
            val meta = json.objectOrNull("meta")
            return TrackerComment(
                id = id, itemID = itemID, author = author, deviceID = json.longOrNull("device_id") ?: 0,
                kind = kind, body = json.stringOrNull("body") ?: "",
                attachments = TrackerAttachment.listFromJson(json.arrayOrNull("attachments")),
                statusFrom = TrackerItem.StatusSnapshot.fromJson(meta?.objectOrNull("from")),
                statusTo = TrackerItem.StatusSnapshot.fromJson(meta?.objectOrNull("to")),
                createdAt = createdAt,
                actions = json.arrayOrNull("actions")
                    ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.takeIf(String::isNotEmpty) }
                    ?: emptyList(),
                chosenAction = json.stringOrNull("chosen_action"),
                multiSelect = json.boolOrNull("multi_select") == true,
                chosenActions = stringsOf(json.arrayOrNull("chosen_actions")),
                action = json.stringOrNull("action"),
                replyTo = json.stringOrNull("reply_to"),
                selected = stringsOf(json.arrayOrNull("selected")),
                deviceName = json.stringOrNull("device_name"),
                convoID = json.stringOrNull("convo_id"),
                convoTitle = json.stringOrNull("convo_title"),
                contributor = Contributor.on(json),
                attribution = json.stringOrNull("attribution")?.takeIf { it.isNotBlank() },
                replaces = json.stringOrNull("replaces")?.takeIf { it.isNotEmpty() },
                stepUp = json.boolOrNull("step_up") ?: false,
                subject = TrackerItem.stringMapOrNull(json.objectOrNull("subject")),
            )
        }

        /// [comments] without the replies a later comment [replaces]: the
        /// user cancelled a reply before it reached the agent and sent an
        /// edited one in its place, so the thread shows the edit alone. Only
        /// the user's own plain replies are ever left out, whatever a
        /// `replaces` names.
        /// [alsoReplaced] adds the replies an edit not yet on the journal (still
        /// in the outbox) stands in for.
        fun hidingReplaced(comments: List<TrackerComment>, alsoReplaced: Set<String> = emptySet()): List<TrackerComment> {
            val replaced = comments.mapNotNullTo(HashSet()) { it.replaces } + alsoReplaced
            if (replaced.isEmpty()) return comments
            // Another person's reply (a contributor's, or one copied in by a
            // hand-over) also carries the user as author: never left out.
            return comments.filterNot {
                it.author == ItemAuthor.USER && it.kind == Kind.COMMENT && it.contributor == null &&
                    it.attribution == null && it.id in replaced
            }
        }
    }
}
