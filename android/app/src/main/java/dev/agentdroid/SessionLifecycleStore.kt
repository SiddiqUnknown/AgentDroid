package dev.agentdroid

/**
 * Single process-wide, lock-ordered authority for start-attempt reservations, active session
 * generations, monotonic consent epochs, and monotonic `SessionUiSnapshot` versions.
 *
 * Invariant: external callbacks (UI listeners, teardown threads, SharedPreferences I/O) are NEVER
 * invoked while holding `lock`. Every method mutates state atomically and returns a pure
 * `TransitionResult` that callers dispatch outside the lock.
 */
internal class SessionLifecycleStore {

    internal interface SessionHandle {
        val generation: Long
        val attemptId: Long
        val consentEpochAtStart: Long
        fun pendingStopDiag(): LocalDiagnostic?
        fun setPendingStopDiag(diag: LocalDiagnostic)
        fun pendingDoneSummary(): String?
        fun setPendingDoneSummary(summary: String?)
        fun stopAndTeardown(endDiag: LocalDiagnostic? = null)
    }

    internal data class PendingStartReservation(
        val attemptId: Long,
        val consentEpochAtReserve: Long,
        val dispatchedToService: Boolean = false,
    )

    internal data class StartingSessionRecord(
        val sessionGen: Long,
        val attemptId: Long,
        val consentEpochAtStart: Long,
    )

    internal data class TransitionResult(
        val accepted: Boolean,
        val sessionGen: Long = 0L,
        val attemptId: Long = 0L,
        val consentEpochAtStart: Long = 0L,
        val snapshotToNotify: SessionUiSnapshot? = null,
        val endDiagToRecord: LocalDiagnostic? = null,
        val handleToTeardown: SessionHandle? = null,
        val cancelledPendingAttempt: Boolean = false,
    )

    private val lock = Any()
    private var nextAttemptSeq: Long = 0L
    private var nextSessionGen: Long = 0L
    private var snapshotVersion: Long = 0L
    private var consentEpoch: Long = 0L
    private var pendingStart: PendingStartReservation? = null
    private var starting: StartingSessionRecord? = null
    private var active: SessionHandle? = null
    private var snapshot: SessionUiSnapshot = SessionUiSnapshot()

    fun reserveStartAttempt(): Pair<Long?, SessionUiSnapshot?> {
        synchronized(lock) {
            if (active != null || starting != null || pendingStart != null) {
                return null to null
            }
            val id = ++nextAttemptSeq
            pendingStart = PendingStartReservation(
                attemptId = id,
                consentEpochAtReserve = consentEpoch,
                dispatchedToService = false,
            )
            val updated = if (snapshot.transientDoneSummary != null) {
                snapshot = snapshot.copy(transientDoneSummary = null, version = ++snapshotVersion)
                snapshot
            } else {
                null
            }
            return id to updated
        }
    }

    fun isPendingStartAttempt(attemptId: Long): Boolean = synchronized(lock) {
        attemptId > 0L && pendingStart?.attemptId == attemptId
    }

    fun hasPendingStartAttempt(): Boolean = synchronized(lock) {
        pendingStart != null
    }

    fun isActiveOrStarting(): Boolean = synchronized(lock) {
        active != null || starting != null
    }

    fun isRunning(): Boolean = synchronized(lock) {
        active != null
    }

    fun isActiveOrPending(): Boolean = synchronized(lock) {
        active != null || starting != null || pendingStart != null
    }

    fun isStartingCurrent(sessionGen: Long): Boolean = synchronized(lock) {
        starting?.sessionGen == sessionGen
    }

    fun isStartingAttempt(attemptId: Long): Boolean = synchronized(lock) {
        attemptId > 0L && starting?.attemptId == attemptId
    }

    fun isActiveHandle(handle: SessionHandle): Boolean = synchronized(lock) {
        active === handle
    }

