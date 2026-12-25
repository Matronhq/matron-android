package chat.matron.android.viewmodels

import chat.matron.android.journal.JournalApiError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/// The shared rules every journal-held setting follows; the per-setting
/// tests cover how each one reads, writes and hears its value.
class JournalSettingViewModelTest {
    /// A journal whose reads and saves can be held back and answered one at
    /// a time.
    private class Journal(var stored: Int? = 30) {
        val saves = mutableListOf<Int>()
        val heldSaves = ArrayDeque<CompletableDeferred<Result<Unit>>>()
        var holdSaves = false
        var heldRead: CompletableDeferred<Int?>? = null

        suspend fun read(): Int? = heldRead?.await() ?: stored

        suspend fun write(value: Int): Int? {
            saves += value
            if (holdSaves) CompletableDeferred<Result<Unit>>().also { heldSaves.addLast(it) }.await().getOrThrow()
            stored = value
            return stored
        }

        fun model(scope: CoroutineScope) =
            JournalSettingViewModel(read = { read() }, write = { write(it) }, updates = null, scope = scope)
    }

    private fun loaded(value: Int) = JournalSettingViewModel.State.Loaded(value)

    @Test
    fun aSettingWithoutLiveFramesOnlyReads() = runBlocking {
        val vm = Journal().model(this)
        assertNull(vm.current.value)
        vm.start()
        waitUntil { vm.state.value is JournalSettingViewModel.State.Loaded }
        assertEquals(loaded(30), vm.state.value)
        assertEquals(30, vm.current.value)

        val without = Journal(stored = null).model(this)
        without.load()
        assertEquals(JournalSettingViewModel.State.Unsupported, without.state.value)
        assertNull(without.current.value)
    }

    @Test
    fun whenQueuedSavesBothFailItGoesBackToTheConfirmedValueNotTheUnsavedPick() = runBlocking {
        val journal = Journal().apply { holdSaves = true }
        val vm = journal.model(this)
        vm.load()
        val first = launch { vm.save(14) }
        waitUntil { journal.heldSaves.size == 1 }
        val second = launch { vm.save(90) }
        waitUntil { vm.state.value == loaded(90) }
        assertTrue(vm.isSaving.value)

        journal.heldSaves.removeFirst().complete(Result.failure(JournalApiError.Transport("offline")))
        first.join()
        assertEquals("the later pick still shows", loaded(90), vm.state.value)
        assertTrue("the second save is still to come", vm.isSaving.value)
        assertNull("only the latest save reports", vm.error.value)

        waitUntil { journal.heldSaves.size == 1 }
        assertEquals(listOf(14, 90), journal.saves)
        journal.heldSaves.removeFirst().complete(Result.failure(JournalApiError.Transport("offline")))
        second.join()
        assertEquals("14 was never stored", loaded(30), vm.state.value)
        assertNotNull(vm.error.value)
        assertFalse(vm.isSaving.value)
    }

    @Test
    fun aCancelledSaveGoesBackToTheConfirmedValue() = runBlocking {
        val journal = Journal().apply { holdSaves = true }
        val vm = journal.model(this)
        vm.load()
        val save = launch { vm.save(14) }
        waitUntil { journal.heldSaves.size == 1 }
        save.cancel()
        save.join()
        assertEquals(loaded(30), vm.state.value)
        assertNull(vm.error.value)
        assertFalse(vm.isSaving.value)
    }

    @Test
    fun aReadAnsweredAfterASavesAnswerDoesNotOverwriteIt() = runBlocking {
        val journal = Journal().apply { holdSaves = true }
        val vm = journal.model(this)
        vm.load()
        val save = launch { vm.save(14) }
        waitUntil { journal.heldSaves.size == 1 }

        val staleAnswer = CompletableDeferred<Int?>()
        journal.heldRead = staleAnswer
        val readStarted = CompletableDeferred<Unit>()
        val load = launch { readStarted.complete(Unit); vm.load() }
        readStarted.await()
        journal.heldSaves.removeFirst().complete(Result.success(Unit))
        save.join()
        assertEquals(loaded(14), vm.state.value)

        staleAnswer.complete(30) // read by the journal before it stored 14
        load.join()
        assertEquals(loaded(14), vm.state.value)
    }

    @Test
    fun aReadClearsAnEarlierSaveError() = runBlocking {
        val journal = Journal().apply { holdSaves = true }
        val vm = journal.model(this)
        vm.load()
        val save = launch { vm.save(14) }
        waitUntil { journal.heldSaves.size == 1 }
        journal.heldSaves.removeFirst().complete(Result.failure(JournalApiError.Transport("offline")))
        save.join()
        assertNotNull(vm.error.value)

        vm.load()
        assertEquals(loaded(30), vm.state.value)
        assertNull(vm.error.value)
    }
}
