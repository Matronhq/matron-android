package chat.matron.android.viewmodels

import chat.matron.android.journal.JournalApiError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/// One setting the journal holds, as a Settings row shows and changes it.
/// Read when the row appears ([start]), kept up to date by live frames while
/// it shows (for a setting that has them), and saved optimistically: the
/// row moves at once, the journal is told second, and a failure puts it back
/// and says why.
///
/// Which answer wins when they race:
/// - A read only lands if nothing newer appeared while it was in flight: no
///   save, no live frame, no save's answer.
/// - Saves go out one at a time, in the order they were made, so the journal
///   ends on the latest.
/// - A save's answer, or the way back after a failed or cancelled save, only
///   lands while nothing newer (a later save, a live frame) has replaced it.
///   The way back is to the value the journal last confirmed, not to
///   whatever showed before the save, which may itself be an unsaved pick.
open class JournalSettingViewModel<T : Any>(
    /// The journal's value; null from a journal that does not offer the
    /// setting.
    private val read: suspend () -> T?,
    /// Saves a value and returns what the journal stored; null when its
    /// answer does not say.
    private val write: suspend (T) -> T?,
    /// Live frames carrying the value, null in a frame that says nothing
    /// about it. Null for a setting without live frames.
    private val updates: (() -> Flow<T?>)?,
    private val scope: CoroutineScope,
) {
    sealed interface State<out T> {
        /// Not loaded yet, or the load failed: nothing to show.
        data object Loading : State<Nothing>
        /// The journal does not offer the setting (a 404, or a read
        /// without it): the row is not shown.
        data object Unsupported : State<Nothing>
        data class Loaded<out T>(val value: T) : State<T>
    }

    private val _state = MutableStateFlow<State<T>>(State.Loading)
    val state: StateFlow<State<T>> = _state.asStateFlow()

    private val _current = MutableStateFlow<T?>(null)
    /// [state]'s value while loaded, else null, for a row that hides
    /// without one.
    val current: StateFlow<T?> = _current.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    /// A save is in flight or waiting for its turn.
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    /// Why the last save failed. Cleared by the next save and by the next
    /// value from the journal.
    val error: StateFlow<String?> = _error.asStateFlow()

    private var jobs = listOf<Job>()
    private val writes = Mutex()
    private var pendingSaves = 0

    /// Bumped by every save, every live frame and every save's answer that
    /// lands. A read, a save's answer or a way back only lands if nothing
    /// bumped it since it started.
    private var epoch = 0L
    /// The value the journal last confirmed (read, frame, save's answer).
    private var confirmed: T? = null
    /// Bumped by every value read or heard in a frame, so the answer to a
    /// save sent before one does not overwrite it as [confirmed].
    private var heard = 0L

    fun start() {
        stop()
        jobs = listOfNotNull(
            // Subscribed before the read goes out, so a change that lands
            // while it is in flight is not lost behind its answer.
            updates?.let { frames -> scope.launch { frames().collect { receive(it) } } },
            scope.launch { load() },
        )
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs = emptyList()
    }

    suspend fun load() {
        val started = epoch
        try {
            val value = read()
            if (epoch != started) return
            if (value == null) show(State.Unsupported) else confirm(value)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: JournalApiError.NotFound) {
            if (epoch == started) show(State.Unsupported)
        } catch (_: Throwable) {
            // Keep whatever was showing: a flaky read must not flip or hide
            // the setting.
        }
    }

    /// A value from a live frame: the journal's word is final. Null (a frame
    /// that carries only other settings) says nothing about this one.
    fun receive(value: T?) {
        value ?: return
        epoch++
        confirm(value)
    }

    /// Shows [value] at once and saves it. Returns once this save has been
    /// answered (or has failed).
    suspend fun save(value: T) {
        val before = (_state.value as? State.Loaded)?.value ?: return
        if (before == value) return
        val sent = ++epoch
        show(State.Loaded(value))
        _error.value = null
        pendingSaves++
        _isSaving.value = true
        try {
            writes.withLock {
                val heardAtSend = heard
                val stored = write(value) ?: return@withLock
                if (heard == heardAtSend) confirmed = stored
                if (epoch == sent) {
                    epoch++
                    show(State.Loaded(stored))
                }
            }
        } catch (cancel: CancellationException) {
            // It may never have reached the journal: show what it last said.
            if (epoch == sent) show(State.Loaded(confirmed ?: before))
            throw cancel
        } catch (error: Throwable) {
            if (epoch == sent) {
                show(State.Loaded(confirmed ?: before))
                _error.value = "Couldn't save the setting: ${error.message ?: error}"
            }
        } finally {
            _isSaving.value = --pendingSaves > 0
        }
    }

    private fun confirm(value: T) {
        heard++
        confirmed = value
        show(State.Loaded(value))
        _error.value = null
    }

    private fun show(state: State<T>) {
        _state.value = state
        _current.value = (state as? State.Loaded)?.value
    }
}
