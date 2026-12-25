package chat.matron.android.viewmodels

import chat.matron.android.journal.JournalApiError
import chat.matron.android.journal.MissionsRefreshOutcome
import chat.matron.android.journal.NumberKind
import chat.matron.android.journal.NumberLookup
import chat.matron.android.models.ItemKind
import chat.matron.android.models.Mission
import chat.matron.android.models.TrackerItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/// "Go to #N": the parser and the two-step resolver behind the search's
/// number row and tracker links. The misses matter as much as the hits —
/// each must come back as one answer saying what the number is, or why it
/// will not open.
@OptIn(ExperimentalCoroutinesApi::class)
class GoToNumberTest {
    /// One fake "device + journal": what is local, what the journal says,
    /// and what each sync does. Every call is recorded so a test can prove
    /// what was NOT asked.
    private class World {
        val localItems = mutableMapOf<Int, TrackerItem>()
        val localMissions = mutableMapOf<Int, Mission>()
        val cachedMissionIDs = mutableSetOf<String>()
        var lookupAnswer: NumberLookup? = null
        var lookupError: Throwable = JournalApiError.NotFound
        var localReadError: Throwable? = null
        var itemResolution: TrackerItemLinkResolver.Resolution = TrackerItemLinkResolver.Resolution.NotSynced
        var refreshOutcome: MissionsRefreshOutcome = MissionsRefreshOutcome.Succeeded
        /// Whether a successful refresh lands the mission in the store.
        var refreshLandsMission = true
        var missionsSupported = true

        val lookups = mutableListOf<Int>()
        val itemResolves = mutableListOf<Int>()
        val refreshes = mutableListOf<String>()

        fun item(num: Int, title: String = "Fix the login form") {
            localItems[num] = TrackerItem(id = "i$num", num = num, kind = ItemKind.TASK, title = title, originConvoID = "c1")
        }

        fun mission(num: Int, title: String = "Launch the beta") {
            localMissions[num] = Mission(id = "m$num", num = num, title = title, originConvoID = "c1")
            cachedMissionIDs += "m$num"
        }

        val resolver = GoToNumberResolver(
            localItem = { num -> localReadError?.let { throw it }; localItems[num] },
            localMission = { num -> localReadError?.let { throw it }; localMissions[num] },
            lookup = { num ->
                lookups += num
                lookupAnswer ?: throw lookupError
            },
            resolveItem = { num -> itemResolves += num; itemResolution },
            missionCached = { it in cachedMissionIDs },
            refreshMission = { id ->
                refreshes += id
                if (refreshOutcome == MissionsRefreshOutcome.Succeeded && refreshLandsMission) cachedMissionIDs += id
                refreshOutcome
            },
            missionsSupported = { missionsSupported },
        )

        /// Finds [num] and opens what it names, as the search's number row
        /// and a tracker link do. `null` when nothing was found.
        suspend fun open(num: Int): GoToNumberResolver.Opened? =
            (resolver.find(num) as? GoToNumberResolver.Found.Hit)?.let { resolver.open(it.hit) }
    }

    // MARK: Parsing

    @Test
    fun parsesABareOrHashedNumber() {
        assertEquals(412, GoToNumberParser.parse("412"))
        assertEquals(412, GoToNumberParser.parse("#412"))
        assertEquals(412, GoToNumberParser.parse("  #412\n"))
        assertEquals(7, GoToNumberParser.parse(" 7 "))
        assertEquals(Int.MAX_VALUE, GoToNumberParser.parse("2147483647"))
    }

    @Test
    fun rejectsEverythingElse() {
        for (text in listOf(
            "", "   ", "#", "abc", "412a", "a412", "4 12", "# 412", "##412", "-412", "+412", "4.5",
            "0", "#0", "2147483648", "99999999999999999999", "number 412", "#412!",
        )) {
            assertNull("\"$text\"", GoToNumberParser.parse(text))
        }
    }

    // MARK: Find

    @Test
    fun aLocalItemIsFoundWithoutAskingTheJournal() = runTest {
        val w = World().apply { item(412) }
        assertEquals(
            GoToNumberResolver.Found.Hit(NumberHit(NumberKind.ITEM, 412, "Fix the login form", "i412")),
            w.resolver.find(412),
        )
        assertTrue(w.lookups.isEmpty())
    }

