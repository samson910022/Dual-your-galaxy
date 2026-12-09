// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
//
// PR #74 round 3 / R3-1 + D05: app-process-local holder for the BBC toggle's
// latest KNOWN write outcome. Framework-free so JVM tests can exercise it
// directly.
package com.galaxydual.plus

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * App-process-local record of the BBC opt-out toggle's last write outcome.
 *
 * `confirmedOrUnknown == null` means UNKNOWN (a failed commit): it must never
 * be interpreted as "restored to the old value". The value here is only what
 * THIS app process last saw confirmed, not a re-read of the persisted source.
 *
 * This holder is scoped to the Application process, NOT persisted. In
 * production it is seeded NEUTRAL: no binder read happens in the Application's
 * lazy initializer (PR #90 Phase 3 R3-06a/E2 — a Main-thread binder read could
 * block behind the lazy monitor held by the bind IO coroutine). The persisted
 * value is instead read on the app IO lane by [BbcToggleCoordinator]'s effect
 * work item and folded in via [seedEffectFromPersistedRead] as a PROVISIONAL
 * value, never as a Confirmed write acknowledgement. A dialog/Activity rebuild
 * must reuse the app-scoped instance so [nextSequence] stays monotonic.
 *
 * This is NOT the hook process's `bbcConfirmedOffAtMs`, which governs BBC gate
 * decisions when the hook cannot read the preference. It is also NOT a
 * deletion guard: the BBC opt-out does not protect against Samsung's cold-start
 * deletion (issue #75).
 *
 * All methods are thread-safe and never throw: [mark] advances the sequence
 * fence and the confirmed/unknown value together via a single compare-and-set
 * over an immutable state snapshot, so concurrent marks cannot let an older
 * sequence's value win.
 *
 * @param initialConfirmed **Provisional UI seed only** — supplied by framework-
 *   free tests and legacy callers. Production passes no value (NEUTRAL) so no
 *   binder call is made on the Main thread while acquiring this holder; the
 *   authoritative value arrives later through [seedEffectFromPersistedRead] on
 *   the IO lane. It is NOT a write confirmation and must not be treated as
 *   acknowledged until the first `mark(Confirmed(...))` for a submitted intent.
 *   A read of the preference cannot tell whether a prior write was acknowledged
 *   (the local mMap may be optimistically polluted, and the hook may serve a
 *   cached value).
 */
internal class BbcToggleRuntimeState(
    initialConfirmed: Boolean? = null,
    /**
     * Shared with [BbcActivationConsentHolder] in production so a user OFF and
     * a pending consent intent are compared in ONE app-scoped sequence domain.
     * [BbcToggleCoordinator] refuses to wire a holder and a state that do not
     * share this exact instance. A standalone holder keeps its own counter.
     */
    internal val sequence: AtomicLong = AtomicLong(),
) {
    /**
     * Immutable snapshot so the sequence fence and value can move in one CAS.
     * [confirmed] distinguishes a real Confirmed effect mark from an Unknown
     * outcome: only a Confirmed mark may acknowledge the user's latest intent.
     * [session] is the I/O session the mark belongs to (R6-02/S2-2): a
     * Confirmed reply from a session that has since been rebound must never be
     * read as evidence about the NEW instance. `null` is the legacy/unstamped
     * case (framework-free callers, no session known).
     */
    private data class MarkedState(
        val sequence: Long,
        val value: Boolean?,
        val confirmed: Boolean,
        val session: BbcConsentSessionIdentity? = null,
    )

    /**
     * Highest applied sequence and confirmed/unknown value held together.
     * Keeping both in one [AtomicReference] lets [mark] advance them atomically:
     * a concurrent older mark can never overwrite a newer sequence's value.
     */
    private val state = AtomicReference(MarkedState(0L, initialConfirmed, false))

    /**
     * PR #90 P1-3: the LATEST user effect-toggle intent, recorded app-scoped
     * when the coordinator accepts submit(sequence, value, ...). A rebuilt View
     * must not lose it: a per-View local starts at null while the effect axis
     * replays an older Confirmed value, which used to flip a user's OFF back ON
     * before the OFF commit had landed.
     */
    private data class LatestToggleIntent(val sequence: Long, val value: Boolean)

    private val latestToggleIntent = AtomicReference<LatestToggleIntent?>(null)

    /**
     * E04: read-only, app-scoped projection of the last APPLIED mark for the UI.
     * Seeded with [BbcEffectStatus.Provisional] so "Confirmed" still literally
     * means a mark(Confirmed) happened. StateFlow replays the current value to a
     * newly subscribed dialog, so a rebuilt dialog learns the outcome of an
     * in-flight app-scoped commit; a live dialog sees every later mark.
     *
     * Emitted from [mark] (via [applyOutcome]) and from
     * [seedEffectFromPersistedRead], never from submit()/tap paths: D05's global
     * serialization stays the single ordering authority. A provisional read is
     * always a weaker seed than a Confirmed mark.
     */
    private val _effectStatus = MutableStateFlow<BbcEffectStatus>(BbcEffectStatus.Provisional)
    val effectStatus: StateFlow<BbcEffectStatus> = _effectStatus.asStateFlow()

    /**
     * R7-01 presentation watermark: the newest session evidence that has
     * governed [_effectStatus]. [MarkedState] above stays the write-history /
     * resync-veto record and is never rewritten by a seed; this watermark
     * only fences PRESENTATION folds so a late older-session read (or, once
     * stamped evidence exists, any stamp-less read) cannot overwrite a newer
     * session's presentation. Guarded by the same `@Synchronized` sections as
     * [applyOutcome]/[seedEffectFromPersistedRead]; advanced monotonically
     * by an accepted stamped seed, a stamped mark, or a generation bump
     * ([session] is null after a bump until that generation's own stamped
     * read/mark lands). [stampedEver] records whether any stamped evidence
     * was ever seen, which is what makes stamp-less reads legacy-only.
     */
    private data class PresentationWatermark(
        val generation: Long,
        val session: BbcConsentSessionIdentity?,
        val stampedEver: Boolean,
    )

    private var presentationWatermark = PresentationWatermark(-1L, null, false)

    /** Monotonic watermark advance; the caller must hold the synchronized section. */
    private fun advancePresentationWatermark(session: BbcConsentSessionIdentity) {
        val current = presentationWatermark
        when {
            session.generation > current.generation ->
                presentationWatermark =
                    PresentationWatermark(session.generation, session, true)
            session.generation == current.generation && current.session == null ->
                presentationWatermark =
                    PresentationWatermark(current.generation, session, true)
            else -> Unit // never regress; an equal-generation identity is kept
        }
    }

    /**
     * `null` means UNKNOWN. The getter reads the value from the latest state
     * successfully committed by [mark]. An IO-lane persisted read does NOT
     * touch this value: it is strictly a write-outcome record, so a read can
     * never be mistaken for a write acknowledgement (see
     * [seedEffectFromPersistedRead]).
     */
    val confirmedOrUnknown: Boolean?
        get() = state.get().value

    /**
     * NF-1: ONE atomic snapshot of the last APPLIED mark: its sequence and, when
     * it is a Confirmed write acknowledgement, its value (`null` for Unknown /
     * no mark). Callers that must compare both (the OFF vetoes) read this once
     * instead of two independent `state.get()` calls that a concurrent [mark]
     * could tear apart.
     */
    internal data class AppliedMark(
        val sequence: Long,
        val confirmedValue: Boolean?,
    )

    /** NF-1: single-snapshot accessor for the last applied mark. */
    internal fun appliedMark(): AppliedMark = state.get().let {
        AppliedMark(it.sequence, if (it.confirmed) it.value else null)
    }

    /**
     * R5-04: the sequence of the last APPLIED [mark] outcome (`0` before any
     * sequence-aware mark). Read-only: it does not change [mark]/[applyOutcome]
     * semantics or advance the fence. The coordinator compares it with the
     * verified grant-attempt sequence so an OLD Confirmed(false) from a prior
     * setting cannot veto a NEWER grant whose enable is still owed after a
     * rebind. A Confirmed(false) APPLIED after that grant still wins.
     */
    fun appliedSequence(): Long = appliedMark().sequence

    /**
     * N1: the value of the last APPLIED mark when it was a Confirmed write
     * acknowledgement, or `null` for Unknown / no mark. Unlike [effectStatus],
     * this projection is NEVER displaced by a provisional persisted read: a
     * newer session's TRUE read may correct the row presentation, but the
     * durable Confirmed(false) stays the OFF evidence the resync veto reads.
     */
    fun appliedConfirmedValue(): Boolean? = appliedMark().confirmedValue

    /**
     * R6-02/S2-2: the I/O session attributed to the last APPLIED [mark], or
     * `null` for a legacy/unstamped mark. The runtime effect projection is
     * judged per session: a Confirmed from an old session is not evidence
     * about the current one.
     */
    @androidx.annotation.VisibleForTesting
    fun appliedSession(): BbcConsentSessionIdentity? = state.get().session

    /**
     * PR #90 Phase 3 (R3-06a/E2): fold an authoritative persisted value that was
     * read on the app IO lane into the UI projection as a NEUTRAL seed.
     *
     * This deliberately does NOT call [mark] and does NOT advance the sequence
     * fence: a read is not a write outcome. It emits
     * [BbcEffectStatus.ProvisionalRead] (unverified presentation) instead of
     * [BbcEffectStatus.Confirmed], so the checkbox shows the persisted value
     * without claiming the daemon acknowledged a write. A Confirmed mark's
     * PRESENTATION is kept for the SAME session (or when either side is
     * legacy/unstamped); only a genuinely newer session's stamped read may
     * replace it (see the session-aware overload), for a Confirmed OFF and
     * ON alike (R7-01). The mark itself is never erased or advanced by a
     * seed: it stays the resync-veto history via [appliedConfirmedValue].
     *
     * `null` (absent / unreadable key) supplies no value — the row stays neutral
     * rather than fabricating the legacy default-true seed.
     */
    @Synchronized // same critical section as [applyOutcome]
    internal fun seedEffectFromPersistedRead(value: Boolean?) {
        if (value == null) return // legacy seam: no definite value => no fabricated seed
        seedEffectFromPersistedRead(
            if (value) BbcRuntimePrefValue.TRUE else BbcRuntimePrefValue.FALSE,
        )
    }

    /**
     * R5-02: authoritative four-state seed from the app IO lane. Carries the
     * ABSENT vs UNAVAILABLE reason so an authorized install can seed checked
     * (unverified) on ABSENT while a failed read stays neutral and never ON.
     *
     * Still NEVER calls [mark], NEVER advances the sequence fence and NEVER
     * emits [BbcEffectStatus.Confirmed].
     *
     * R7-01 (superseding the R6-02 value guards): a genuinely NEWER session's
     * stamped read ALWAYS replaces the presentation with the provisional
     * mapping below — for a Confirmed OFF and a Confirmed ON alike, for every
     * runtime value (TRUE/FALSE/ABSENT/UNAVAILABLE). The MARK is never
     * touched: it remains the durable history the R5-04 resync veto reads via
     * [appliedConfirmedValue]/[appliedSequence], so a corrected presentation
     * can neither unlock nor invent an enable. A Confirmed presentation is
     * displaced only by a read that passes every freshness guard:
     *  * same session (or either side unstamped/legacy): Confirmed wins;
     *  * same prefs map at a higher generation: not fresh evidence (F4);
     *  * an EQUAL generation with a different prefs identity: not newer (N4);
     *  * an older session's late read never overwrites a newer presentation.
     *
     * The [presentationWatermark] fences every fold (not only Confirmed):
     * generation `<` the watermark, or `==` it under a different session than
     * the watermark's, is rejected; a stamp-less read is accepted only while
     * no stamped evidence was ever recorded (pure legacy). Post-bump (the
     * watermark session is null) stamped reads accept.
     */
    @Synchronized
    internal fun seedEffectFromPersistedRead(
        runtime: BbcRuntimePrefValue,
        session: BbcConsentSessionIdentity? = null,
    ) {
        val watermark = presentationWatermark
        if (session == null) {
            if (watermark.stampedEver) return
        } else {
            if (session.generation < watermark.generation) return
            if (session.generation == watermark.generation && watermark.session != null &&
                !(session isSameSession watermark.session)
            ) {
                return
            }
        }
        val current = _effectStatus.value
        if (current is BbcEffectStatus.Confirmed) {
            val marked = state.get().session
            if (marked == null || session == null || session isSameSession marked) {
                return
            }
            // R6-02/F4: a repeated bind of the SAME prefs map is not fresh
            // evidence, even at a higher generation. Production bumps the
            // generation on every bind, so generation ORDER identifies a
            // genuinely newer session; prefs identity catches the same-map case.
            if (session isSamePrefs marked) return
            // N4: generation is unique per session in production (every bind
            // bumps it), so an EQUAL generation with a different prefs identity
            // is not newer evidence. Only a strictly greater generation may
            // displace the presentation.
            if (session.generation <= marked.generation) return
            // R7-01: every other genuinely-newer stamped read falls through
            // and replaces the presentation, whatever the Confirmed value or
            // runtime. The mark stays exactly as recorded for the veto.
        }
        val definite = when (runtime) {
            BbcRuntimePrefValue.TRUE -> true
            BbcRuntimePrefValue.FALSE -> false
            else -> null
        }
        _effectStatus.value = if (definite != null) {
            BbcEffectStatus.ProvisionalRead(definite)
        } else {
            BbcEffectStatus.ProvisionalRuntimeRead(runtime, null)
        }
        session?.let { advancePresentationWatermark(it) }
    }

    /**
     * R7-01: a service bind/death bump invalidates the PRESENTATION (back to
     * neutral [BbcEffectStatus.Provisional]) and raises the watermark so a
     * late read from the dead generation is rejected. The mark history
     * ([MarkedState]) is deliberately untouched: the resync veto keeps
     * reading it. Called from `GalaxyApp`'s generation bump, which covers
     * both bind and death; this holder stays binder-free/lazy-safe (a plain
     * in-memory fold, no I/O).
     */
    @Synchronized
    internal fun onServiceGenerationChanged(generation: Long) {
        val watermark = presentationWatermark
        if (generation <= watermark.generation) return
        _effectStatus.value = BbcEffectStatus.Provisional
        presentationWatermark =
            PresentationWatermark(generation, null, watermark.stampedEver)
    }

    /** Globally monotonic intent sequence for this app process (never resets on UI rebuild). */
    fun nextSequence(): Long = sequence.incrementAndGet()

    /**
     * The last sequence ISSUED by [nextSequence] (0 before the first intent) —
     * the allocator high-water, NOT the writer-admission fence. Dialog, consent
     * and auto-enable bookkeeping also allocate here; [BbcToggleCoordinator]
     * owns the separate admitted high-water used to fence writes (R6-01/S1-1).
     * [mark] separately fences results.
     */
    fun latestSequence(): Long = sequence.get()

    /**
     * P1-3: record a user toggle intent at submit-accept time. Sequence-aware:
     * a stale/duplicate submit can never replace a newer intent (the CONFLATED
     * coordinator slot may hold only the newest one, but the record must also
     * survive a racing multi-threaded caller).
     */
    @Synchronized
    fun noteToggleIntent(sequence: Long, value: Boolean) {
        val current = latestToggleIntent.get()
        if (current == null || sequence >= current.sequence) {
            latestToggleIntent.set(LatestToggleIntent(sequence, value))
        }
    }

    /**
     * P1-A: record the NEWEST user value at the START of a UI handler, BEFORE
     * that handler's first render, so the projection can never show an older
     * app-scoped intent over the tap the user just made. Reserving a sequence
     * here is harmless bookkeeping: the controller's later submit() assigns a
     * newer sequence for the same value and supersedes this record.
     *
     * Used by the effect-toggle taps and by consent-dialog accept (whose ON
     * reaches the effect writer only after the consent commit is confirmed).
     */
    fun noteLatestUserIntent(value: Boolean): Long {
        val sequence = nextSequence()
        noteToggleIntent(sequence, value)
        return sequence
    }

    /**
     * P1-A: cancel/back/show-failure restores the pre-dialog value with ZERO
     * effect writes. Drop any app-scoped intent left by an older UI or an
     * in-flight tap so a later render cannot repaint the restored value with
     * that stale intent; the restored local value stays authoritative until a
     * real Confirmed effect acknowledges it.
     */
    @Synchronized
    fun abandonLatestUserIntent() {
        latestToggleIntent.set(null)
    }

    /**
     * P1-3 projection seam: the user's latest intent while it is still the
     * authority for the checkbox, or null once a Confirmed effect mark has
     * acknowledged it.
     *
     * Rule (sequence-aware):
     *  - an intent whose sequence is NEWER than the applied mark wins (its
     *    commit has not landed yet — a rebuilt View must keep showing it);
     *  - an intent at the SAME sequence as an Unknown mark also wins — an
     *    Unknown outcome is NOT confirmation, so the user's last intent is
     *    preserved rather than reverting to a stale Confirmed effect;
     *  - a Confirmed mark at the same sequence, or ANY mark from a NEWER
     *    sequence, acknowledges/supersedes the intent => null (the confirmed
     *    effect value then drives the projection).
     */
    fun latestIntentProjectedValue(): Boolean? {
        val intent = latestToggleIntent.get() ?: return null
        val marked = state.get()
        return when {
            marked.sequence < intent.sequence -> intent.value
            marked.sequence == intent.sequence && !marked.confirmed -> intent.value
            else -> null
        }
    }

    /**
     * Fold a write outcome into the app-scoped state; Unknown clears confirmation.
     * [BbcWriteOutcome.Skipped] is a true no-op (see [applyOutcome]).
     *
     * Sequence-aware: an outcome whose [sequence] is `<=` the highest sequence
     * already applied is ignored (a stale in-flight commit must not overwrite
     * a newer intent's outcome). The CAS over the combined sequence+value state
     * keeps two concurrent marks from letting an older sequence's value win.
     *
     * R6-02/S2-2: [session] is the I/O session the outcome belongs to. A mark
     * from an OLDER session than the one already recorded is rejected, and the
     * session is stored with the applied mark so later reads/resyncs can tell
     * whether a Confirmed still describes the current instance.
     *
     * @return true iff this outcome was applied; the caller uses that to decide
     *   whether to deliver the result callback.
     */
    fun mark(
        outcome: BbcWriteOutcome,
        sequence: Long,
        session: BbcConsentSessionIdentity? = null,
    ): Boolean = applyOutcome(outcome, sequence, session)

    /**
     * Compatibility overload for legacy callers with no intent sequence. It
     * applies unconditionally and does NOT advance the sequence fence (so
     * [nextSequence] stays meaningful for the global writer), while still
     * folding the value in via the same atomic CAS. It carries NO session of
     * its own, so it PRESERVES the recorded session stamp (R7-01): clearing
     * it would erase the evidence that lets a genuinely newer session's
     * stamped read displace this presentation.
     *
     * @return always true.
     */
    fun mark(outcome: BbcWriteOutcome): Boolean = applyOutcome(outcome, null, null)

    /**
     * Single CAS applier shared by all [mark] overloads: the sequence fence
     * and value still move together in the existing atomic state, and only a
     * CAS winner publishes the UI projection. A stale outcome returns false
     * before publishing, so a late/duplicate failure can never grey out the UI
     * and a late success can never falsely clear it.
     *
     * [BbcWriteOutcome.Skipped] is handled BEFORE this CAS: it means no durable
     * key was touched and no pollution evidence exists, so it must not advance
     * the fence, erase a prior [BbcWriteOutcome.Confirmed] value, or emit an
     * Unknown status (which would show a false "effect unverified" toast). It
     * still reports `true` so the coordinator delivers the caller's callback.
     *
     * @param targetSequence non-null for the sequence-aware overload; `null`
     *   for the legacy overload, which leaves the fence untouched.
     * @param session the I/O session the outcome belongs to (R6-02/S2-2). An
     *   outcome from an older session than the recorded one is rejected: it
     *   can never confirm a newer instance. An applied stamped outcome also
     *   advances the presentation watermark (R7-01); a stamp-less one
     *   preserves the recorded stamp.
     */
    @Synchronized // keep the CAS state and the UI projection in one critical section
    private fun applyOutcome(
        outcome: BbcWriteOutcome,
        targetSequence: Long?,
        session: BbcConsentSessionIdentity?,
    ): Boolean {
        if (outcome is BbcWriteOutcome.Skipped) return true
        val value = when (outcome) {
            is BbcWriteOutcome.Confirmed -> outcome.value
            BbcWriteOutcome.Unknown, BbcWriteOutcome.Skipped -> null
        }
        val status = when (outcome) {
            is BbcWriteOutcome.Confirmed -> BbcEffectStatus.Confirmed(outcome.value)
            BbcWriteOutcome.Unknown, BbcWriteOutcome.Skipped -> BbcEffectStatus.Unknown
        }
        while (true) {
            val cur = state.get()
            // R6-02/S2-2: a late reply from a dead session must never overwrite
            // the mark of a newer one (the sequence fence alone cannot see this
            // when the old intent held a higher number).
            val curSession = cur.session
            if (session != null && curSession != null && session.generation < curSession.generation) {
                return false
            }
            val confirmed = outcome is BbcWriteOutcome.Confirmed
            // R7-01: a stamp-less outcome updates value/fence/status but must
            // never erase the recorded session stamp.
            val nextSession = session ?: cur.session
            val next = if (targetSequence == null) {
                MarkedState(cur.sequence, value, confirmed, nextSession)
            } else {
                if (targetSequence <= cur.sequence) return false
                MarkedState(targetSequence, value, confirmed, nextSession)
            }
            if (state.compareAndSet(cur, next)) {
                _effectStatus.value = status
                session?.let { advancePresentationWatermark(it) }
                return true
            }
        }
    }
}
