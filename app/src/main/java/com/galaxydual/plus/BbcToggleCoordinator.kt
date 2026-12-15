// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
//
// PR #74 round 3 / D05: app-scoped, cross-lifecycle serializer for BBC opt-out
// writes. Main disposed that controller and built a new one on every dialog
// rebuild / Activity destroy. A synchronous RemotePreferences commit already
// entered by the old actor is non-cancellable and could land AFTER the new
// controller's write — overwriting the user's last intent. This coordinator owns
// the ONLY writer: one app-lifetime consumer.
//
// PR #90 Phase C: the SAME single consumer also owns the consent lane
// (submitConsentWrite / submitConsentRead), so consent I/O never runs on the
// Main thread and is serialized against runtime writes by the same consumer.
//
// PR #90 Phase 2 (review A1/B3): the lanes are SEPARATE. A background
// ConsentRead is coalesced with other reads ONLY; it can never replace a queued
// user Toggle/ConsentWrite. Durable user intents live in per-axis pending slots
// with explicit sequence supersession (a NEWER same-axis intent wins; an OFF is
// never dropped by a read or by an older ON handoff). trySend/enqueue success
// now means the item will be executed — or was explicitly superseded by a newer
// same-axis intent — and the report is returned to the caller.
//
// Framework-free on purpose (only kotlinx.coroutines): JVM tests can drive it
// without Robolectric.
package com.galaxydual.plus

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Result reported to a caller that enqueued work on the app IO lane.
 *
 * The precise contract is:
 *  * an intent ADMITTED to a lane either runs, is replaced by a newer
 *    same-axis intent (its `onReplaced` fires), or is dropped by the
 *    pre-commit admission fence (its result callback receives
 *    [BbcWriteOutcome.Skipped]);
 *  * an intent COALESCED before it is dequeued (the CONFLATED atomic lane and
 *    the read lanes) is superseded by a newer same-axis intent and receives no
 *    callback: the newer intent represents the user's final choice;
 *  * an intent REJECTED at enqueue time ([Rejected], [SupersededByNewer])
 *    receives no result callback. The returned value IS the answer; callers
 *    must not wait for an outcome that will never come.
 */
internal enum class BbcWorkEnqueue {
    /** Accepted: the work will run unless a NEWER intent on the SAME axis replaces it. */
    Accepted,
    /** Accepted, but an older pending same-axis intent was dropped (its onReplaced fired). */
    ReplacedOlder,
    /** Rejected: a NEWER same-axis intent already owns the pending slot. */
    SupersededByNewer,
    /** Rejected: the app-lifetime consumer is closed/cancelled, so nothing will run. */
    Rejected,
}

/**
 * Result of a generation-aware consent commit.
 *
 * [touchedGeneration] is the generation of the prefs instance the commit
 * ACTUALLY touched — never merely the generation captured when the user
 * accepted the dialog. A binder death mid-commit may make those differ; the
 * holder fences [touchedGeneration], so a newer instance can authoritatively
 * resync while the polluted instance cannot clear its own fence.
 */
internal data class BbcConsentWriteResult(
    val outcome: BbcWriteOutcome,
    val touchedGeneration: Long,
    /**
     * R5-03: identity of the session that ACTUALLY performed the commit. The
     * holder records it on the pollution fence so a higher generation bound to
     * the same prefs instance cannot clear the fence with optimistic-local
     * evidence. `null` keeps legacy callers compiling (generation-only fence).
     */
    val sessionIdentity: BbcConsentSessionIdentity? = null,
)

/**
 * R6-02/S2-2: result of one runtime effect commit.
 *
 * [touchedSession] is the I/O session the commit ACTUALLY addressed (identity of
 * service + prefs + generation), not merely the one captured when the intent was
 * admitted. A rebind can land while the synchronous commit is in flight; the
 * reply then belongs to the OLD instance and must never be folded as
 * `Confirmed` for the new one. `null` keeps legacy/stampless callers compiling.
 */
internal data class BbcRuntimeWriteResult(
    val outcome: BbcWriteOutcome,
    val touchedSession: BbcConsentSessionIdentity? = null,
    /**
     * P1-2: true only when an editor commit() was actually INVOKED for the
     * attempt this result describes (the attempt matching [touchedSession]).
     * A pre-editor failure (absent prefs, throwing epoch read, gated ON) is
     * false: no local mMap pollution evidence exists, so the holder must not
     * install a fence for it.
     */
    val commitEntered: Boolean = false,
)

/**
 * R6-02/S2-3: result of one authoritative effect read.
 *
 * [session] is the I/O session that produced [value]. The coordinator refuses to
 * fold it into the UI projection after a rebind: the value describes a dead
 * instance. `null` keeps legacy/stampless callers compiling.
 */
internal data class BbcEffectReadResult(
    val value: BbcRuntimePrefValue,
    val session: BbcConsentSessionIdentity? = null,
)

/**
 * Process-wide serializer for BBC preference writes and consent reads.
 *
 * **App-process-local.** Constructed ONCE for the Application lifetime and
 * shared by every [BbcInjectionToggleController], including controllers created
 * by later dialog/Activity rebuilds. ONE consumer serializes every commit on
 * [io]; no binder call ever runs on Main.
 *
 * [submit] assigns its sequence at USER-INTENT time (via
 * [BbcToggleRuntimeState.nextSequence]) AND enqueues inside ONE critical
 * section (the 2-arg [submit] overload). Allocation and enqueue MUST be atomic:
 * a caller that minted sequence N must not be descheduled and let another
 * caller mint N+1 and enqueue it first, which could let a stale lower sequence
 * displace the newer intent. The phase-2 per-axis slot additionally rejects any
 * work whose sequence is not strictly newer than the one it owns, so a minted
 * sequence and its enqueue stay paired under one lock. The explicit-sequence
 * [submit] overload is for callers that already minted the intent sequence.
 * Sequence numbers stay monotonic across rebuilds.
 *
 * #81: the pre-commit fence in [executeToggle] remains as defense in depth, but
 * it is an ADMISSION fence, not an allocator fence (R6-01/S1-1). The shared
 * [BbcToggleRuntimeState.nextSequence] allocator is also advanced by dialog,
 * consent and auto-enable bookkeeping that never enters the writer lane; using
 * it as the fence let a mere dialog open discard a queued user OFF. This class
 * therefore owns [admittedHighWater], updated only when a [Work.Toggle] is
 * actually admitted, and [executeToggle] compares against that. A write older
 * than the newest ADMITTED intent is superseded: no commit and no mark, but its
 * caller still receives [BbcWriteOutcome.Skipped] (S1-3) so no path waits
 * forever. state.mark()'s result fence stays as the second line of defense.
 * The allocator high-water remains monotonic for ordering/telemetry only.
 *
 * Cancellation of a controller's UI must NOT cancel this consumer or an
 * in-flight commit; `dispose()` on the controller only detaches UI callbacks.
 * A [CancellationException] from a commit maps to [BbcWriteOutcome.Unknown]
 * while the APP scope is alive: killing the single lifetime consumer would
 * leave later submits Accepted-but-never-run. It is propagated ONLY when the
 * whole app scope is terminating. Every other throwable also maps to Unknown.
 *
 * This is a write-ordering guarantee for the persisted preference only. It is
 * NOT the hook process's `bbcConfirmedOffAtMs`, NOT a statement about immediate
 * hook behavior (the hook may read a cached value), and NOT a Samsung cold-start
 * deletion guard — the BBC opt-out does not protect against that (issue #75).
 */
