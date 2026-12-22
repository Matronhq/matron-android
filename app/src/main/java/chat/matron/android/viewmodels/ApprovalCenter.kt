package chat.matron.android.viewmodels

import chat.matron.android.journal.JournalApiError
import chat.matron.android.journal.approvals.ApprovalError
import chat.matron.android.journal.approvals.ApprovalKeyAttachRequestDTO
import chat.matron.android.journal.approvals.ApprovalKeyDTO
import chat.matron.android.journal.approvals.ApprovalKeyEncoding
import chat.matron.android.journal.approvals.ApprovalKeyError
import chat.matron.android.journal.approvals.ApprovalKeyFailure
import chat.matron.android.journal.approvals.ApprovalKeyKind
import chat.matron.android.journal.approvals.ApprovalKeyRequestDTO
import chat.matron.android.journal.approvals.ApprovalKeysProviding
import chat.matron.android.journal.approvals.ApprovalKeysState
import chat.matron.android.journal.approvals.ApprovalRequest
import chat.matron.android.journal.approvals.ApprovalSigner
import chat.matron.android.journal.approvals.ApprovalSigningKey
import chat.matron.android.journal.approvals.ApprovalStatement
import chat.matron.android.journal.approvals.ApprovalSubjects
import chat.matron.android.journal.approvals.SignedApproval
import chat.matron.android.platform.ApprovalKeyProviding
import chat.matron.android.platform.ApprovalKeyStore
import chat.matron.android.platform.StoredApprovalKey
import java.util.UUID
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/// The one place that knows the account's approval keys and this device's
/// own, and turns "sign this" into `{statement, signature}`: it reads the
/// keys, shows the user what is being approved ([prompt], drawn by the
/// confirm sheet), and only once they confirm fetches a nonce and asks the
/// device's key, behind a strong biometric, to sign.
///
/// View models ask it through [sign] (or [signer]); none of them builds a
/// statement. Ported from matron-apple's `ApprovalCenter`.
class ApprovalCenter(
    private val api: ApprovalKeysProviding,
    private val keys: ApprovalKeyProviding,
    private val store: ApprovalKeyStore,
    /// The account's name, as signed in with.
    private val user: String,
    /// This sign-in's device id.
    private val deviceID: Long?,
    /// What this device's key is called on the account.
    deviceName: String,
    /// The journal as statements name it, from the server address, for when
    /// the keys cannot be read (a locked account answers every read with
    /// 423). The journal's own answer wins whenever there is one.
    private val journalHost: String? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /// Where this device stands.
    sealed interface Status {
        /// The keys have not been read yet.
        data object Unknown : Status
        /// The server has approval keys switched off.
        data object Disabled : Status
        /// This device cannot hold a key; [advice] says what to do instead.
        data class Unavailable(val advice: String) : Status
        /// No key on the account: nothing needs a signature yet.
        data object NoAccountKey : Status
        /// The account has a key; this device has none and cannot approve.
        data object NoDeviceKey : Status
        /// This device asked for its key to be added and waits for a device
        /// that has one to approve it.
        data object WaitingForApproval : Status
        /// This device holds a key the account has, but it is not attached
        /// to this sign-in (the device signed in again). It is attached
        /// before it signs anything else.
        data object NeedsAttach : Status
        data object Ready : Status
        /// This device's key was removed from the account.
        data object Revoked : Status
        /// This device's key was destroyed by a change to its biometrics.
        data object Invalidated : Status
    }

    /// What the confirm sheet shows.
    data class Prompt(
        val id: String,
        val request: ApprovalRequest,
        /// "fingerprint" or "biometrics".
        val method: String,
        /// The fingerprint of the key that will sign.
        val fingerprint: String,
        /// This device's key is re-attached to the sign-in first, which asks
        /// for the biometric once more.
        val attachesFirst: Boolean,
    )

    private val deviceName = deviceName.take(40)

    private val _state = MutableStateFlow<ApprovalKeysState?>(null)
    val state: StateFlow<ApprovalKeysState?> = _state.asStateFlow()

    private val _status = MutableStateFlow<Status>(Status.Unknown)
    val status: StateFlow<Status> = _status.asStateFlow()

    /// The request waiting for the user's confirmation, if any.
    private val _prompt = MutableStateFlow<Prompt?>(null)
    val prompt: StateFlow<Prompt?> = _prompt.asStateFlow()

    /// True from the user's confirmation until the signature is made.
    private val _isSigning = MutableStateFlow(false)
    val isSigning: StateFlow<Boolean> = _isSigning.asStateFlow()

    /// Why the last try at signing failed, shown on the sheet, which stays up
    /// for another try.
    private val _promptError = MutableStateFlow<String?>(null)
    val promptError: StateFlow<String?> = _promptError.asStateFlow()

    /// The fingerprint and id of this device's key, enrolled or not.
    private val _deviceKeyID = MutableStateFlow<String?>(null)
    val deviceKeyID: StateFlow<String?> = _deviceKeyID.asStateFlow()
    val deviceFingerprint: String? get() = _deviceKeyID.value?.let(ApprovalKeyEncoding::fingerprint)

    /// The last read of the keys failed with this.
    private val _loadError = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    private var decision: CompletableDeferred<Boolean>? = null
    private val turns = Mutex()

    init {
        noteDeviceKey(store.load())
    }

    /// The biometric's name in sentences, when this device can hold a key.
    val method: String? get() = keys.availability.method

    /// Whether a guarded request will need a signature: the account has a
    /// key. False until the keys have been read.
    val accountHasKey: Boolean get() = _state.value?.hasActiveKey ?: false

    /// Whether this device can sign right now (after an attach, if needed).
    val canSign: Boolean get() = _status.value == Status.Ready || _status.value == Status.NeedsAttach

    // MARK: Reading

    /// Reads the account's keys. Called after sign-in, when the keys screen
    /// opens and before every signature.
    suspend fun refresh() {
        runCatching { load() }.onFailure { if (it is CancellationException) throw it }
    }

    /// A read that is the newest one: when another read started after it
    /// (a refresh racing this signature), that one's answer is what counts,
    /// so read again. Bounded: a list read forever overtaken is an error.
    private suspend fun loadLatest(): ApprovalKeysState {
        repeat(3) {
            val before = loads.get()
            val state = load()
            if (loads.get() == before + 1) return state
        }
        throw JournalApiError.Transport("the approval keys kept changing; try again")
    }

    private suspend fun load(): ApprovalKeysState {
        val mine = loads.incrementAndGet()
        try {
            val fresh = api.approvalKeys()
            // Only the latest read publishes: an older answer arriving last
            // must not rewind the list (a key just added or removed).
            if (loads.get() != mine) return fresh
            _state.value = fresh
            fresh.journal?.let { if (store.lastJournal != it) store.lastJournal = it }
            _loadError.value = null
            recompute()
            _publishedRead.value = mine
            return fresh
        } catch (_: JournalApiError.NotFound) {
            // A server from before approval keys has no such route: no
            // account on it has a key, so nothing needs a signature. (A
            // server that has keys enforces them itself: an unsigned request
            // it needed signed is refused, never applied.)
            if (loads.get() != mine) return ApprovalKeysState(enabled = false, journal = null, keys = emptyList())
            val absent = ApprovalKeysState(enabled = false, journal = null, keys = emptyList())
            _state.value = absent
            _loadError.value = null
            recompute()
            _publishedRead.value = mine
            return absent
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (loads.get() == mine) _loadError.value = e.message ?: e.toString()
            throw e
        }
    }
    private val loads = java.util.concurrent.atomic.AtomicLong(0)

    /// Reads are numbered as they start; [publishedRead] is the number of
    /// the latest one whose answer was published (an overtaken read's is
    /// dropped). Together they tell a caller when a read newer than some
    /// moment has landed.
    val readsStarted: Long get() = loads.get()
    private val _publishedRead = MutableStateFlow(0L)
    val publishedRead: StateFlow<Long> = _publishedRead.asStateFlow()

    private fun noteDeviceKey(stored: StoredApprovalKey?) {
        _deviceKeyID.value = stored?.keyID
    }

    private fun usable(stored: StoredApprovalKey): Boolean = runCatching { keys.signingKey(stored) }.isSuccess

    private fun recompute() {
        val stored = store.load()
        noteDeviceKey(stored)
        val state = _state.value ?: run { _status.value = Status.Unknown; return }
        if (!state.enabled) { _status.value = Status.Disabled; return }
        val listed = stored?.let { state.key(it.keyID) }
        if (stored != null && listed != null) {
            val availability = keys.availability
            _status.value = when {
                !listed.isLive -> Status.Revoked
                !usable(stored) -> Status.Invalidated
                // The key is fine but nothing can unlock it now (the strong
                // biometrics were removed): it cannot sign, so the screen
                // offers what a device without a key gets.
                availability is chat.matron.android.platform.ApprovalKeyAvailability.Unavailable ->
                    Status.Unavailable(availability.advice)
                listed.deviceID == deviceID && deviceID != null -> Status.Ready
                else -> Status.NeedsAttach
            }
            return
        }
        // Waiting only while the key it asked for still works: one a
        // biometric change destroyed must not be approved.
        if (stored != null && state.requests.any { it.keyID == stored.keyID } && usable(stored)) {
            _status.value = Status.WaitingForApproval
            return
        }
        val availability = keys.availability
        if (availability is chat.matron.android.platform.ApprovalKeyAvailability.Unavailable) {
            _status.value = Status.Unavailable(availability.advice)
            return
        }
        _status.value = if (state.hasActiveKey) Status.NoDeviceKey else Status.NoAccountKey
    }

    // MARK: Signing

    /// Signs [request] after the user confirms it. Returns null when the
    /// account has no approval key: the request then goes unsigned, as it
    /// always did. Throws [ApprovalKeyFailure.Cancelled] when the user backs
    /// out, [ApprovalError] when the account has a key and this device cannot
    /// sign, and the read's own error when the keys cannot be read (never
    /// silently unsigned).
    suspend fun sign(request: ApprovalRequest): SignedApproval? {
        val state = loadLatest()
        if (!state.hasActiveKey) return null
        val journal = state.journal
        if (!state.enabled || journal == null) throw ApprovalError.Disabled
        val stored = store.load() ?: throw ApprovalError.NoKeyOnThisDevice
        val listed = state.key(stored.keyID) ?: throw ApprovalError.NoKeyOnThisDevice
        if (!listed.isLive) throw ApprovalError.KeyRevoked
        val key = keys.signingKey(stored)
        return confirmAndSign(request, stored, key, journal, attached = listed.deviceID == deviceID && deviceID != null)
    }

    /// The signer the view models call.
    val signer: ApprovalSigner get() = { request -> sign(request) }

    /// Signs a statement that unlocks the account, from a device the lock
    /// froze. The account's keys cannot be read while it is locked, so this
    /// signs with the key this device holds, without reading them, and never
    /// re-attaches first (the journal only lets a device unlock with a key
    /// already attached to it).
    suspend fun signUnlock(since: Long, detail: String): SignedApproval {
        val stored = store.load() ?: throw ApprovalError.NoKeyOnThisDevice
        val journal = _state.value?.journal ?: store.lastJournal ?: journalHost ?: throw ApprovalError.Disabled
        val key = keys.signingKey(stored)
        val request = ApprovalRequest(
            kind = ApprovalStatement.Kind.Account, subject = ApprovalSubjects.clearPanic(since),
            headline = "Unlock this account", detail = detail,
        )
        return confirmAndSign(request, stored, key, journal, attached = true)
    }

    /// Shows [request] on the confirm sheet and signs it once the user
    /// confirms, re-attaching the key first when it is not attached.
    private suspend fun confirmAndSign(
        request: ApprovalRequest,
        stored: StoredApprovalKey,
        key: ApprovalSigningKey,
        journal: String,
        attached: Boolean,
    ): SignedApproval = turns.withLock {
        // What the sheet shows is what is signed: a copy the caller cannot
        // change while the user reads it.
        @Suppress("NAME_SHADOWING")
        val request = request.copy(subject = request.subject.toMap())
        // Another signature may have re-attached the key while this one
        // waited for its turn.
        var isAttached = attached || _state.value?.key(stored.keyID)?.let { it.deviceID == deviceID && deviceID != null } == true
        _promptError.value = null
        _prompt.value = Prompt(
            id = UUID.randomUUID().toString(), request = request, method = method ?: "biometrics",
            fingerprint = ApprovalKeyEncoding.fingerprint(stored.keyID), attachesFirst = !isAttached,
        )
        try {
            while (true) {
                val answer = CompletableDeferred<Boolean>()
                decision = answer
                val confirmed = answer.await()
                if (!confirmed) throw ApprovalKeyFailure.Cancelled
                _isSigning.value = true
                _promptError.value = null
                try {
                    if (!isAttached) {
                        attach(key, journal)
                        isAttached = true
                        // A further try signs only the request itself.
                        _prompt.value = _prompt.value?.copy(attachesFirst = false)
                    }
                    return@withLock statement(request, key, journal)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: ApprovalKeyFailure.Cancelled) {
                    // They backed out of the biometric prompt, not of the
                    // request: the sheet stays, for another try or its Cancel.
                    _isSigning.value = false
                } catch (e: Throwable) {
                    _isSigning.value = false
                    _promptError.value = e.message ?: e.toString()
                    if (e is ApprovalKeyFailure.Invalidated) recompute()
                }
            }
            @Suppress("UNREACHABLE_CODE")
            throw IllegalStateException()
        } finally {
            decision = null
            _prompt.value = null
            _promptError.value = null
            _isSigning.value = false
        }
    }

    /// The confirm sheet's primary button.
    fun confirm() {
        decision?.complete(true)
    }

    /// The confirm sheet's Cancel, and its dismissal.
    fun cancel() {
        decision?.complete(false)
    }

    private suspend fun statement(request: ApprovalRequest, key: ApprovalSigningKey, journal: String): SignedApproval {
        val nonce = api.approvalNonce()
        val statement = ApprovalStatement(
            kind = request.kind, journal = journal, user = user, keyID = key.keyID,
            nonce = nonce.nonce, signedAt = now(), subject = request.subject,
        )
        return statement.signed(key, reason(request))
    }

    private suspend fun attach(key: ApprovalSigningKey, journal: String) {
        val request = ApprovalRequest(
            kind = ApprovalStatement.Kind.Account, subject = ApprovalSubjects.attachKey(key.keyID),
            headline = "Re-attach this device's approval key",
        )
        api.attachApprovalKey(statement(request, key, journal))
        runCatching { load() }
    }

    // MARK: Keys

    /// The key this device will enrol: one made earlier that the account has
    /// never seen (a refused try), else a new one. Null when the account
    /// already lists this device's key as live: there is nothing to enrol,
    /// and that key is never replaced behind the user's back. Read from a
    /// fresh list, so a stale one can never destroy a key the account trusts.
    private suspend fun keyToEnrol(): StoredApprovalKey? {
        val state = load()
        val stored = store.load()
        if (stored != null) {
            val listed = state.key(stored.keyID)
            if (listed?.isLive == true) return null
            if (listed == null && usable(stored)) return stored
            // Removed from the account (it can never be added back), or
            // destroyed by a biometric change: a new one replaces it.
            keys.destroy(stored)
        }
        val made = keys.create()
        store.save(made)
        noteDeviceKey(made)
        return made
    }

    /// Sets this device's key up with the password and a code from the
    /// authenticator: the first key on an account, and the way back when no
    /// device with a key is left.
    suspend fun enrol(password: String, code: String) {
        val stored = keyToEnrol() ?: return refresh()
        try {
            api.enrolApprovalKey(stored.publicKey, deviceName, password, code)
        } catch (e: Throwable) {
            if (settledKeyExists(e, stored)) return
            refresh()
            throw e
        }
        refresh()
    }

    /// Asks for this device's key to be added by a device that already has
    /// one. The other device shows this key's fingerprint; the user compares
    /// the two and approves there, within ten minutes.
    suspend fun requestFromAnotherDevice() {
        val stored = keyToEnrol() ?: return refresh()
        try {
            api.requestApprovalKey(stored.publicKey, deviceName)
        } catch (e: Throwable) {
            if (settledKeyExists(e, stored)) return
            refresh()
            throw e
        }
        refresh()
    }

    /// `409 key_exists`: this key is, or was, enrolled. Decided on a fresh
    /// read of the account's keys, never on the refusal alone: listed and live
    /// (an earlier enrolment whose answer was lost), it is kept and the
    /// enrolment counts as done (true); listed as removed, or not listed (it
    /// can never be added here), it is dropped so the next try makes a new
    /// one. When the keys cannot be read, the key is kept.
    private suspend fun settledKeyExists(error: Throwable, stored: StoredApprovalKey): Boolean {
        if (error !is ApprovalKeyError.KeyExists) return false
        val state = runCatching { load() }.getOrNull() ?: return false
        if (state.key(stored.keyID)?.isLive == true) return true
        if (store.load()?.keyID == stored.keyID) {
            keys.destroy(stored)
            store.delete()
            recompute()
        }
        return false
    }

    /// Approves another device's request, signing for the fingerprint the
    /// user has compared. A passkey's request is signed over the subject the
    /// journal published, and only when that subject says exactly what the
    /// sheet shows; anything else is refused before the sheet, and before
    /// the biometric is asked for.
    suspend fun approve(request: ApprovalKeyRequestDTO) {
        val asked = request.device?.let { "Asked from ${it.line()}." }
        val toSign = when {
            request.isPasskey -> {
                val subject = ApprovalSubjects.passkeyEnrolment(
                    published = request.subject, keyID = request.keyID, name = request.name,
                    origin = request.origin, rpID = request.rpID, synced = request.synced,
                ) ?: throw ApprovalError.SubjectMismatch(UNREADABLE_REQUEST)
                ApprovalRequest(
                    kind = ApprovalStatement.Kind.Account, subject = subject,
                    headline = "Add a passkey for ${request.name}",
                    detail = listOfNotNull(
                        asked,
                        "For ${request.origin}",
                        if (request.synced == true) {
                            "Synced passkey: it can be copied to the browser's cloud account."
                        } else {
                            "This device only: the passkey stays on the device that made it."
                        },
                        "Check that the browser shows the fingerprint ${request.fingerprint}. A passkey can approve " +
                            "step-up questions in that browser; it can't add keys or change the account.",
                    ).joinToString("\n"),
                )
            }
            request.isEnclave -> {
                val subject = ApprovalSubjects.enclaveEnrolment(request.subject, request.keyID)
                    ?: throw ApprovalError.SubjectMismatch(UNREADABLE_REQUEST)
                ApprovalRequest(
                    kind = ApprovalStatement.Kind.Account, subject = subject,
                    headline = "Add an approval key for ${request.name}",
                    detail = listOfNotNull(
                        asked,
                        "Check that ${request.name} shows the fingerprint ${request.fingerprint}. " +
                            "Once added, that device can approve dangerous actions.",
                    ).joinToString("\n"),
                )
            }
            // A kind this app does not know: it cannot say what approving it means.
            else -> throw ApprovalError.SubjectMismatch(UNREADABLE_REQUEST)
        }
        val approval = sign(toSign) ?: throw ApprovalError.NoKeyOnThisDevice
        api.approveApprovalKeyRequest(request.id, approval)
        refresh()
    }

    /// A request to move a passkey, as it may be shown and approved: only
    /// for a key the account lists as a live passkey, and under that key's
    /// own name and origin, never the request's. Null otherwise.
    fun attachRequestAsListed(request: ApprovalKeyAttachRequestDTO): ApprovalKeyAttachRequestDTO? {
        val listed = _state.value?.key(request.keyID)?.takeIf { it.isPasskey && it.isLive } ?: return null
        return request.copy(name = listed.name, origin = listed.origin)
    }

    /// Lets a passkey move to the browser sign-in that asked for it. A
    /// passkey can't move itself: its own signature proves the authenticator
    /// was there, not what the person saw. Signed only when the published
    /// subject is exactly "attach this key to that device", for a key the
    /// account lists as a live passkey; the sheet names that key as the
    /// account's list does.
    suspend fun approveAttach(request: ApprovalKeyAttachRequestDTO) {
        val listed = attachRequestAsListed(request)
        val subject = ApprovalSubjects.passkeyAttach(request.subject, request.keyID, request.device.id)
        if (listed == null || subject == null) throw ApprovalError.SubjectMismatch(UNREADABLE_REQUEST)
        val approval = sign(
            ApprovalRequest(
                kind = ApprovalStatement.Kind.Account, subject = subject,
                headline = "Use the passkey ${listed.name} in a new sign-in",
                detail = listOfNotNull(
                    "Asked from ${request.device.line()}.",
                    listed.origin?.let { "For $it" },
                    "Passkey fingerprint ${listed.fingerprint}. Approve only if you just signed in there yourself.",
                ).joinToString("\n"),
            ),
        ) ?: throw ApprovalError.NoKeyOnThisDevice
        api.approveAttachRequest(request.id, approval)
        refresh()
    }

    /// Lifts a suspended passkey's suspension: its signature counter did not
    /// go up, and the user says that was them.
    suspend fun confirmPasskey(key: ApprovalKeyDTO) {
        if (!key.isPasskey || !key.isLive || !key.isSuspended) return
        val approval = sign(
            ApprovalRequest(
                kind = ApprovalStatement.Kind.Account, subject = ApprovalSubjects.confirmKey(key.keyID),
                headline = "Keep the passkey ${key.name}",
                detail = "Fingerprint ${key.fingerprint}. Its signature counter went backwards, which can mean it was " +
                    "copied. Keep it only if you know why, for example you restored its device or security key. " +
                    "If not, remove it.",
            ),
        ) ?: throw ApprovalError.NoKeyOnThisDevice
        api.confirmApprovalKey(key.keyID, approval)
        refresh()
    }

    /// The passkeys removed with [key] when it is the account's last app
    /// key: every passkey exists because an app key vouched for it. One the
    /// list does not hold is still named, by its fingerprint.
    fun passkeysRemoved(key: ApprovalKeyDTO): List<ApprovalKeyDTO> = key.revokesPasskeys.map { id ->
        _state.value?.key(id) ?: ApprovalKeyDTO(keyID = id, name = "", deviceID = null, kind = ApprovalKeyKind.PASSKEY)
    }

    /// Removes a key with this device's signature. A removed key can never be
    /// added again; when it is this device's own, it is deleted.
    suspend fun revoke(key: ApprovalKeyDTO) {
        var detail = "Fingerprint ${key.fingerprint}. It will no longer be able to approve anything, and can't be added back."
        val passkeys = passkeysRemoved(key)
        if (passkeys.isNotEmpty()) {
            detail += "\nIt's the last app key, so these passkeys are removed with it: " +
                passkeys.joinToString(", ") { "${it.name.ifEmpty { "Passkey" }} (${it.fingerprint})" } + "."
        }
        val approval = sign(
            ApprovalRequest(
                kind = ApprovalStatement.Kind.Account, subject = ApprovalSubjects.revokeKey(key.keyID),
                headline = if (key.isPasskey) "Remove the passkey ${key.name}" else "Remove the approval key ${key.name}",
                detail = detail,
            ),
        ) ?: throw ApprovalError.NoKeyOnThisDevice
        api.revokeApprovalKey(key.keyID, approval)
        finishRevoke(key)
        refresh()
    }

    /// Removes a key with the password and a code, for when this device has
    /// no key to sign with (the only keyed phone is lost).
    suspend fun revoke(key: ApprovalKeyDTO, password: String, code: String) {
        api.revokeApprovalKey(key.keyID, password, code)
        finishRevoke(key)
        refresh()
    }

    private fun finishRevoke(key: ApprovalKeyDTO) {
        val stored = store.load() ?: return
        if (stored.keyID == key.keyID) {
            keys.destroy(stored)
            store.delete()
            // Not a signer any more, whether or not the next read works.
            recompute()
        }
    }

    /// Re-attaches this device's key to the sign-in, on its own (the keys
    /// screen's button). [sign] does the same before its first signature.
    suspend fun attach() {
        val state = load()
        val journal = state.journal
        if (!state.enabled || journal == null) throw ApprovalError.Disabled
        val stored = store.load() ?: throw ApprovalError.NoKeyOnThisDevice
        val listed = state.key(stored.keyID) ?: throw ApprovalError.NoKeyOnThisDevice
        if (!listed.isLive) throw ApprovalError.KeyRevoked
        if (listed.deviceID == deviceID && deviceID != null) return
        val key = keys.signingKey(stored)
        // Shown on the sheet like any other signature: the user sees what the
        // biometric prompt is for.
        confirmAndSign(
            ApprovalRequest(
                kind = ApprovalStatement.Kind.Account, subject = ApprovalSubjects.attachKey(key.keyID),
                headline = "Re-attach this device's approval key",
                detail = "Attaches the key ${key.fingerprint} to this sign-in, so this device can approve again.",
            ),
            stored, key, journal, attached = true,
        ).let { api.attachApprovalKey(it) }
        refresh()
    }

    /// Forgets a key this device holds that the account no longer takes
    /// (removed, or destroyed by a biometric change), so a new one can be set up.
    suspend fun discardDeviceKey() {
        store.load()?.let(keys::destroy)
        store.delete()
        refresh()
        recompute()
    }

    companion object {
        /// Why a request another device made was not put on the sheet.
        const val UNREADABLE_REQUEST = "This request can't be shown exactly as it would be signed, so it can't be " +
            "approved here. Update the app, or approve it on another device."

        /// What the system's biometric prompt says.
        fun reason(request: ApprovalRequest): String =
            request.button?.let { "$it: ${request.headline}" } ?: request.headline

        /// What a device's key record is kept under: the journal's canonical
        /// host and port (as [journalHost]) and the base path it is served
        /// under, so two journals on one host never share a record.
        fun journalScope(serverURL: String): String {
            val url = serverURL.toHttpUrlOrNull() ?: return serverURL
            val host = journalHost(serverURL) ?: return serverURL
            val path = url.encodedPath.trimEnd('/')
            return host + path
        }

        /// The journal as a statement names it: the server's host,
        /// lowercased, with a port that is not the scheme's default.
        fun journalHost(serverURL: String): String? {
            // HttpUrl canonicalises the host: lowercase, and an international
            // name in its ASCII form, so every spelling of a server is one.
            val url = serverURL.toHttpUrlOrNull() ?: return null
            val host = url.host.takeIf { it.isNotEmpty() } ?: return null
            return if (url.port == HttpUrl.defaultPort(url.scheme)) host else "$host:${url.port}"
        }
    }
}