    fun latestSnapshot(): SessionUiSnapshot = synchronized(lock) {
        snapshot
    }

    fun currentConsentEpoch(): Long = synchronized(lock) {
        consentEpoch
    }

    fun markStartDispatched(attemptId: Long, consentGrantedNow: Boolean): Boolean {
        synchronized(lock) {
            val cur = pendingStart
            val valid = attemptId > 0L &&
                consentGrantedNow &&
                cur != null &&
                cur.attemptId == attemptId &&
                !cur.dispatchedToService &&
                cur.consentEpochAtReserve == consentEpoch &&
                active == null &&
                starting == null
            if (valid) {
                pendingStart = cur!!.copy(dispatchedToService = true)
                return true
            }
            if (cur?.attemptId == attemptId && (!consentGrantedNow || cur.consentEpochAtReserve != consentEpoch)) {
                pendingStart = null
            }
            return false
        }
    }

    fun cancelPendingStartAttempt(attemptId: Long?): TransitionResult {
        synchronized(lock) {
            val cur = pendingStart
            if (cur != null && (attemptId == null || cur.attemptId == attemptId)) {
                pendingStart = null
                return TransitionResult(
                    accepted = true,
                    attemptId = cur.attemptId,
                    cancelledPendingAttempt = true,
                )
            }
            return TransitionResult(accepted = false)
        }
    }

    /**
     * Single-use claim for `ACTION_START`. Must execute BEFORE `startForeground`,
     * `getMediaProjection`, or loading API keys so cancelled/late/duplicate/undispatched intents
     * can never open projection, disturb an active session, or consume an un-dispatched reservation.
     */
    fun claimStartAttempt(attemptId: Long, consentGrantedNow: Boolean): TransitionResult {
        synchronized(lock) {
            val cur = pendingStart
            val valid = attemptId > 0L &&
                consentGrantedNow &&
                cur != null &&
                cur.attemptId == attemptId &&
                cur.dispatchedToService &&
                cur.consentEpochAtReserve == consentEpoch &&
                active == null &&
                starting == null
            if (!valid) {
                if (cur?.attemptId == attemptId && (!consentGrantedNow || cur.consentEpochAtReserve != consentEpoch)) {
                    pendingStart = null
                }
                return TransitionResult(accepted = false)
            }
            pendingStart = null
            val gen = ++nextSessionGen
            val rec = StartingSessionRecord(
                sessionGen = gen,
                attemptId = attemptId,
                consentEpochAtStart = consentEpoch,
            )
            starting = rec
            snapshot = SessionUiSnapshot(
                phase = SessionUiPhase.ACTIVE,
                statusText = "Memulai sesi...",
                transientDoneSummary = null,
                version = ++snapshotVersion,
                activeAttemptId = 0L,
            )
            return TransitionResult(
                accepted = true,
                sessionGen = gen,
                attemptId = attemptId,
                consentEpochAtStart = rec.consentEpochAtStart,
                snapshotToNotify = snapshot,
            )
        }
    }

    fun attachActiveHandle(handle: SessionHandle, statusText: String): TransitionResult {
        synchronized(lock) {
            if (starting?.sessionGen != handle.generation ||
                active != null ||
                handle.consentEpochAtStart != consentEpoch
            ) {
                return TransitionResult(accepted = false, handleToTeardown = handle)
            }
            starting = null
            active = handle
            snapshot = SessionUiSnapshot(
                phase = SessionUiPhase.ACTIVE,
                statusText = statusText,
                transientDoneSummary = null,
                version = ++snapshotVersion,
                activeAttemptId = handle.attemptId,
            )
            return TransitionResult(
                accepted = true,
                sessionGen = handle.generation,
                attemptId = handle.attemptId,
                consentEpochAtStart = handle.consentEpochAtStart,
                snapshotToNotify = snapshot,
            )
        }
    }

