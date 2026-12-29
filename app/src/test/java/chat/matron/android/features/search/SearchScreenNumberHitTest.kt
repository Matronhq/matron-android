package chat.matron.android.features.search

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import chat.matron.android.designsystem.MatronAppearance
import chat.matron.android.designsystem.MatronTheme
import chat.matron.android.journal.NumberKind
import chat.matron.android.viewmodels.NumberHit
import chat.matron.android.viewmodels.SearchViewModel
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/// A number that was merged into another: the journal answers `412` with
/// #415, and the search treats that as the answer for `412`.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SearchScreenNumberHitTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val merged = NumberHit(NumberKind.PROJECT, 415, "Docs site launch", "p415")
    private val opened = mutableListOf<NumberHit>()
    /// When set, every lookup parks here until the test completes it.
    private var gate: CompletableDeferred<Unit>? = null

    private fun show() = compose.setContent {
        MatronTheme(MatronAppearance.Light) {
            SearchScreen(
                viewModel = viewModel,
                onSelectChat = {}, onSelectMessage = {},
                onSelectNumber = { opened += it; null },
                onBack = null, liveChats = emptyList(),
            )
        }
    }

    private val viewModel = SearchViewModel(search = null, allChats = emptyList()) { gate?.await(); merged }

    private fun type(text: String) = compose.onNode(hasSetTextAction()).performTextReplacement(text)

    @Test
    fun enterOpensWhatAMergedNumberBecame() {
        show()
        type("412")
        compose.onNodeWithText("#415 · Project").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.runOnIdle { assertEquals(listOf(merged), opened) }
    }

    @Test
    fun theRowStaysWhileTheSameNumberIsAskedAgain() {
        show()
        type("412")
        gate = CompletableDeferred()
        type("412 ")
        compose.onNodeWithText("#415 · Project").assertIsDisplayed()
    }

    @Test
    fun anotherNumberNeverShowsOrOpensTheOldHit() {
        show()
        type("412")
        gate = CompletableDeferred()
        for (text in listOf("41", "415", "412 passed")) {
            type(text)
            compose.onNodeWithText("#415 · Project").assertDoesNotExist()
            compose.onNode(hasSetTextAction()).performImeAction()
        }
        compose.runOnIdle { assertEquals(emptyList<NumberHit>(), opened) }
    }
}