    @Test
    fun aLocalMissionIsFoundWithoutAskingTheJournal() = runTest {
        val w = World().apply { mission(7) }
        assertEquals(
            GoToNumberResolver.Found.Hit(NumberHit(NumberKind.MISSION, 7, "Launch the beta", "m7")),
            w.resolver.find(7),
        )
        assertTrue(w.lookups.isEmpty())
    }

    @Test
    fun aLocalMissAsksTheJournalOnce() = runTest {
        val w = World().apply {
            lookupAnswer = NumberLookup(NumberKind.MILESTONE, id = "ms1", num = 412, title = "Shipped", missionID = "m7", missionNum = 7)
        }
        assertEquals(
            GoToNumberResolver.Found.Hit(NumberHit(NumberKind.MILESTONE, 412, "Shipped", "ms1", missionID = "m7")),
            w.resolver.find(412),
        )
        assertEquals(listOf(412), w.lookups)
    }

    /// An older journal omits `num`; the number asked for stands in.
    @Test
    fun aLookupWithoutANumberKeepsTheOneAskedFor() = runTest {
        val w = World().apply { lookupAnswer = NumberLookup(NumberKind.ITEM, id = "i1") }
        assertEquals(GoToNumberResolver.Found.Hit(NumberHit(NumberKind.ITEM, 412, null, "i1")), w.resolver.find(412))
    }

    @Test
    fun a404IsMissingAndAnyOtherFailureIsFailed() = runTest {
        val w = World()
        assertEquals(GoToNumberResolver.Found.Missing, w.resolver.find(412))
        w.lookupError = JournalApiError.Transport("offline")
        val failed = w.resolver.find(412) as GoToNumberResolver.Found.Failed
        assertEquals("Couldn't look up #412. Try again in a moment.", failed.message)
        w.lookupError = IllegalStateException("")
        assertEquals(failed, w.resolver.find(412))
    }

    /// A broken local read must not hide a number the journal knows.
    @Test
    fun aThrowingLocalReadFallsThroughToTheJournal() = runTest {
        val w = World().apply {
            localReadError = IllegalStateException("store")
            lookupAnswer = NumberLookup(NumberKind.ITEM, id = "i1", num = 412)
        }
        assertTrue(w.resolver.find(412) is GoToNumberResolver.Found.Hit)
    }

    @Test
    fun cancellationIsNeverReportedAsAResult() = runTest {
        val w = World().apply { lookupError = CancellationException("dismissed") }
        try {
            w.resolver.find(412); fail("expected cancellation")
        } catch (e: CancellationException) {
            // expected
        }
        w.localReadError = CancellationException("dismissed")
        try {
            w.resolver.find(412); fail("expected cancellation")
        } catch (e: CancellationException) {
            // expected
        }
    }

    // MARK: Open (find + open)

    @Test
    fun anItemIsSyncedByNumberThenOpened() = runTest {
        val w = World().apply {
            lookupAnswer = NumberLookup(NumberKind.ITEM, id = "i412", num = 412)
            itemResolution = TrackerItemLinkResolver.Resolution.Open("i412")
        }
        assertEquals(GoToNumberResolver.Opened.Target(GoToTarget.Item("i412")), w.open(412))
        assertEquals(listOf(412), w.itemResolves)
    }

    @Test
    fun anItemThatWillNotSyncExplainsItself() = runTest {
        val w = World().apply { lookupAnswer = NumberLookup(NumberKind.ITEM, id = "i412", num = 412) }
        assertEquals(GoToNumberResolver.Opened.Message("Item #${412} isn't on this device yet."), w.open(412))
        w.itemResolution = TrackerItemLinkResolver.Resolution.Failed("offline")
        assertEquals(GoToNumberResolver.Opened.Message("Couldn't open item #${412} — offline"), w.open(412))
    }

    @Test
    fun aCachedMissionOpensWithoutARefresh() = runTest {
        val w = World().apply { mission(7) }
        assertEquals(GoToNumberResolver.Opened.Target(GoToTarget.Mission("m7")), w.open(7))
        assertTrue(w.refreshes.isEmpty()); assertTrue(w.lookups.isEmpty())
    }