    fun failStartingSession(
        sessionGen: Long,
        endDiag: LocalDiagnostic,
        statusText: String,
    ): TransitionResult {
        synchronized(lock) {
            if (starting?.sessionGen != sessionGen) {
                return TransitionResult(accepted = false)
            }
            starting = null
            snapshot = SessionUiSnapshot(
                phase = SessionUiPhase.IDLE,
                statusText = statusText,
                transientDoneSummary = null,
                version = ++snapshotVersion,
            )
            return TransitionResult(
                accepted = true,
                snapshotToNotify = snapshot,
                endDiagToRecord = endDiag,
            )
        }
    }

    fun updateNonTerminalPhase(
        handle: SessionHandle,
        phase: SessionUiPhase,
        statusText: String,
    ): TransitionResult {
        if (phase == SessionUiPhase.IDLE) {
            return TransitionResult(accepted = false)
        }
        synchronized(lock) {
            if (active !== handle) {
                return TransitionResult(accepted = false)
            }
            snapshot = SessionUiSnapshot(
                phase = phase,
                statusText = statusText,
                transientDoneSummary = null,
                version = ++snapshotVersion,
                activeAttemptId = snapshot.activeAttemptId,
            )
            return TransitionResult(accepted = true, snapshotToNotify = snapshot)
        }
    }

    fun updateActiveStatusText(handle: SessionHandle, statusText: String): TransitionResult {
        synchronized(lock) {
            if (active !== handle) {
                return TransitionResult(accepted = false)
            }
            snapshot = snapshot.copy(
                statusText = statusText,
                version = ++snapshotVersion,
            )
            return TransitionResult(accepted = true, snapshotToNotify = snapshot)
        }
    }

    fun terminateHandle(
        handle: SessionHandle,
        endDiag: LocalDiagnostic,
        doneSummary: String?,
        consentGrantedNow: Boolean,
    ): TransitionResult {
        synchronized(lock) {
            if (active !== handle) {
                return TransitionResult(accepted = false)
            }
            active = null
            val allowDone = endDiag.code == DiagCode.DONE &&
                consentGrantedNow &&
                handle.consentEpochAtStart == consentEpoch
            val safeSummary = if (allowDone) {
                doneSummary?.trim()?.take(MAX_TRANSIENT_DONE_CHARS)?.ifBlank { null }
            } else {
                null
            }
            val headline = DiagnosticGuidance.describeEnd(endDiag.formatSummaryLine()).title
            snapshot = SessionUiSnapshot(
                phase = SessionUiPhase.IDLE,
                statusText = headline,
                transientDoneSummary = safeSummary,
                version = ++snapshotVersion,
            )
            return TransitionResult(
                accepted = true,
                sessionGen = handle.generation,
                attemptId = handle.attemptId,
                snapshotToNotify = snapshot,
                endDiagToRecord = endDiag,
                handleToTeardown = handle,
            )
        }
    }

