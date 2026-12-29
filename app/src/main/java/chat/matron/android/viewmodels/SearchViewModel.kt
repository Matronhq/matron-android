package chat.matron.android.viewmodels

import chat.matron.android.journal.TrackerSearchHit
import chat.matron.android.chat.ChatSummary
import chat.matron.android.chat.SessionTag
import chat.matron.android.models.MatronDebug
import chat.matron.android.search.SearchChatHit
import chat.matron.android.search.SearchHit
import chat.matron.android.search.SearchService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/// Drives the unified search UI. Owns the query string, the FTS message hits, and
/// the chat (title/bot) hits derived from a chat-list snapshot. Ported from
/// matron-apple's `SearchViewModel`.
class SearchViewModel(
    /// The message search (the journal first, this device's index as the
    /// fallback); `null` leaves the Messages section empty.
    private val search: SearchService?,
    allChats: List<ChatSummary>,
    /// The journal's tracker search (items, missions, memories), for the
    /// Search tab. `null` turns those sections off, as on the Conversations
    /// list's own search.
    private val trackerSearch: (suspend (String) -> List<TrackerSearchHit>)? = null,
    /// "What is #N?" for a query that is a bare number — the same resolution
    /// tracker links use. `null` (the default) turns the number
    /// section off, e.g. where no journal session backs the search.
    private val numberLookup: (suspend (Int) -> NumberHit?)? = null,
) {
    /// User-editable query.
    var query: String = ""

    /// Message results grouped one-per-conversation (match count + newest
    /// hit's snippet). A flat per-message list drowned every other chat the
    /// moment the query was a common word; drilling into a chat's individual
    /// matches is the in-conversation search's job (apple #172).
    private val _messageHits = MutableStateFlow<List<SearchChatHit>>(emptyList())
    val messageHits: StateFlow<List<SearchChatHit>> = _messageHits.asStateFlow()

    /// The current query, ready to hand to the opened chat's in-conversation
    /// search when the user taps a grouped message row.
    val trimmedQuery: String get() = query.trim()

    /// A number hit with the number it answers, which is not always the one
    /// it carries: the journal answers a merged number with the row that took
    /// its place. The screen shows it only while that is still the number typed.
    data class NumberResult(val asked: Int, val hit: NumberHit)

    /// The item, mission, milestone or project the query names when it is a
    /// bare number (`412` / `#412`), shown above the chat and message hits.
    /// `null` for any other query and when nothing has that number.
    private val _numberResult = MutableStateFlow<NumberResult?>(null)
    val numberResult: StateFlow<NumberResult?> = _numberResult.asStateFlow()
    val numberHit: NumberHit? get() = _numberResult.value?.hit

    /// The journal's tracker hits with the query they answer, in one value
    /// so the screen never pairs new hits with an old query (or the other
    /// way round). The screen shows them only while that is still the text.
    data class TrackerResults(
        val query: String = "",
        val hits: List<TrackerSearchHit> = emptyList(),
        val failed: Boolean = false,
    )
    private val _trackerResults = MutableStateFlow(TrackerResults())
    val trackerResults: StateFlow<TrackerResults> = _trackerResults.asStateFlow()
    val trackerHits: List<TrackerSearchHit> get() = _trackerResults.value.hits
    val trackerHitsQuery: String get() = _trackerResults.value.query
    val trackerFailed: Boolean get() = _trackerResults.value.failed

    /// Searches still running: each keystroke starts one, and only the last
    /// to finish may say the search is over.
    private var activeSearches = 0
    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    /// True when the most recent [search] call failed (index corruption, DB
    /// error) rather than genuinely finding nothing — lets the UI distinguish
    /// "No results." from "Search failed" instead of rendering both the same.
    private val _searchFailed = MutableStateFlow(false)
    val searchFailed: StateFlow<Boolean> = _searchFailed.asStateFlow()

    private val _allChats = MutableStateFlow(allChats)
    val allChats: StateFlow<List<ChatSummary>> = _allChats.asStateFlow()

    /// Refreshes the chat-list snapshot backing chat-title hits. The long-lived
    /// search surface must track later chat-list updates (new rooms, renamed
    /// titles) rather than clinging to the first snapshot.
    fun updateChats(chats: List<ChatSummary>) {
        _allChats.value = chats
    }

    /// Chat hits: title/bot-name/session-tag substring matches on the current
    /// snapshot. The tag clause is an Android addition: this branch peels the
    /// bridge's `[bc] ` prefix into [ChatSummary.sessionShort] and stores the
    /// CLEAN title, so without it a short the user can SEE in the row (`b5`,
    /// rendered as `A:b5`) would no longer find the chat. matron-apple's
    /// `chatHits` still matches only title + bot name and has the same gap
    /// (unfixed there as of apple #156).
    val chatHits: List<ChatSummary>
        get() {
            if (query.isEmpty()) return emptyList()
            val lower = query.lowercase()
            return _allChats.value.filter {
                it.title.lowercase().contains(lower) ||
                    it.bot.displayName.lowercase().contains(lower) ||
                    tagMatches(it, lower)
            }
        }

    /// Whether [lower] (an already-lowercased query) matches the chat's
    /// visible session tag: the bare short (`b5`) or the displayed
    /// letter:short form — `y:b5` for a single box, `y↔z:ab` / `y,z,w:ab`
    /// for a room, mirroring `SessionTagText`'s glyph order so what renders
    /// is what matches. A chat with no short has no tag to match, and a
    /// query that IS one of the chat's box letters never tag-matches it
    /// either — `y` substring-matching the rendered `y:b5` would light up
    /// every chat on that box, noise rather than search (the guard mirrors
    /// matron-apple #157; title/bot clauses are untouched, so `y` still
    /// title-matches). Accepted corner: a letter equal to the short's first
    /// character (`b` with short `b5`) is swallowed by the guard too.
    private fun tagMatches(chat: ChatSummary, lower: String): Boolean {
        val short = chat.sessionShort ?: return false
        val letters = if (chat.roomBoxShorts.size >= 2) {
            chat.roomBoxShorts
        } else {
            listOfNotNull(chat.boxShort)
        }
        if (letters.any { it.lowercase() == lower }) return false
        if (short.lowercase().contains(lower)) return true
        if (letters.isEmpty()) return false
        val joined = letters.joinToString(if (letters.size == 2) "↔" else ",")
        return "$joined:$short".lowercase().contains(lower)
    }

    /// Resolves a room ID to its display title, falling back to the raw room ID
    /// when the chat isn't in the snapshot (e.g. a hit from a left room).
    fun chatTitle(forRoomID: String): String =
        _allChats.value.firstOrNull { it.id == forRoomID }?.title ?: forRoomID

    /// Row-ready pieces of a search hit's title line: the colored `A:bc`
    /// tag halves plus the title to sit beside them, resolved HERE so the
    /// call sites compose identically (the row itself lives in the design
    /// system, which by design knows nothing of ChatSummary or the bridge's
    /// title markers). Ports matron-apple's `SearchViewModel.hitTitle`
    /// (apple #154).
    data class HitTitle(
        val title: String,
        val sessionShort: String?,
        val boxLetter: String?,
        val boxName: String?,
        val roomBoxNames: List<String>,
        val roomBoxShorts: List<String>,
    )

    fun hitTitle(roomID: String): HitTitle {
        val chat = _allChats.value.firstOrNull { it.id == roomID }
            ?: return HitTitle(
                title = roomID, sessionShort = null, boxLetter = null,
                boxName = null, roomBoxNames = emptyList(), roomBoxShorts = emptyList(),
            )
        // Same marker discipline as the list rows: the room marker drops
        // only when a room tag will actually render in its place.
        val title = if (chat.roomBoxNames.size >= 2) {
            SessionTag.titleBesideRoomTag(chat.title)
        } else {
            chat.title
        }
        return HitTitle(
            title = title, sessionShort = chat.sessionShort,
            boxLetter = chat.boxShort, boxName = chat.boxName,
            roomBoxNames = chat.roomBoxNames, roomBoxShorts = chat.roomBoxShorts,
        )
    }

    /// Text shown when the query has no chat or message hits.
    val emptyResultsMessage: String get() = "No results."

    suspend fun search() {
        val trimmed = query.trim()
        val num = numberLookup?.let { GoToNumberParser.parse(trimmed) }
        // Drop a hit the new query no longer names BEFORE anything suspends,
        // so "#412 · Item" never sits above results for a different query.
        if (_numberResult.value?.asked != num) _numberResult.value = null
        if (trackerHitsQuery != trimmed) _trackerResults.value = TrackerResults()
        if (trimmed.isEmpty()) {
            _messageHits.value = emptyList()
            _searchFailed.value = false
            return
        }
        activeSearches += 1
        _isSearching.value = true
        try {
            coroutineScope {
                // Alongside the message search, not before it: a local miss
                // costs a round trip, which must not hold the FTS hits back.
                if (num != null) launch { lookUpNumber(num, trimmed) }
                if (trackerSearch != null) launch { searchTracker(trimmed) }
                searchMessages(trimmed)
            }
        } finally {
            activeSearches -= 1
            if (activeSearches == 0) _isSearching.value = false
        }
    }

    /// Waits out a typing pause, then asks the message search (the journal
    /// first, so every keystroke is a round trip worth skipping). Applied only
    /// while the query is still the one it was asked for: answers can land
    /// out of order, and a slow one for `pos` must not replace `postgres`.
    private suspend fun searchMessages(askedFor: String) {
        val service = search ?: run {
            _messageHits.value = emptyList()
            _searchFailed.value = false
            return
        }
        delay(TRACKER_SEARCH_DEBOUNCE_MS)
        if (query.trim() != askedFor) return
        val result = runCatching { service.queryGrouped(askedFor, limit = 50) }
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        result.onFailure { MatronDebug.breadcrumb("SearchViewModel: search failed for query \"$askedFor\": $it") }
        if (query.trim() != askedFor) return
        _searchFailed.value = result.isFailure
        _messageHits.value = result.getOrDefault(emptyList())
    }

    /// Waits out a typing pause, then asks the journal. Applied only while
    /// the query is still the one it was asked for, like [lookUpNumber].
    private suspend fun searchTracker(askedFor: String) {
        val tracker = trackerSearch ?: return
        delay(TRACKER_SEARCH_DEBOUNCE_MS)
        if (query.trim() != askedFor) return
        val result = try {
            Result.success(tracker(askedFor))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            MatronDebug.breadcrumb("SearchViewModel: tracker search failed: $e")
            Result.failure(e)
        }
        if (query.trim() != askedFor) return
        _trackerResults.value = TrackerResults(askedFor, result.getOrDefault(emptyList()), result.isFailure)
    }

    companion object {
        /// Keystrokes settle for this long before the journal is asked
        /// (tracker and message search alike).
        const val TRACKER_SEARCH_DEBOUNCE_MS = 250L
    }

    /// A failed lookup adds nothing — the number section is a bonus over the
    /// message search, never a reason to show an error. The answer is
    /// applied only while the query is still the one it was asked for: each
    /// keystroke starts its own [search], and a slow lookup for `41` must
    /// not land over the results for `412`.
    private suspend fun lookUpNumber(num: Int, askedFor: String) {
        val lookup = numberLookup ?: return
        val hit = try {
            lookup(num)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            MatronDebug.breadcrumb("SearchViewModel: number lookup failed: $e")
            return // A hit already found for this number stays.
        }
        if (query.trim() == askedFor) _numberResult.value = hit?.let { NumberResult(num, it) }
    }
}