internal class BbcToggleCoordinator(
    /** App lifetime scope (NOT lifecycleScope); owns the single consumer. */
    internal val scope: CoroutineScope,
    /** App-scoped outcome holder + monotonic intent sequence. */
    internal val state: BbcToggleRuntimeState,
    /** Commit seam; never throws except CancellationException. */
    private val commit: suspend (Boolean) -> BbcWriteOutcome,
    /** Commit dispatcher; IO in production, an injected scheduler in JVM tests. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /**
     * Legacy no-argument consent commit seam. Runs on [io] inside the SAME
     * app-lifetime consumer as [commit]. Defaults fail closed so a caller that
     * forgot to wire it can never grant consent. It cannot carry the durable
     * enable-pending marker, so resync convergence deliberately ignores reads
     * unless that marker came from the coherent snapshot. Production uses
     * [consentCommitAt]; kept only for source compatibility with existing
     * framework-free tests. New code MUST NOT use it.
     */
    @Deprecated(
        "test compatibility only; use setBbcConsentGrantDetailed / consentCommitAt",
        ReplaceWith("consentCommitAt"),
    )
    private val consentCommit: suspend () -> BbcWriteOutcome = { BbcWriteOutcome.Unknown },
    /**
     * Generation-aware consent commit seam. Receives the generation captured at
     * user-intent time and MUST report the generation actually touched. Defaults
     * to the legacy seam, assuming the captured instance was touched (the
     * conservative fail-closed interpretation for an Unknown legacy outcome).
     */
    private val consentCommitAt: suspend (Long) -> BbcConsentWriteResult = { generation ->
        BbcConsentWriteResult(consentCommit(), generation)
    },
    /**
     * Authoritative durable read seam for bind/resync. Always executes on [io];
     * the generation argument comes from the app-scoped holder at execution
     * time so a stale service instance cannot certify consent.
     */
    private val consentRead: suspend (Long) -> BbcConsentAuthoritativeRead = { generation ->
        BbcConsentDurableSnapshot.failClosed().forGeneration(generation)
    },
    /**
     * The one app-scoped authorization holder; shared across all UI rebuilds.
     *
     * R6-01/S1-5: it MUST share ONE intent-sequence domain with [state]. The
     * default derives from [state] so a caller that does not care cannot
     * silently split the domain; an explicitly supplied holder is checked by the
     * `init` block below. Sharing is what makes a user OFF, a dialog intent and
     * an auto-enable claim comparable.
     */
    internal val consentHolder: BbcActivationConsentHolder =
        BbcActivationConsentHolder(sequence = state.sequence),
    /**
     * R5-02: authoritative four-state persisted effect-value read. Always
     * executes on [io] inside the SAME app-lifetime consumer, never on Main.
     * ABSENT means "no explicit opt-out" (configuration permits ON only for an
     * authorized install); UNAVAILABLE is a failure and must never claim ON.
     * The value is folded into [BbcToggleRuntimeState] as a PROVISIONAL read,
     * never as a Confirmed write acknowledgement. Defaults to UNAVAILABLE so a
     * caller that forgot to wire it leaves the row neutral.
     *
     * R6-02/S2-3: the result carries the session that produced it; a value from
     * a session that was rebound before the fold is dropped.
     */
    private val effectRead: suspend () -> BbcEffectReadResult =
        { BbcEffectReadResult(BbcRuntimePrefValue.UNAVAILABLE) },
    /**
     * R5-03: session-aware runtime commit. [session] is non-null for work
     * that carries an authorizing session (auto-enable/resync, and — since
     * R7-02 — ordinary user ONs whose holder stamp was captured at submit
     * time); a rebind between authorization and the commit must never write
     * ON to a new, unverified prefs instance. A user OFF passes null and is
     * always written against the CURRENT session. Defaults to the legacy
     * [commit] seam.
     *
     * R6-02/S2-2: the result also reports the session actually touched, so a
     * rebind between the seam's return and the state fold can downgrade a
     * stale `Confirmed` to `Unknown` instead of confirming the new instance.
     */
    private val commitWithSession:
        suspend (Boolean, BbcConsentSessionIdentity?) -> BbcRuntimeWriteResult =
        { value, _ -> BbcRuntimeWriteResult(commit(value)) },
    /**
     * R5-03: supplier for the CURRENT immutable I/O session identity. Used at
     * execution time to reject enable work whose authorizing session was
     * invalidated by a rebind/death. Defaults to null (legacy tests: no gating).
     */
    private val currentSession: () -> BbcConsentSessionIdentity? = { null },
    /**
     * O1: generation-only view of the CURRENT session, used by the F3 retry
     * bound. [currentSession] is null while a new bind's prefs are still
     * unresolved, but its generation is already published; without this a
     * dropped dead-session read would not be retried at all in that window.
     * Defaults to deriving from [currentSession], so callers that publish no
     * separate generation keep the previous behavior.
     */
    private val currentSessionGeneration: () -> Long? = { currentSession()?.generation },
    /**
     * R7-02: opt-in ordinary-ON authorizer seam. When non-null (production),
     * the 2-arg [submit] samples it INSIDE `writerLock`, after minting, for
     * ON intents only, and [executeToggle] revalidates the captured token
     * (session still current AND holder authorization still valid) before
     * any ON commit. When null (framework-free tests), the gate is disabled
     * entirely and ordinary ONs keep their legacy behavior. Production
     * supplies `{ holder.captureOnAuthorization() }`; the token is
     * deliberately NOT captured in the Activity (whose
     * `noteLatestUserIntent` mints unadmitted sequences that a rebind can
     * interleave) and NOT sampled from the bare current session (which
     * could pair a gen1 authorization with a gen2 session).
     */
    private val ordinaryOnAuthorizer: (() -> BbcConsentSessionIdentity?)? = null,
) {
    init {
        // R6-01/S1-5: the holder and the runtime state are two views of ONE
        // app-scoped intent domain. Wiring them with separate counters used to
        // fail silently (OFF and dialog intents became incomparable); now it
        // fails loudly at construction.
        require(consentHolder.sequence === state.sequence) {
            "BbcToggleCoordinator requires BbcActivationConsentHolder and " +
                "BbcToggleRuntimeState to share ONE AtomicLong intent sequence"
        }
    }

    /**
     * TEST-ONLY seam: suspends after the non-mutating authority precheck and
     * BEFORE the writer admission lock / sequence mint (R6-01/S1-2). Production
     * leaves it null. A test parks here to submit a user OFF in the gap that
     * used to exist between "precheck passed" and "sequence minted"; the resumed
     * enable must then re-check authority and abort WITHOUT minting.
     */
    internal var beforeEffectSequenceMintHook: (suspend () -> Unit)? = null

    /**
     * TEST-ONLY seam: invoked AFTER a consumer-owned enable was ADMITTED to the
     * writer lane, with its admitted sequence. Production leaves it null. A test
     * suspends here to force a user OFF to be recorded and enqueued strictly
     * after the enable; the OFF must win the same-axis slot and the fence.
     */
    internal var effectSequenceMintHook: (suspend (Long) -> Unit)? = null

    private sealed interface Work {
        data class Toggle(
            val sequence: Long,
            val value: Boolean,
            val onResult: (BbcWriteOutcome) -> Unit,
            val onReplaced: () -> Unit,
            /**
             * R5-03/R7-02: the session that AUTHORIZED this ON. For automatic
             * enables it is the session whose verified grant drives the
             * resync/consumer enable; for an ordinary user ON submitted via
             * the atomic 2-arg [submit] it is the consent holder's stamp
             * captured inside `writerLock` at submit time. At execution it
             * must still be current (and, when the R7-02 seam is wired,
             * still a valid holder authorization) or no ON may be written.
             * Null means OFF (always written against the current session),
             * a seam-unwired legacy caller, or an explicit-sequence test
             * submission — the latter two fail closed when the seam is wired.
             */
            val authorizingSession: BbcConsentSessionIdentity? = null,
            /**
             * P1-1: true ONLY for a user OFF admitted through the atomic
             * 2-arg [submit]. Such a revocation is never coalesced away and
             * is exempt from the admission high-water skip in
             * [executeToggle]; its outcome is folded into the consent holder.
             */
            val isUserRevoke: Boolean = false,
        ) : Work

        /** The opt-in grant write. Sequence/generation come from the app holder. */
        data class ConsentWrite(
            val sequence: Long,
            val generation: Long,
            val onResult: (BbcWriteOutcome) -> Unit,
            val onReplaced: () -> Unit,
            /**
             * R5-03 review R1: identity of the session captured at submit time.
             * Every outcome path — INCLUDING the CancellationException/Throwable
             * catches, where the store may already have polluted the local mMap —
             * must carry it into the holder's fence. Without it a higher bind of
             * the same prefs could clear the fence with optimistic-local evidence.
             */
            val session: BbcConsentSessionIdentity? = null,
        ) : Work

        /** Bind/resync read. Never called from an OFF toggle path. */
        data class ConsentRead(
            val onResult: (BbcConsentAuthoritativeRead) -> Unit,
            val onCoalesced: () -> Unit,
        ) : Work

        /**
         * PR #90 Phase 3: authoritative persisted EFFECT read. Separate from
         * [ConsentRead] on purpose — a consent resync must not fabricate a
         * write acknowledgement, and a UI effect read must not disturb the
         * consent holder's generation/fence resolution.
         */
        data class EffectRead(
            val onResult: (BbcRuntimePrefValue) -> Unit,
            val onCoalesced: () -> Unit,
        ) : Work
    }

    // Per-axis pending slots. A newer intent of the SAME axis may replace the
    // older one (its onReplaced is invoked, so no caller ever assumes it ran).
    // No CROSS-axis replacement is possible: a read can never evict an OFF or a
    // consent grant, and a consent write can never evict a queued toggle.
    private val pendingToggle = AtomicReference<Work.Toggle?>(null)
    private val pendingConsentWrite = AtomicReference<Work.ConsentWrite?>(null)
    private val pendingRead = AtomicReference<Work.ConsentRead?>(null)
    private val pendingEffectRead = AtomicReference<Work.EffectRead?>(null)

    // CONFLATED wake-up only: after every signal the consumer drains ALL lanes
    // (user work first, reads last, then the effect read). A signal arriving
    // during draining is buffered, so no work is lost.
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /**
     * R6-02/F3: highest rebind generation for which a dropped stale effect read
     * already triggered ONE automatic re-read. Bounds the retry so a seam that
     * keeps returning a dead identity can never spin the consumer.
     */
    @Volatile
    private var effectReadRetriedGeneration: Long = -1L

    // #81 atomic-submit lane: the 2-arg submit() mints its sequence and enqueues
    // its Work here INSIDE writerLock, so mint+enqueue are one critical section.
    // The phase-2 per-axis slots above carry the explicit-sequence overloads.
    // Both paths are drained by the SAME single consumer below, so all commits
    // remain serialized process-wide.
    private val writes = Channel<Work.Toggle>(Channel.CONFLATED)

    /**
     * THE admission serializer (R6-01/S1-2): sequence allocation, slot
     * admission, consent/intent bookkeeping and admission-high-water updates
     * all share this ONE lock. It replaces the former split [enqueueLock] /
     * [slotLock]; a check-then-mint-then-enqueue path can no longer be
     * interleaved by a Main-thread OFF.
     *
     * Lock order: ControllerMonitor -> [writerLock] ->
     * [BbcActivationConsentHolder]. Only the onToggle -> submit path takes
     * ControllerMonitor then writerLock; restoreConsentUi takes only
     * ControllerMonitor. Holder
     * methods are `@Synchronized` and never call back into this class, so the
     * order is acyclic. The critical section is memory-only: no I/O and no
     * suspend point (the test hooks are deliberately outside it).
     */
    private val writerLock = Any()

    /**
     * The newest sequence actually ADMITTED into a writer lane (the atomic
     * channel or a per-axis slot). This is the ONLY fence source for
     * [executeToggle] (R6-01/S1-1): the shared allocator also advances for
     * dialog intents, consent bookkeeping and auto-enable claims that never
     * become a write, and fencing on that discarded a queued user OFF.
     */
    private val admittedHighWater = AtomicLong(0L)

    /**
     * Test seam only — invoked INSIDE [writerLock], after the sequence is
     * allocated but before trySend. Must not throw and is null in production.
     * A test can park here to observe that a concurrent [submit] cannot make
     * progress (and cannot allocate a higher sequence) until the lock is freed.
     */
    internal var afterBbcSequenceAllocatedForTests: ((Long) -> Unit)? = null

    /** Test seam only: writes dropped by the pre-commit admission fence (C1/#81). */
    @Volatile
    private var skippedWrites: Int = 0

    private val consumer: Job = scope.launch {
        for (unit in wake) {
            drainUserWork()
            drainRead()
            drainEffectRead()
        }
    }

    private suspend fun drainUserWork() {
        while (true) {
            // Pop ONE lane at a time: OFF/high-priority toggles run first, but
            // a consent write that was pending alongside a toggle must still be
            // executed in this same drain (not lost on `continue`).
            val toggle = synchronized(writerLock) { pendingToggle.getAndSet(null) }
            if (toggle != null) {
                executeToggle(toggle)
                continue
            }
            // #81 atomic-submit lane: CONFLATED keeps only the newest minted
            // intent; the fence in executeToggle drops anything older.
            val atomicToggle = writes.tryReceive().getOrNull()
            if (atomicToggle != null) {
                executeToggle(atomicToggle)
                continue
            }
            val consentWrite = synchronized(writerLock) { pendingConsentWrite.getAndSet(null) }
            if (consentWrite != null) {
                executeConsentWrite(consentWrite)
                continue
            }
            return
        }
    }

    private suspend fun drainRead() {
        val read = pendingRead.getAndSet(null) ?: return
        val generation = consentHolder.currentGeneration()
        val result = try {
            withContext(io) { consentRead(generation) }
        } catch (ce: CancellationException) {
            // Only a terminating APP scope may kill the single lifetime
            // consumer. A seam-level interruption is not an outcome, but it
            // must not leave the consumer dead with queued work stranded.
            if (!scope.isActive) throw ce
            BbcConsentDurableSnapshot.failClosed().forGeneration(generation)
        } catch (_: Throwable) {
            BbcConsentDurableSnapshot.failClosed().forGeneration(generation)
        }
        // Resolve on the IO consumer thread: no Main-thread binder read, and a
        // local mMap value can never clear the fence (the holder enforces the
        // generation rule).
        consentHolder.resolve(result)
        // R6-02/S2-3: a stamped read from a session that was rebound while the
        // read ran describes a dead instance. Do not fold it into the live UI
        // projection and do not use its runtime as evidence about the new one.
        val readSession = result.session
        val sessionIsCurrent = readSession == null || readSession isSameSession currentSession()
        // R6-02/F5: an incoherent snapshot is all-or-nothing evidence; its
        // runtime must never be trusted even if a caller filled it in.
        val coherentRuntime = if (sessionIsCurrent && result.coherent) {
            // R6-02/S2-5: the coherent snapshot's runtime is the SAME evidence
            // as optin/marker, so fold it (provisionally, session-stamped)
            // instead of leaving it as dead data. A read is never Confirmed.
            state.seedEffectFromPersistedRead(result.runtime, readSession)
            result.runtime
        } else {
            BbcRuntimePrefValue.UNAVAILABLE
        }
        // Phase-2 convergence: a fresh process / rebind with durable opt-in=true
        // but runtime=false must write the effect enable without waiting for a
        // UI callback or a state-flow replay. Claimed once per generation.
        // R6-02/S2-1: the veto compares against THIS coherent runtime; it never
        // re-reads the effect preference.
        maybeDriveResyncEnable(
            generation, result.enablePending == true, readSession, coherentRuntime,
        )
        try {
            // R6-02/S2-3 (R-05): never hand a dead instance's raw snapshot to
            // the caller. The consent callback gets a fail-closed result that
            // keeps only the read's generation, mirroring the effect lane's
            // honest UNAVAILABLE. The holder above already resolved the raw
            // read under its own session/fence rules.
            read.onResult(
                if (sessionIsCurrent) {
                    result
                } else {
                    BbcConsentDurableSnapshot.failClosed()
                        .forGeneration(result.serviceGeneration)
                },
            )
        } catch (_: Throwable) {
            // A UI callback must never kill the process-wide consumer.
        }
    }

    /**
     * PR #90 Phase 3: run the authoritative persisted-effect read on [io].
     * The result is a PROVISIONAL seed only — [BbcToggleRuntimeState] records it
     * without advancing the intent fence and without emitting Confirmed, so no
     * binder read ever happens on Main and no read impersonates a write
     * acknowledgement. The consent holder is untouched (its own [drainRead]
     * resolves authorization from the coherent snapshot).
     */
    private suspend fun drainEffectRead() {
        val read = pendingEffectRead.getAndSet(null) ?: return
        val result = try {
            withContext(io) { effectRead() }
        } catch (ce: CancellationException) {
            if (!scope.isActive) throw ce
            BbcEffectReadResult(BbcRuntimePrefValue.UNAVAILABLE)
        } catch (_: Throwable) {
            BbcEffectReadResult(BbcRuntimePrefValue.UNAVAILABLE)
        }
        // R6-02/S2-3: a read whose session is no longer current must not seed
        // the rebuilt UI with a dead instance's value. The new bind submits its
        // own read; report UNAVAILABLE honestly instead of a stale value.
        val usable = result.session == null || result.session isSameSession currentSession()
        if (usable) {
            state.seedEffectFromPersistedRead(result.value, result.session)
        } else {
            // R6-02/F3: a dropped read leaves the new instance with no read at
            // all. Queue exactly ONE fresh read per rebound generation; the
            // production seam samples the CURRENT session when it executes, so
            // this converges. The generation guard keeps a permanently stale
            // seam from spinning the consumer. O1: the generation-only view
            // covers the window where the session exists but its prefs are not
            // resolved yet ([currentSession] would be null and skip the retry).
            val currentGeneration = currentSessionGeneration()
            if (result.session != null && currentGeneration != null &&
                currentGeneration > effectReadRetriedGeneration
            ) {
                // NF-2: claim the generation only when the retry was really
                // admitted. Recording it before the enqueue would consume the
                // one retry even if the lane rejected it (dead consumer),
                // permanently suppressing a retry this generation still needs.
                val retry = submitEffectRead()
                if (retry != BbcWorkEnqueue.Rejected) {
                    effectReadRetriedGeneration = currentGeneration
                }
            }
        }
        try {
            read.onResult(if (usable) result.value else BbcRuntimePrefValue.UNAVAILABLE)
        } catch (_: Throwable) {
            // A UI callback must never kill the process-wide consumer.
        }
    }

    private suspend fun executeToggle(work: Work.Toggle) {
        // #81/R6-01: pre-commit ADMISSION fence (defense in depth). A write
        // older than the newest ADMITTED intent must never reach the
        // non-cancellable commit. The allocator is deliberately NOT consulted:
        // dialog/consent/auto-enable bookkeeping mints numbers that never enter
        // the writer lane, and fencing on those silently discarded a queued
        // user OFF (S1-1). state.mark() below remains the result fence.
        //
        // S1-3: a superseded write is not silent. Its caller receives Skipped
        // (no durable key was touched, so this is not an Unknown/failure claim),
        // otherwise a UI waiting for an outcome would wait forever. The
        // callback is foreign code and never allowed to kill the consumer.
        // P1-1: a user OFF revocation is EXEMPT from this skip — it must land
        // its epoch bump even when a newer ON was admitted behind it. (The
        // holder outcome is deliberately NOT folded on this path: no commit
        // entered, so the admission state/pending revoke stands.)
        if (!work.isUserRevoke && work.sequence < admittedHighWater.get()) {
            skippedWrites++
            notifyResult(work.onResult, BbcWriteOutcome.Skipped)
            return
        }

        // P1-2: for OFF work, remember the attempted session BEFORE the
        // commit so a throwing seam can still be fenced to the instance it
        // addressed instead of dropping to a bare Unknown.
        val attemptedSessionFallback =
            if (!work.value) currentSession() else null
        val result = try {
            // A synchronous, non-cancellable commit is never abandoned
            // mid-call by UI disposal: the app scope outlives every UI.
            withContext(io) {
                val authorizer = work.authorizingSession
                // R7-02: when the ordinary-ON seam is wired, EVERY ON must
                // carry a still-valid authorizing session: present, still the
                // CURRENT session, and still the holder's Granted/Legacy stamp
                // (session equality alone does not prove the holder did not
                // fence this same session to Unknown). A blocked ON reports
                // Unknown WITHOUT calling the commit seam, so it can neither
                // flip the new session's runtime pref nor clear its
                // enable-pending marker; the new generation's resync (or, for
                // Legacy, the user's next tap) converges honestly. OFF is
                // never gated and stays always-writable to the current
                // session. The admission fence above stays first, so a
                // superseded ON is Skipped and only an expired-but-admitted
                // ON reaches this Unknown gate.
                val ordinaryOnBlocked = work.value && ordinaryOnAuthorizer != null &&
                    (authorizer == null ||
                        !(authorizer isSameSession currentSession()) ||
                        !consentHolder.isOnAuthorizationStillValid(authorizer))
                if (ordinaryOnBlocked) {
                    // R7-02 round 2: stamp with the CURRENT session so the
                    // gated Unknown is attributed to the instance it protects
                    // and cannot roll a gen2 provisional presentation / mark
                    // back to the dead gen1 authorizer in the rare ordering
                    // where a gen2 seed landed while this ON was queued.
                    // Fall back to the authorizer only when there is no
                    // current session at all.
                    BbcRuntimeWriteResult(
                        BbcWriteOutcome.Unknown, currentSession() ?: authorizer,
                    )
                } else if (authorizer != null && !(authorizer isSameSession currentSession())) {
                    // R5-03: the instance that authorized this enable is gone.
                    // NEVER write ON to a new/unverified prefs instance: the new
                    // generation's own resync re-verifies durable opt-in+marker
                    // before claiming the still-owed enable. A user OFF never
                    // carries an authorizer and is therefore never gated here.
                    BbcRuntimeWriteResult(BbcWriteOutcome.Unknown, authorizer)
                } else {
                    commitWithSession(work.value, authorizer)
                }
            }
        } catch (ce: CancellationException) {
            // A commit seam may throw CancellationException without the APP
            // scope terminating (binder interruption / a caller's scope). Do
            // NOT kill the single app-lifetime consumer — that would leave
            // later submits Accepted-but-never-run. Report honest Unknown and
            // keep draining. Propagate ONLY when the whole app scope is ending.
            if (!scope.isActive) throw ce
            if (!work.value) {
                // P1-2: a throwing OFF seam may already have entered (and
                // polluted) the attempted session's commit; fence that
                // instance. commitEntered is only claimed with a fallback.
                BbcRuntimeWriteResult(
                    BbcWriteOutcome.Unknown, attemptedSessionFallback,
                    commitEntered = attemptedSessionFallback != null,
                )
            } else {
                BbcRuntimeWriteResult(BbcWriteOutcome.Unknown)
            }
        } catch (_: Throwable) {
            if (!work.value) {
                BbcRuntimeWriteResult(
                    BbcWriteOutcome.Unknown, attemptedSessionFallback,
                    commitEntered = attemptedSessionFallback != null,
                )
            } else {
                BbcRuntimeWriteResult(BbcWriteOutcome.Unknown)
            }
        }

        // R6-02/S2-2: the seam may return AFTER a rebind. A Confirmed reply only
        // certifies the session it actually touched; if that is no longer
        // current, fold Unknown together with the touched identity so the new
        // instance is never confirmed by the old one's reply.
        val touched = result.touchedSession
        val outcome = if (touched != null && !(touched isSameSession currentSession())) {
            BbcWriteOutcome.Unknown
        } else {
            result.outcome
        }

        // P1-1/P1-2: fold an OFF outcome into the AUTHORIZATION holder BEFORE
        // the effect-axis mark below (whose early return must never swallow
        // the revocation/fence). The holder's own sequence guards make this
        // safe even when the effect mark turns out stale; its return value is
        // advisory here because a Skipped outcome must still reach
        // state.mark/onResult honestly.
        if (!work.value) {
            val holderTouched = touched
                ?: if (result.commitEntered) attemptedSessionFallback else null
            consentHolder.markUserOffOutcome(
                outcome, work.sequence, holderTouched, result.commitEntered,
            )
        }

        // mark() is sequence-aware: an outcome older than one already applied
        // is ignored. Defensive — the single consumer already serializes in
        // submit order — but it also covers a multi-threaded caller racing
        // nextSequence() against submit(). The session stamp keeps the effect
        // projection attributable to the instance that produced it.
        val applied = state.mark(outcome, work.sequence, touched)
        if (!applied) return
        try {
            work.onResult(outcome)
        } catch (_: Throwable) {
            // A UI callback must never kill the process-wide consumer.
        }
    }

    private suspend fun executeConsentWrite(work: Work.ConsentWrite) {
        // P1-A: authority is checked at EXECUTION time, not only at submit time.
        // The toggle lane is drained FIRST, so an OFF queued after accept() but
        // before this drain has already superseded/abandoned the grant. It MUST
        // not enter the store: the atomic optin=true + marker=true commit would
        // re-arm a cold-start enable after that OFF cleared the marker.
        if (!consentHolder.isConsentWriteStillAuthoritative(work.sequence, work.generation)) {
            // No durability evidence exists — markConsentWriteOutcome treats
            // Skipped as a no-op — but the caller still gets an honest result.
            consentHolder.markConsentWriteOutcome(
                BbcWriteOutcome.Skipped, work.sequence, work.generation,
                consumerOwnsEnable = true,
            )
            try {
                work.onResult(BbcWriteOutcome.Skipped)
            } catch (_: Throwable) {
                // A UI callback must never kill the process-wide consumer.
            }
            return
        }
        // R5-03 review R1: the submit-time stamp is authoritative. If prefs were
        // not resolved at submit time, take the execution-time identity ONLY when
        // it still targets this generation — a rebind must never let the NEW
        // session's identity be blamed for the OLD commit's pollution.
        val attemptedSession = work.session
            ?: currentSession()?.takeIf { it.generation == work.generation }
        val result = try {
            withContext(io) { consentCommitAt(work.generation) }
        } catch (ce: CancellationException) {
            // Same rule as the effect lane: only a terminating APP scope may
            // kill the consumer. Otherwise the interrupted commit is Unknown
            // and its instance is still fenced (fail closed).
            if (!scope.isActive) throw ce
            BbcConsentWriteResult(BbcWriteOutcome.Unknown, work.generation, attemptedSession)
        } catch (_: Throwable) {
            // A non-cancellation throw may have polluted the local mMap: fence
            // the instance the captured intent was addressing (fail closed).
            BbcConsentWriteResult(BbcWriteOutcome.Unknown, work.generation, attemptedSession)
        }
        // The durable fence / grant is recorded HERE, on the app IO lane, before
        // any UI callback sees the outcome. consumerOwnsEnable=true makes the
        // holder consume the pending UI handoff and remember that the app
        // consumer (not an Activity callback) owns the phase-2 effect write.
        val applied = consentHolder.markConsentWriteOutcome(
            result.outcome, work.sequence, result.touchedGeneration,
            consumerOwnsEnable = true, session = result.sessionIdentity,
        )
        if (!applied) return
        try {
            work.onResult(result.outcome)
        } catch (_: Throwable) {
            // A UI callback must never kill the process-wide consumer.
        }
        // Phase-2 enable: the SAME consumer that confirmed the opt-in key also
        // converges the runtime opt-out preference. Exactly-once and OFF-safe.
        if (result.outcome is BbcWriteOutcome.Confirmed) {
            driveConsumerEnable(work.sequence, result.touchedGeneration, result.sessionIdentity)
        }
    }

    /**
     * Atomic user-intent submit: allocate the sequence AND enqueue in one
     * critical section, then return the allocated sequence for caller
     * bookkeeping/telemetry. A controller must fence its result callbacks on a
     * token captured BEFORE this call (see BbcInjectionToggleController.onToggle),
     * because an inline consumer can deliver the result before we return.
     * Never blocks on the consumer.
     *
     * R7-02: for an ON intent, the holder's authorizing session is captured
     * inside the same critical section (see [ordinaryOnAuthorizer]) and
     * revalidated at execution time; a rebind in between gates the queued
     * ON to Unknown instead of writing it to the new session.
     *
     * S1-4: a dead consumer / failed send is NOT accepted. The call returns
     * [REJECTED_SEQUENCE] and reports [BbcWriteOutcome.Skipped] to [onResult]
     * (no durable key was touched), instead of handing out a sequence that will
     * never run. Mint + admission under [writerLock] is the #81 atomicity
     * invariant; [enqueueToggleLocked]'s sequence-aware slot is the phase-2
     * lane rule.
     *
     * NF-A tradeoff: once the work is admitted to [writes], a failed wake send
     * is deliberately NOT reported as a rejection (the write really is queued
     * and a later wake may run it). The price is that with the wake lane
     * permanently closed the admitted work may never execute and its [onResult]
     * is never called. Production never closes the wake lane while the app
     * scope is alive, so this is a shutdown/teardown shape, not a live-path
     * outcome; callers must not treat a returned sequence as a completion
     * guarantee.
     */
    fun submit(value: Boolean, onResult: (BbcWriteOutcome) -> Unit): Long {
        var rejected = false
        var displaced: (() -> Unit)? = null
        val seq = synchronized(writerLock) {
            // Check liveness/closure BEFORE minting: a rejected submit must
            // not burn an allocator sequence (S1-2's "no mint then return").
            // P1-1: the CONFLATED writes lane is only consulted for ON; a
            // user OFF routes through the pendingToggle slot below and must
            // not be rejected (or coalesced away) because that lane closed.
            val laneClosed = !consumer.isActive || wake.isClosedForSend ||
                (value && writes.isClosedForSend)
            if (laneClosed) {
                rejected = true
                REJECTED_SEQUENCE
            } else {
                val minted = state.nextSequence()
                afterBbcSequenceAllocatedForTests?.invoke(minted)
                if (!value) {
                    // P1-1: a user OFF is a revocation — never coalesced.
                    // Admit it to the drain-first pendingToggle slot tagged
                    // isUserRevoke, and revoke authorization at admission
                    // (markUserOffAdmitted runs inside the slot admission,
                    // after noteToggleIntent/high-water and before the wake,
                    // still under writerLock).
                    val admission = enqueueToggleLocked(
                        minted, false, onResult, {}, null,
                        isUserRevoke = true,
                        onAdmittedBeforeWake = {
                            consentHolder.markUserOffAdmitted(minted)
                        },
                    )
                    when (admission.result) {
                        BbcWorkEnqueue.Accepted, BbcWorkEnqueue.ReplacedOlder -> {
                            displaced = admission.displaced
                            minted
                        }
                        // A fresh monotonic OFF can only lose the slot to a
                        // concurrently closed/dead wake lane (or a test-only
                        // higher explicit sequence): report it rejected
                        // honestly instead of promising a run.
                        BbcWorkEnqueue.SupersededByNewer, BbcWorkEnqueue.Rejected -> {
                            rejected = true
                            REJECTED_SEQUENCE
                        }
                    }
                } else {
                    // R7-02: capture the ordinary-ON authorizing session HERE,
                    // inside writerLock after minting, so allocation, capture
                    // and enqueue are one critical section. A rebind landing
                    // after this submit therefore invalidates the captured
                    // token (generation change clears the holder stamp) instead
                    // of silently re-pairing the old authorization with the new
                    // session. OFF never captures and stays always-writable.
                    val authorizer = ordinaryOnAuthorizer?.invoke()
                    val sent = writes.trySend(Work.Toggle(minted, value, onResult, {}, authorizer))
                    if (!sent.isSuccess) {
                        // F-04: a failed send admits nothing, so no intent may be
                        // recorded: a phantom "latest intent" would outlive a write
                        // that never entered the lane. (The precheck makes this
                        // reachable only if a lane closes concurrently.)
                        rejected = true
                        REJECTED_SEQUENCE
                    } else {
                        // F-04/N-02: record the intent only once the work is really
                        // in the lane, and BEFORE the wake. Under an inline
                        // (Unconfined) consumer, wake.trySend runs the work before
                        // it returns; a note after it would miss that very intent.
                        state.noteToggleIntent(minted, value)
                        admittedHighWater.accumulateAndGet(minted, ::maxOf)
                        // N-01: the wake channel is CONFLATED (a send never
                        // suspends and replaces a pending signal) and is never
                        // closed while the app scope is alive, so after the
                        // precheck this send cannot fail in production. The work is
                        // already admitted to writes, so it is reported as admitted
                        // instead of rejecting a write that is queued to run.
                        wake.trySend(Unit)
                        minted
                    }
                }
            }
        }
        displaced?.let(::notifyReplaced)
        if (rejected) notifyResult(onResult, BbcWriteOutcome.Skipped)
        return seq
    }

    /**
     * TEST-ONLY / explicit-sequence overload, kept for the #81 race test that
     * deliberately allocates in one order and submits in the opposite order.
     * It does NOT mint a sequence; the admission fence in [executeToggle] keeps
     * stale explicit sequences harmless (and reports Skipped to their caller).
     * Production callers must use the atomic [submit] above.
     */
    @androidx.annotation.VisibleForTesting
    fun submitWithExplicitSequenceForTests(
        sequence: Long,
        value: Boolean,
        onResult: (BbcWriteOutcome) -> Unit,
    ) {
        enqueueToggle(sequence, value, onResult, {})
    }

    /**
     * Enqueue the runtime ENABLE on the consumer's own authority. [reason] is
     * in the app-scoped intent sequence domain, so a newer OFF (higher sequence,
     * or an abandon fence) always wins. [generation] is the instance the grant
     * actually touched: enable ownership is generation-scoped so a rebind can
     * claim the same still-owed enable once without duplicating it here. The
     * same-axis slot rule additionally rejects this handoff if a newer toggle
     * is already pending.
     *
     * S1-2: the authority check, sequence allocation and slot admission run in
     * ONE [writerLock] critical section. A Main-thread OFF can no longer land
     * between "precheck passed" and "minted", burning an allocator sequence
     * that used to fence that OFF away.
     */
    private suspend fun driveConsumerEnable(
        reason: Long,
        generation: Long,
        session: BbcConsentSessionIdentity? = null,
    ): Boolean {
        // Cheap, non-mutating precheck so an already-impossible enable does not
        // even take the lock. The authoritative re-check happens under it.
        if (!consumerEnableStillWanted(reason, generation)) return false
        // TEST-ONLY suspension point: deliberately OUTSIDE writerLock. The
        // resume path must re-check everything; it may not trust the precheck.
        beforeEffectSequenceMintHook?.invoke()
        var effectSequence = -1L
        var displaced: (() -> Unit)? = null
        val admitted = synchronized(writerLock) {
            if (!consumerEnableStillWanted(reason, generation)) {
                false
            } else {
                effectSequence = state.nextSequence()
                val admission =
                    enqueueToggleLocked(effectSequence, true, {}, {}, session)
                when (admission.result) {
                    // ReplacedOlder is still a committed enable: an older
                    // pending ON was explicitly superseded by this newer,
                    // same-axis handoff. Only a newer intent that already owns
                    // the slot rejects the enable.
                    BbcWorkEnqueue.Accepted, BbcWorkEnqueue.ReplacedOlder -> {
                        displaced = admission.displaced
                        admittedHighWater.accumulateAndGet(effectSequence, ::maxOf)
                        true
                    }
                    BbcWorkEnqueue.SupersededByNewer, BbcWorkEnqueue.Rejected -> false
                }
            }
        }
        // F-02: the displaced work's callback is foreign code and runs OUTSIDE
        // the admission lock, exactly like the enqueueToggle wrapper.
        displaced?.let(::notifyReplaced)
        if (admitted) effectSequenceMintHook?.invoke(effectSequence)
        return admitted
    }

    /**
     * Non-mutating authority check shared by the precheck and the locked
     * re-check. Never mints and never enqueues.
     */
    private fun consumerEnableStillWanted(reason: Long, generation: Long): Boolean {
        // STRICT ownership: a resync may have claimed a NEWER enable token R.
        // `isEnableHandledBy(S)` would still be true for S<R and would enqueue
        // a second enable; only the exact current owner may drive one.
        if (!consentHolder.isEnableOwner(reason, generation)) return false
        if (consentHolder.latestAbandonSequence() > reason) return false
        // P1-1: an admitted-but-unsettled user OFF newer than this grant vetoes
        // the enable even if its intent record was already superseded by a
        // newer ON record (the pending revoke is the stronger evidence).
        if (consentHolder.hasPendingRevokeAfter(reason)) return false
        if (state.latestIntentProjectedValue() == false) return false
        // A durable Confirmed(false) newer than the grant is a real OFF; no
        // pending intent remains after it is acknowledged, so it must veto here.
        return !newerConfirmedOffVetoes(reason)
    }

    /**
     * A Confirmed effect is the strongest evidence this process has. An OFF
     * applied at/after [reason] is newer than the grant, while one applied
     * before it is only the prior setting (R5-04) and must not veto forever.
     *
     * N1: this reads the MARK ([BbcToggleRuntimeState.appliedConfirmedValue]),
     * never the [BbcEffectStatus] presentation. A newer session's TRUE read may
     * correct the row to a provisional ON, but the durable Confirmed OFF keeps
     * vetoing the owed enable.
     */
    private fun newerConfirmedOffVetoes(reason: Long): Boolean {
        // NF-1: ONE snapshot, so the value and sequence always describe the
        // same applied mark even if a concurrent mark lands between reads.
        val applied = state.appliedMark()
        return applied.confirmedValue == false && applied.sequence >= reason
    }

    /**
     * Cold-start convergence: enqueue the still-owed runtime enable exactly
     * once per generation.
     *
     * S1-2/S1-6: the sequence is minted INSIDE the admission critical section
     * and the ACTUAL minted value is the claim token (no `latestSequence()+1`
     * prediction). Authority re-checks, claim, mint, slot admission and
     * high-water update therefore observe one consistent ordering; a rejected
     * path never leaves a burned allocator sequence that could fence an OFF.
     */
    private suspend fun maybeDriveResyncEnable(
        generation: Long,
        enablePending: Boolean,
        session: BbcConsentSessionIdentity? = null,
        runtime: BbcRuntimePrefValue = BbcRuntimePrefValue.UNAVAILABLE,
    ) {
        // Cold-start convergence requires the APP-ONLY durable marker from the
        // SAME coherent snapshot as optin=true. optin=true alone is NOT enough:
        // a durable user OFF only writes the effect pref, and the OFF cleared
        // this marker in the same commit. Without the marker a cold-start
        // resync would silently flip the user's OFF back ON.
        if (!enablePending) return
        // R5-04: the grant reason must come from the VERIFIED grant attempt,
        // not only from a Confirmed consent reply. A rebind can lose that reply
        // after the durable optin+marker commit landed; the fresh authoritative
        // read verified it and the holder promoted the attempt.
        // The OFF/cancel comparison uses this GRANT sequence, not the freshly
        // minted one (which would outrank every recorded abandon).
        val reason = consentHolder.effectiveGrantSequence()
        if (!resyncEnableStillWanted(reason, runtime)) return
        // TEST-ONLY suspension point: deliberately OUTSIDE writerLock. The
        // resume path must re-check authority; it may not trust this precheck.
        beforeEffectSequenceMintHook?.invoke()
        var effectSequence = -1L
        var displaced: (() -> Unit)? = null
        val admitted = synchronized(writerLock) {
            if (!resyncEnableStillWanted(reason, runtime)) {
                false
            } else {
                // Mint FIRST: the real number is the claim token. The allocator
                // may advance without admission, which is harmless now that the
                // execute fence uses admittedHighWater, never the allocator.
                // F-03: a claim can still refuse (ownership already covers this
                // grant, or a test injected a holder mutation) and the slot can
                // refuse a newer same-axis toggle. In both cases the mint is
                // allocator-only, and keeping the claimed owner token prevents a
                // duplicate enable for this older grant; a genuinely newer grant
                // can still outrank it.
                effectSequence = state.nextSequence()
                if (!consentHolder.tryClaimResyncEnable(
                        generation, reason, enablePending, effectSequence,
                    )
                ) {
                    false
                } else {
                    val admission =
                        enqueueToggleLocked(effectSequence, true, {}, {}, session)
                    when (admission.result) {
                        BbcWorkEnqueue.Accepted, BbcWorkEnqueue.ReplacedOlder -> {
                            displaced = admission.displaced
                            admittedHighWater.accumulateAndGet(effectSequence, ::maxOf)
                            true
                        }
                        BbcWorkEnqueue.SupersededByNewer, BbcWorkEnqueue.Rejected -> false
                    }
                }
            }
        }
        // F-02: displaced callback outside the lock.
        displaced?.let(::notifyReplaced)
        if (admitted) effectSequenceMintHook?.invoke(effectSequence)
    }

    /**
     * Non-mutating resync vetoes (S1-2): repeated before and inside the
     * admission lock. The holder's claim still performs the authoritative
     * generation/ownership/abandon checks.
     *
     * R6-02/S2-1: [runtime] is the CURRENT session's coherent runtime value from
     * the SAME authoritative snapshot as optin/marker. A Confirmed effect is
     * judged against it, never assumed to describe the current instance:
     *  * Confirmed(true) + runtime TRUE: genuinely ON, no second enable;
     *  * Confirmed(true) + runtime FALSE/ABSENT: the old mark is not proof the
     *    new session is ON. The owed enable may converge ONCE (generation-scoped
     *    ownership still prevents duplicates for the same generation);
     *  * Confirmed(true) + runtime UNAVAILABLE: never claim ON from a failed
     *    read; stay neutral and retry on the next coherent read;
     *  * Confirmed(false) APPLIED after the grant is a real newer OFF and must
     *    veto. Applied BEFORE the grant it is only the prior setting and must
     *    NOT permanently veto the still-owed enable (R5-04).
     *
     * N1: the Confirmed branch reads the MARK
     * ([BbcToggleRuntimeState.appliedConfirmedValue]), not the [BbcEffectStatus]
     * presentation, so a newer session's TRUE read can correct the UI without
     * unlocking the OFF veto.
     */
    private fun resyncEnableStillWanted(reason: Long, runtime: BbcRuntimePrefValue): Boolean {
        if (runtime == BbcRuntimePrefValue.UNAVAILABLE) return false
        // NF-1: ONE snapshot for the value+sequence pair.
        val applied = state.appliedMark()
        when (applied.confirmedValue) {
            false -> if (applied.sequence >= reason) return false
            true -> if (runtime == BbcRuntimePrefValue.TRUE) return false
            null -> Unit
        }
        if (state.latestIntentProjectedValue() == false) return false
        if (consentHolder.latestAbandonSequence() > reason) return false
        // P1-1: same pending-revoke veto as the consumer enable (a resync
        // read resolved BEFORE the OFF admission must not resurrect it).
        if (consentHolder.hasPendingRevokeAfter(reason)) return false
        return true
    }

    /** One slot admission plus the displaced callback, if any. */
    private class ToggleAdmission(
        val result: BbcWorkEnqueue,
        val displaced: (() -> Unit)? = null,
    )

    private fun enqueueToggle(
        sequence: Long,
        value: Boolean,
        onResult: (BbcWriteOutcome) -> Unit,
        onReplaced: () -> Unit,
        authorizingSession: BbcConsentSessionIdentity? = null,
    ): BbcWorkEnqueue {
        // Callbacks are invoked AFTER leaving writerLock: they are foreign code
        // and must never be able to re-enter this serializer while it holds
        // the slot invariant. Callers must not rely on re-entrant enqueueing
        // from within onReplaced/onCoalesced.
        val admission = synchronized(writerLock) {
            enqueueToggleLocked(sequence, value, onResult, onReplaced, authorizingSession)
        }
        admission.displaced?.let(::notifyReplaced)
        return admission.result
    }

    /**
     * Slot admission; the caller MUST hold [writerLock]. A successful
     * admission updates [admittedHighWater] in the same critical section, so
     * "accepted" and "visible to the execute fence" can never disagree.
     */
    private fun enqueueToggleLocked(
        sequence: Long,
        value: Boolean,
        onResult: (BbcWriteOutcome) -> Unit,
        onReplaced: () -> Unit,
        authorizingSession: BbcConsentSessionIdentity? = null,
        isUserRevoke: Boolean = false,
        onAdmittedBeforeWake: (() -> Unit)? = null,
    ): ToggleAdmission {
        val old = pendingToggle.get()
        if (old != null && old.sequence >= sequence) {
            return ToggleAdmission(BbcWorkEnqueue.SupersededByNewer)
        }
        val work = Work.Toggle(
            sequence, value, onResult, onReplaced, authorizingSession, isUserRevoke,
        )
        pendingToggle.set(work)
        // Accepted must mean SOMETHING WILL RUN. A dead consumer or a closed
        // wake lane invalidates the promise BEFORE anything is recorded:
        // restore the slot and report Rejected. No replaced callback fires
        // (nothing was displaced). The writerLock guard keeps the consumer
        // from popping the slot between set and wake.
        if (!consumer.isActive || wake.isClosedForSend) {
            pendingToggle.compareAndSet(work, old)
            return ToggleAdmission(BbcWorkEnqueue.Rejected)
        }
        state.noteToggleIntent(sequence, value)
        admittedHighWater.accumulateAndGet(sequence, ::maxOf)
        // P1-1: admission side-effects that must be visible before any
        // execution (the user-OFF revocation mark) run here, still under
        // writerLock and before the wake. A wake failure from here on is a
        // concurrent-close shutdown shape only (the precheck above plus the
        // CONFLATED channel make it unreachable in production).
        onAdmittedBeforeWake?.invoke()
        if (!wakeConsumer()) {
            pendingToggle.compareAndSet(work, old)
            return ToggleAdmission(BbcWorkEnqueue.Rejected)
        }
        return if (old == null) {
            ToggleAdmission(BbcWorkEnqueue.Accepted)
        } else {
            ToggleAdmission(BbcWorkEnqueue.ReplacedOlder, old.onReplaced)
        }
    }

    private fun enqueueConsentWrite(
        sequence: Long,
        generation: Long,
        onResult: (BbcWriteOutcome) -> Unit,
        onReplaced: () -> Unit,
    ): BbcWorkEnqueue {
        var displaced: (() -> Unit)? = null
        val result = synchronized(writerLock) {
            val old = pendingConsentWrite.get()
            if (old != null && old.sequence >= sequence) {
                BbcWorkEnqueue.SupersededByNewer
            } else {
                val work = Work.ConsentWrite(
                    sequence, generation, onResult, onReplaced, currentSession(),
                )
                pendingConsentWrite.set(work)
                if (!wakeConsumer()) {
                    pendingConsentWrite.compareAndSet(work, old)
                    BbcWorkEnqueue.Rejected
                } else if (old == null) {
                    BbcWorkEnqueue.Accepted
                } else {
                    displaced = old.onReplaced
                    BbcWorkEnqueue.ReplacedOlder
                }
            }
        }
        displaced?.let(::notifyReplaced)
        return result
    }

    /**
     * A wake-up is only a promise when the single lifetime consumer is still
     * running and the CONFLATED channel accepted the signal. Both conditions
     * are checked before any enqueue reports Accepted/ReplacedOlder.
     */
    private fun wakeConsumer(): Boolean =
        consumer.isActive && wake.trySend(Unit).isSuccess

    private fun notifyReplaced(callback: () -> Unit) {
        try {
            callback()
        } catch (_: Throwable) {
            // A replaced caller's bookkeeping must never break the writer.
        }
    }

    /**
     * Never blocks. [BbcWorkEnqueue] tells the caller whether this intent will
     * run, replaced an older same-axis intent, was rejected because a newer
     * same-axis intent owns the slot, or was rejected because the app-lifetime
     * consumer is gone. A work that IS admitted but is later dropped by the
     * pre-commit admission fence still receives [BbcWriteOutcome.Skipped] on
     * [onResult] (never a silent disappearance). A REJECTED enqueue delivers no
     * result callback at all: the returned enum is the answer. P1-3: the
     * accepted intent is recorded app-scoped BEFORE enqueueing so a rebuilt
     * View can project it while the commit is still in flight (or after an
     * Unknown outcome) instead of replaying a stale Confirmed effect.
     */
    @androidx.annotation.VisibleForTesting
    fun submit(
        sequence: Long,
        value: Boolean,
        onReplaced: () -> Unit = {},
        onResult: (BbcWriteOutcome) -> Unit,
    ): BbcWorkEnqueue = enqueueToggle(sequence, value, onResult, onReplaced)

    /**
     * Schedule the pre-activation opt-in write on the app-scoped IO lane.
     * [sequence] is the dialog intent sequence; [generation] the service
     * generation captured at user-intent time. Both are fenced by the holder.
     */
    fun submitConsentWrite(
        sequence: Long,
        generation: Long,
        onReplaced: () -> Unit = {},
        onResult: (BbcWriteOutcome) -> Unit,
    ): BbcWorkEnqueue = enqueueConsentWrite(sequence, generation, onResult, onReplaced)

    /**
     * Schedule an authoritative durable read/resync on the app-scoped IO lane.
     * Reads coalesce with OTHER READS ONLY: a queued user toggle or consent
     * write is never touched, and the displaced read's callback is reported via
     * [onCoalesced] rather than an outcome callback.
     */
    fun submitConsentRead(
        onCoalesced: () -> Unit = {},
        onResult: (BbcConsentAuthoritativeRead) -> Unit = {},
    ): BbcWorkEnqueue {
        var coalesced: (() -> Unit)? = null
        val result = synchronized(writerLock) {
            val old = pendingRead.get()
            val work = Work.ConsentRead(onResult, onCoalesced)
            pendingRead.set(work)
            if (!wakeConsumer()) {
                pendingRead.compareAndSet(work, old)
                BbcWorkEnqueue.Rejected
            } else if (old == null) {
                BbcWorkEnqueue.Accepted
            } else {
                coalesced = old.onCoalesced
                BbcWorkEnqueue.ReplacedOlder
            }
        }
        coalesced?.let(::notifyReplaced)
        return result
    }

    /**
     * PR #90 Phase 3: schedule the authoritative persisted-effect read on the
     * app IO lane (never a Main-thread binder call). Reads coalesce with OTHER
     * effect reads only; a displaced read's callback is reported via
     * [onCoalesced]. User writes are never touched.
     */
    fun submitEffectRead(
        onCoalesced: () -> Unit = {},
        onResult: (BbcRuntimePrefValue) -> Unit = {},
    ): BbcWorkEnqueue {
        var coalesced: (() -> Unit)? = null
        val result = synchronized(writerLock) {
            val old = pendingEffectRead.get()
            val work = Work.EffectRead(onResult, onCoalesced)
            pendingEffectRead.set(work)
            if (!wakeConsumer()) {
                pendingEffectRead.compareAndSet(work, old)
                BbcWorkEnqueue.Rejected
            } else if (old == null) {
                BbcWorkEnqueue.Accepted
            } else {
                coalesced = old.onCoalesced
                BbcWorkEnqueue.ReplacedOlder
            }
        }
        coalesced?.let(::notifyReplaced)
        return result
    }

    /**
     * Last ALLOCATOR sequence issued in this app process (tests/telemetry).
     * This is deliberately NOT the admission fence: dialog/consent/enable
     * bookkeeping also allocates. The writer fence is [admittedHighWater].
     */
    fun latestSequence(): Long = state.latestSequence()

    /** Test seam: the app-lifetime consumer must survive controller disposal. */
    internal fun isConsumerActive(): Boolean = consumer.isActive

    /** Test seam: how many dequeued writes the admission fence rejected before commit. */
    internal fun skippedWrites(): Int = skippedWrites

    /** Test seam: the newest sequence actually admitted to a writer lane. */
    internal fun admittedHighWater(): Long = admittedHighWater.get()

    private fun notifyResult(callback: (BbcWriteOutcome) -> Unit, outcome: BbcWriteOutcome) {
        try {
            callback(outcome)
        } catch (_: Throwable) {
            // A caller callback must never kill the process-wide consumer.
        }
    }

    internal companion object {
        /**
         * Returned by the atomic [submit] when the intent was NOT admitted
         * (dead consumer / closed lane). It is never a valid sequence: the
         * allocator starts at 1. The caller's `onResult` receives
         * [BbcWriteOutcome.Skipped] in the same situation.
         */
        const val REJECTED_SEQUENCE: Long = -1L
    }
}