    fun terminateAnyActiveOrStarting(
        endDiag: LocalDiagnostic,
        cancelPendingToo: Boolean = false,
        preferPendingDiag: Boolean = false,
    ): TransitionResult {
        synchronized(lock) {
            val curActive = active
            val curStarting = starting
            val curPending = pendingStart
            if (curActive != null) {
                active = null
                val cancelledPending = if (cancelPendingToo && curPending != null) {
                    pendingStart = null
                    true
                } else {
                    false
                }
                val finalDiag = if (preferPendingDiag) {
                    curActive.pendingStopDiag() ?: endDiag
                } else {
                    endDiag
                }
                val headline = DiagnosticGuidance.describeEnd(finalDiag.formatSummaryLine()).title
                snapshot = SessionUiSnapshot(
                    phase = SessionUiPhase.IDLE,
                    statusText = headline,
                    transientDoneSummary = null,
                    version = ++snapshotVersion,
                )
                return TransitionResult(
                    accepted = true,
                    sessionGen = curActive.generation,
                    attemptId = curActive.attemptId,
                    snapshotToNotify = snapshot,
                    endDiagToRecord = finalDiag,
                    handleToTeardown = curActive,
                    cancelledPendingAttempt = cancelledPending,
                )
            }
            if (curStarting != null) {
                starting = null
                val cancelledPending = if (cancelPendingToo && curPending != null) {
                    pendingStart = null
                    true
                } else {
                    false
                }
                val headline = DiagnosticGuidance.describeEnd(endDiag.formatSummaryLine()).title
                snapshot = SessionUiSnapshot(
                    phase = SessionUiPhase.IDLE,
                    statusText = headline,
                    transientDoneSummary = null,
                    version = ++snapshotVersion,
                )
                return TransitionResult(
                    accepted = true,
                    sessionGen = curStarting.sessionGen,
                    attemptId = curStarting.attemptId,
                    snapshotToNotify = snapshot,
                    endDiagToRecord = endDiag,
                    cancelledPendingAttempt = cancelledPending,
                )
            }
            if (cancelPendingToo && curPending != null) {
                pendingStart = null
                return TransitionResult(
                    accepted = true,
                    attemptId = curPending.attemptId,
                    cancelledPendingAttempt = true,
                )
            }
            return TransitionResult(accepted = false)
        }
    }

    /**
     * Advances the monotonic consent epoch so any in-flight `Done` summary from a session started
     * prior to revocation can NEVER appear even if the user later re-grants consent.
     * While idle, preserves `Last Session End` (no `endDiagToRecord`).
     */
    fun onConsentRevoked(): TransitionResult {
        synchronized(lock) {
            consentEpoch += 1L
            val curActive = active
            val curStarting = starting
            val hadPending = pendingStart != null
            pendingStart = null

            if (curActive != null || curStarting != null) {
                val endDiag = LocalDiagnostic(DiagPhase.STOP, DiagCode.CONSENT_REVOKED)
                val gen = curActive?.generation ?: curStarting!!.sessionGen
                val attempt = curActive?.attemptId ?: curStarting!!.attemptId
                active = null
                starting = null
                val headline = DiagnosticGuidance.describeEnd(endDiag.formatSummaryLine()).title
                snapshot = SessionUiSnapshot(
                    phase = SessionUiPhase.IDLE,
                    statusText = headline,
                    transientDoneSummary = null,
                    version = ++snapshotVersion,
                )
                return TransitionResult(
                    accepted = true,
                    sessionGen = gen,
                    attemptId = attempt,
                    snapshotToNotify = snapshot,
                    endDiagToRecord = endDiag,
                    handleToTeardown = curActive,
                    cancelledPendingAttempt = hadPending,
                )
            }

            if (snapshot.transientDoneSummary != null) {
                snapshot = snapshot.copy(
                    transientDoneSummary = null,
                    version = ++snapshotVersion,
                )
                return TransitionResult(
                    accepted = true,
                    snapshotToNotify = snapshot,
                    cancelledPendingAttempt = hadPending,
                )
            }
            return TransitionResult(
                accepted = hadPending,
                cancelledPendingAttempt = hadPending,
            )
        }
    }

    fun clearTransientDoneSummary(): SessionUiSnapshot? {
        synchronized(lock) {
            if (snapshot.transientDoneSummary == null) return null
            snapshot = snapshot.copy(
                transientDoneSummary = null,
                version = ++snapshotVersion,
            )
            return snapshot
        }
    }

    fun resetForTests(initialSnapshot: SessionUiSnapshot = SessionUiSnapshot()) {
        synchronized(lock) {
            nextAttemptSeq = 0L
            nextSessionGen = 0L
            snapshotVersion = initialSnapshot.version
            consentEpoch = 0L
            pendingStart = null
            starting = null
            active = null
            snapshot = initialSnapshot
        }
    }

    companion object {
        const val MAX_TRANSIENT_DONE_CHARS = 4000
    }
}