    @Test
    fun anUncachedMissionIsFetchedFirst() = runTest {
        val w = World().apply { lookupAnswer = NumberLookup(NumberKind.MISSION, id = "m7", num = 7) }
        assertEquals(GoToNumberResolver.Opened.Target(GoToTarget.Mission("m7")), w.open(7))
        assertEquals(listOf("m7"), w.refreshes)
    }

    @Test
    fun aMissionThatCannotBeFetchedExplainsItself() = runTest {
        val w = World().apply {
            lookupAnswer = NumberLookup(NumberKind.MISSION, id = "m7", num = 7)
            refreshOutcome = MissionsRefreshOutcome.Failed("offline")
        }
        assertEquals(GoToNumberResolver.Opened.Message("Couldn't open #7 — offline"), w.open(7))
        w.refreshOutcome = MissionsRefreshOutcome.Stopped
        assertEquals(GoToNumberResolver.Opened.Message("Couldn't open #7"), w.open(7))
        w.refreshOutcome = MissionsRefreshOutcome.Succeeded
        w.refreshLandsMission = false
        assertEquals(
            "a refresh that left nothing to show",
            GoToNumberResolver.Opened.Message("Couldn't open #7"),
            w.open(7),
        )
        w.refreshOutcome = MissionsRefreshOutcome.Unsupported
        assertEquals(GoToNumberResolver.Opened.Message(GoToNumberCopy.missionsUnsupported(7)), w.open(7))
    }

    @Test
    fun aMissionOnAJournalWithoutMissionsSaysSo() = runTest {
        val w = World().apply { mission(7); missionsSupported = false }
        assertEquals(
            GoToNumberResolver.Opened.Message("#7 is a mission. Missions aren't available on this server."),
            w.open(7),
        )
        assertTrue(w.refreshes.isEmpty())
    }

    @Test
    fun aMilestoneOpensItsMission() = runTest {
        val w = World().apply {
            lookupAnswer = NumberLookup(NumberKind.MILESTONE, id = "ms1", num = 412, missionID = "m7", missionNum = 7)
        }
        assertEquals(GoToNumberResolver.Opened.Target(GoToTarget.Mission("m7")), w.open(412))
        assertEquals("the mission is fetched, not the milestone", listOf("m7"), w.refreshes)
    }

    @Test
    fun aMilestoneWithoutAMissionCannotOpen() = runTest {
        val w = World().apply { lookupAnswer = NumberLookup(NumberKind.MILESTONE, id = "ms1", num = 412) }
        assertEquals(GoToNumberResolver.Opened.Message("Couldn't open #412"), w.open(412))
        assertTrue(w.refreshes.isEmpty())
    }

    @Test
    fun aProjectIsFoundButNeverOpened() = runTest {
        val w = World().apply { lookupAnswer = NumberLookup(NumberKind.PROJECT, id = "p1", num = 412, title = "Beta") }
        assertEquals(
            GoToNumberResolver.Found.Hit(NumberHit(NumberKind.PROJECT, 412, "Beta", "p1")),
            w.resolver.find(412),
        )
        assertEquals(
            GoToNumberResolver.Opened.Message("#412 is a project. Projects aren't available in this app yet."),
            w.open(412),
        )
    }

    @Test
    fun copy() {
        assertEquals("Nothing is numbered 412.", GoToNumberCopy.nothingNumbered(412))
        assertEquals("Couldn't look up #412. Try again in a moment.", GoToNumberCopy.lookupFailed(412))
        assertEquals("Projects aren't available in this app yet.", GoToNumberCopy.PROJECT_NOTE)
        assertEquals("#412 is a project. Projects aren't available in this app yet.", GoToNumberCopy.project(412))
        assertEquals("#412 · Item", GoToNumberCopy.hitHeading(NumberHit(NumberKind.ITEM, 412, null, "i1")))
        assertEquals("#7 · Mission", GoToNumberCopy.hitHeading(NumberHit(NumberKind.MISSION, 7, null, "m7")))
        assertEquals("#9 · Milestone", GoToNumberCopy.hitHeading(NumberHit(NumberKind.MILESTONE, 9, null, "ms9")))
        assertEquals("#3 · Project", GoToNumberCopy.hitHeading(NumberHit(NumberKind.PROJECT, 3, null, "p3")))
    }
}
