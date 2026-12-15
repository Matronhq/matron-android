package chat.matron.android.features.decisions

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.matron.android.designsystem.ApprovalKeySetUpCard
import chat.matron.android.designsystem.ForYouCopy
import chat.matron.android.viewmodels.ApprovalKeySetUpPrompt
import chat.matron.android.designsystem.DecisionsListModel
import chat.matron.android.designsystem.DecisionsListView
import chat.matron.android.designsystem.DecisionsRow
import chat.matron.android.designsystem.decisionsRowMatches
import chat.matron.android.designsystem.MatronTimelineBackground
import chat.matron.android.models.ForYouTab
import chat.matron.android.viewmodels.ItemsPanelViewModel
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/// How long typing must pause before the For you list re-filters.
private const val FILTER_DEBOUNCE_MS = 150L

/// The For you tab's root (app shell, spec §3; once "Decisions"): every open item awaiting
/// the user across every conversation, and on its Done tab every closed
/// question, decision and notice, and on its Spare allowance tab the
/// backlog of open tasks labelled `spare-allowance`, fed by the shell's app-wide
/// `ItemsPanelViewModel(convoID = null)`. The SHELL starts and stops that
/// view model (its badge must be live app-wide, not only while this tab
/// shows); this screen only reads it. Refresh failures surface through the
/// VM's `error`, the same inline row the tasks page uses (spec §7).
///
/// [originLabels] is re-read whenever the set of origin conversations
/// changes (a conversation may have been titled since). [rootGesture] is
/// the shell's tab-swipe modifier, applied to the content only — never to
/// the top bar.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DecisionsScreen(
    viewModel: ItemsPanelViewModel,
    originLabels: suspend () -> Map<String, String>,
    onSelect: (String) -> Unit,
    onOpenConversation: (String) -> Unit,
    rootGesture: Modifier = Modifier,
    /// "Search everything for …": the Search tab with the same text.
    onSearchEverything: ((String) -> Unit)? = null,
    /// The approval key set-up card's model; `null` never shows the card.
    approvalKeyPrompt: ApprovalKeySetUpPrompt? = null,
    /// Opens Settings ▸ Approval keys: the card's Set Up and the bridge's
    /// notice's button ([ApprovalKeySetUpPrompt.openSetUpForm] says whether
    /// the set-up form opens with it).
    onSetUpApprovalKey: (() -> Unit)? = null,
) {
    val awaiting by viewModel.awaitingYou.collectAsStateWithLifecycle()
    val isSupported by viewModel.isSupported.collectAsStateWithLifecycle()
    val isRefreshing by viewModel.isRefreshing.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val coroutineScope = rememberCoroutineScope()
    var titles by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    // The search field's text. It survives a tab switch, like the web's.
    var query by rememberSaveable { mutableStateOf("") }
    // What the list is filtered by: the field's text once typing pauses, so
    // each key shows at once instead of waiting for the whole list to
    // re-filter and recompose. Clearing the field applies straight away.
    var filterQuery by remember { mutableStateOf(query) }
    LaunchedEffect(query) {
        if (query.isNotBlank()) delay(FILTER_DEBOUNCE_MS)
        filterQuery = query
    }

    val tab by viewModel.forYouTab.collectAsStateWithLifecycle()
    val decided by viewModel.decided.collectAsStateWithLifecycle()
    val decidedVisibleCount by viewModel.decidedVisibleCount.collectAsStateWithLifecycle()
    // Only while the Done tab shows, so the open list never pays for it.
    // While searching, the Done tab filters everything it knows rather than
    // the visible window, so a match further down is not hidden.
    val searching = filterQuery.isNotBlank()
    val closed = remember(tab, decided, decidedVisibleCount, searching) {
        when {
            tab != ForYouTab.CLOSED -> emptyList()
            searching -> decided
            else -> decided.take(decidedVisibleCount)
        }
    }
    // The spare-allowance backlog, only while its tab shows, like Done's.
    val spareAllowance by viewModel.spareAllowance.collectAsStateWithLifecycle()
    val spare = remember(tab, spareAllowance) { if (tab == ForYouTab.SPARE) spareAllowance else emptyList() }
    // The Done captions' clock, ticking only while that tab shows.
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(tab) {
        while (tab == ForYouTab.CLOSED) {
            now = Instant.now()
            delay(60_000)
        }
    }

    val origins = remember(awaiting, closed, spare) { (awaiting + closed + spare).map { it.originConvoID }.distinct() }
    LaunchedEffect(origins) {
        if (origins.isNotEmpty()) titles = runCatching { originLabels() }.getOrDefault(emptyMap())
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(ForYouCopy.TITLE) },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).then(rootGesture)) {
            MatronTimelineBackground()
            Column(Modifier.fillMaxSize()) {
                error?.let { message ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        IconButton(onClick = { viewModel.dismissError() }) { Icon(Icons.Filled.Close, contentDescription = "Dismiss") }
                    }
                }
                // Remembered: the Done clock and refresh state recompose this often,
                // and while searching Done filters the whole local history.
                // Rows are built once per list or title change, so each row's
                // lowercased search text is computed once, not on every key.
                val allOpenRows = remember(awaiting, titles) { awaiting.map { DecisionsRow(it, titles[it.originConvoID]) } }
                val allClosedRows = remember(closed, titles) { closed.map { DecisionsRow(it, titles[it.originConvoID]) } }
                val openRows = remember(allOpenRows, filterQuery) { allOpenRows.filter { decisionsRowMatches(it, filterQuery) } }
                val closedRows = remember(allClosedRows, filterQuery) { allClosedRows.filter { decisionsRowMatches(it, filterQuery) } }
                val spareRows = remember(spare, titles, filterQuery) {
                    spare.map { DecisionsRow(it, titles[it.originConvoID]) }.filter { decisionsRowMatches(it, filterQuery) }
                }
                // Read so the card follows the key's state and Not Now.
                approvalKeyPrompt?.let { prompt ->
                    prompt.center.status.collectAsStateWithLifecycle().value
                    prompt.center.state.collectAsStateWithLifecycle().value
                    prompt.center.deviceKeyID.collectAsStateWithLifecycle().value
                    prompt.snoozedAt.collectAsStateWithLifecycle().value
                }
                val setUpCard = approvalKeyPrompt?.card
                DecisionsListView(
                    model = DecisionsListModel(
                        rows = openRows,
                        isSupported = isSupported,
                        isRefreshing = isRefreshing,
                        tab = tab,
                        closed = closedRows,
                        closedTotalCount = if (searching) closedRows.size else decided.size,
                        query = query,
                        spare = spareRows,
                    ),
                    onQueryChange = { query = it },
                    onSearchEverything = onSearchEverything,
                    onSelect = onSelect,
                    onOpenConversation = onOpenConversation,
                    onRefresh = { coroutineScope.launch { viewModel.refresh() } },
                    onMarkSeen = { item -> coroutineScope.launch { viewModel.markSeen(item) } },
                    onAnswerConsent = { item, label -> coroutineScope.launch { viewModel.answerConsent(item, label) } },
                    onSelectTab = viewModel::selectForYouTab,
                    onShowMoreClosed = viewModel::showMoreDecided,
                    now = now,
                    header = if (setUpCard != null && onSetUpApprovalKey != null) {
                        {
                            ApprovalKeySetUpCard(
                                setUpCard,
                                onSetUp = onSetUpApprovalKey,
                                onNotNow = { approvalKeyPrompt.notNow() },
                            )
                        }
                    } else {
                        null
                    },
                    onSetUpApprovalKey = onSetUpApprovalKey,
                )
            }
        }
    }
}
