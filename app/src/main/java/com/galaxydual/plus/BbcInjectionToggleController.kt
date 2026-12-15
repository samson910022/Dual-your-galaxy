// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
//
// PR #74 round 2 / N05 + round 3 / D05 + round 5 / F03 + D04: BBC 開關連點併發收斂 / 失敗誠實 / 重建同步.
//
// EN: rapid CheckBox taps used to launch one IO coroutine per tap, and round-2's
// single per-controller actor still died on every dialog rebuild. D05 promotes
// the serializer to the app-scoped [BbcToggleCoordinator]: the sequence is
// assigned at user-intent time from the shared state, and the single global
// consumer serializes commits across controller lifetimes. This controller now
// only owns UI state (lastGood / persistedValue / a local generation fence) and
// detaches its callbacks on dispose; it never cancels an in-flight write.
// D04: a failed commit is UNKNOWN, not a rollback. Neither the local mMap nor
// persistedValue is an authority after commit(false)/throw, so the CheckBox is
// left at the user's last intent and onUnknown() marks the effect unverified.
// F03: a rebuilt dialog that issued NO tap of its own syncs its stale CheckBox when
// an app-scoped Confirmed(value) lands; Unknown/Provisional never sync (D04) and a
// dialog WITH its own tap never syncs from an inherited Confirmed (D05).
// This is NOT a Samsung cold-start deletion guard (issue #75).
//
// 中文：連點曾經每次點擊都起一條 IO coroutine；round-2 的單一 actor 又會在對話框
// 重建時被銷毀。D05 把序列化器提升為 app 層級的 BbcToggleCoordinator：序號在使用者
// 意圖產生時由共享 state 指派，全域唯一 consumer 負責跨 controller 生命週期的寫入
// 順序。本控制器只保留 UI 狀態（lastGood / persistedValue / 本地 generation 柵欄），dispose
// 只切斷 UI 回呼，不再取消進行中的提交。D04：提交失敗即 UNKNOWN，不得謊稱回滾；
// 本地 mMap 與 persistedValue 都不可作為失敗後的權威，CheckBox 保持使用者最後意圖，
// 由 onUnknown() 標示未驗證。F03：重建且本身沒有點擊的對話框收到 app 層級 Confirmed(value)
// 時，會把過期 CheckBox 同步到該值；Unknown／Provisional 不同步（D04），已有自己點擊的
// 對話框也不會被繼承的 Confirmed 覆蓋（D05）。此開關不是 Samsung 冷啟動刪除防護（issue #75）。
//
// Framework-free on purpose (no Android imports): only kotlinx.coroutines,
// which the app already ships. Dispatchers are constructor seams so JVM tests
// can drive everything without Robolectric.
package com.galaxydual.plus

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

internal class BbcInjectionToggleController(
    /** Process-wide serializer; NOT owned here — survives dialog/Activity rebuilds. */
    private val coordinator: BbcToggleCoordinator,
    /** Initial persisted value, also the first "last known good". */
    initialValue: Boolean,
    /** Result handlers (checkbox restore / toast) always run here; Main.immediate in prod. */
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    /** Put the CheckBox back to the last confirmed value (Activity guards re-entry). */
    private val onRestored: (Boolean) -> Unit,
    /** Best-effort UI toast on an Unknown commit; never on cancellation. */
    private val onFailed: (() -> Unit)? = null,
    /** D04: mark the CheckBox/row UNKNOWN; the effect cannot be verified here. */
    private val onUnknown: (() -> Unit)? = null,
    /**
     * E04: app-level effect status (StateFlow replay). Separate from the
     * per-intent onUnknown/onFailed toast path: this only drives row styling.
     * Defaults to null so existing call sites stay source-compatible.
     */
    private val onEffectStatus: ((BbcEffectStatus) -> Unit)? = null,
    /**
     * PR3: fired only for a non-stale per-intent Confirmed(false) from
     * [onToggle] — the durable revocation (runtime OFF + consent-epoch
     * increment) has landed. Unknown/Skipped never reach it, and neither do
     * the effect-status/resync paths (they never go through onToggle).
     * Defaults to null so existing call sites stay source-compatible.
     */
    private val onRevokedConfirmed: (() -> Unit)? = null,
) {
    // lastGood = last value the store confirmed for a NON-stale intent (or the
    // initial read); a failed commit must never advance it. persistedValue is now
    // ONLY bookkeeping of the ACTUAL disk truth after ANY successful commit,
    // including stale ones — a stale commit still landed in storage even though
    // its UI result is dropped.
    // NOTE (D04): persistedValue is NEVER used after a failed commit. commit()
    // returning false or throwing may have optimistically polluted the local
    // RemotePreferences mMap, so neither that mMap nor this bookkeeping value is
    // an authority for a rollback. Unknown is reported via onUnknown() instead.
    // This is NOT a Samsung cold-start deletion guard (issue #75).
    // @Volatile keeps fence reads honest across threads (results are applied
    // on Main). The increments are serialized by the @Synchronized onToggle /
    // restoreConsentUi pair below (same monitor), so concurrent tap/restore
    // callers cannot lose an increment or invert token-vs-submit order
    // (PR2 / F-3). Collector/dispose field access is NOT under that monitor:
    // its safety still rests on production Main confinement (collector on
    // Main.immediate, dispose from the Main lifecycle).
    @Volatile
    private var lastGood: Boolean = initialValue

    // F03: the value the CheckBox is currently showing (seeded from the read at
    // dialog open, updated to the tapped value in onToggle, and updated when an
    // inherited Confirmed syncs a rebuilt dialog). Used only to avoid a
    // redundant onRestored when the box already shows the confirmed value.
    @Volatile
    private var lastUiValue: Boolean = initialValue

    @Volatile
    private var persistedValue: Boolean = initialValue

    // Local, per-UI generation (observability only). The GLOBAL ordering fence
    // is the sequence from the app-scoped BbcToggleRuntimeState.
    @Volatile
    private var generation: Long = 0L

    @Volatile
    private var lastSubmittedSequence: Long = 0L

    @Volatile
    private var alive: Boolean = true

    // PR #90 Phase C: while the pre-activation consent dialog is pending, an
    // app-scoped Confirmed from an older/inherited runtime write must NEVER
    // repaint the CheckBox into a state the user has not settled. Set/cleared
    // atomically with the dialog lifecycle by MainActivity.
    @Volatile
    private var consentPending: Boolean = false

    // UI delivery job is local: it is cancelled on dispose so a queued callback
    // cannot touch a dead View. It is a CHILD of the coordinator's app scope,
    // so cancelling it never affects the shared write consumer.
    private val parentJob: Job? = coordinator.scope.coroutineContext[Job]
    private val uiJob = SupervisorJob(parent = parentJob)
    private val uiScope = CoroutineScope(coordinator.scope.coroutineContext + uiJob + main)

    init {
        // E04: exactly ONE app-level collector per controller. StateFlow replays
        // the latest applied mark on subscribe (so a rebuilt dialog learns the
        // outcome of an earlier commit), then forwards every later mark — even
        // one produced by a commit this controller never submitted. No "pending"
        // value is ever emitted from submit()/onToggle(), so D05 ordering is
        // untouched. dispose() cancels uiJob; the alive guard drops any racing
        // emission so a dead View is never touched.
        uiScope.launch {
            coordinator.state.effectStatus.collect { status ->
                if (alive) {
                    // App-level styling still sees EVERY status (Confirmed
                    // clears the Unknown styling). The F03 sync below is additive.
                    onEffectStatus?.invoke(status)
                    // F03: a rebuilt dialog whose CheckBox was seeded from a stale
                    // pre-commit read must correct it when an app-scoped Confirmed
                    // arrives. lastSubmittedSequence == 0 means THIS dialog issued
                    // no tap, so the Confirmed belongs to an inherited/foreign
                    // commit — syncing is the only way to fix the stale box.
                    // If this dialog DID tap (seq > 0), its box already shows the
                    // user's latest intent and the global writer guarantees that
                    // intent lands last: an older inherited Confirmed is stale and
                    // must never overwrite it (D05 last-intent-wins).
                    // D04: Unknown/Provisional never touch lastUiValue/lastGood and
                    // never call onRestored — the box stays at the user's intent.
                    // Confirmed means "persisted preference acknowledged", NEVER
                    // "hook applied" (the cold-start caveat is unchanged).
                    if (status is BbcEffectStatus.Confirmed &&
                        !consentPending &&
                        lastSubmittedSequence == 0L &&
                        status.value != lastUiValue
                    ) {
                        lastUiValue = status.value
                        lastGood = status.value
                        onRestored(status.value)
                    }
                }
            }
        }
    }

    /**
     * Called from the CheckBox listener; order of calls is the user-intent order.
     * @Synchronized (same monitor as restoreConsentUi): generation++ and the
     * atomic submit form one critical section, so concurrent callers can
     * neither lose an increment (two intents sharing one fence token) nor
     * invert token order against submit order (PR2 / F-3).
     * Coordinator callbacks must not re-enter onToggle (production wiring
     * never does; the JVM monitor is reentrant, so re-entry would nest rather
     * than deadlock).
     */
    @Synchronized
    fun onToggle(checked: Boolean) {
        if (!alive) return
        generation++
        // F03: the CheckBox now shows the user's latest intent; the inherited
        // Confirmed sync below must not overwrite it once a tap exists.
        lastUiValue = checked
        // The coordinator now allocates the app-scoped sequence AND enqueues in
        // ONE critical section, so no other caller can slip a higher sequence
        // into the CONFLATED slot in between (that would let a stale lower
        // sequence overwrite the newest intent on disk, #81 follow-up B).
        // The per-intent fence is the generation captured BEFORE enqueue:
        // generation++ already ran at the top of this method. Under the
        // Unconfined test seam the consumer can invoke onResult INLINE inside
        // submit(), so a token published only AFTER submit() returns would
        // mistake this very intent for a stale one and drop its result.
        val myIntent = generation
        val seq = coordinator.submit(checked) { outcome ->
            outcomeObserverForTests?.invoke(outcome)
            // Coordinator consumer thread: bookkeeping advances on EVERY
            // successful commit, BEFORE the fence below — a stale commit really
            // did write to storage. D04: this value is NEVER consulted for a
            // failed commit (the local mMap may be polluted).
            if (outcome is BbcWriteOutcome.Confirmed) persistedValue = outcome.value
            uiScope.launch {
                if (!alive) return@launch
                // Per-controller fence: a result superseded by a newer tap on
                // this UI must not move the CheckBox or fire a toast.
                if (myIntent != generation) return@launch
                when (outcome) {
                    is BbcWriteOutcome.Confirmed -> {
                        lastGood = outcome.value
                        // PR3: only a non-stale (post-fence) Confirmed(false)
                        // from THIS intent means the user's OFF — including
                        // its consent-epoch increment — is durably saved.
                        if (!outcome.value) onRevokedConfirmed?.invoke()
                    }
                    BbcWriteOutcome.Unknown -> {
                        // D04: do NOT call onRestored(persistedValue) and do NOT
                        // claim a rollback. The CheckBox stays at the user's last
                        // intent; the holder/UI marks it as UNKNOWN instead.
                        // DOC-F09: ONE handler per Unknown. onUnknown owns the
                        // richer message; onFailed is only the legacy fallback
                        // for callers that never supplied onUnknown.
                        if (onUnknown != null) onUnknown.invoke() else onFailed?.invoke()
                    }
                    // A superseded effect write never entered a commit: no
                    // rollback, no Unknown styling, no toast. The newer intent
                    // already owns the CheckBox. (Consent writes use this
                    // outcome too; they do not reach this effect callback.)
                    BbcWriteOutcome.Skipped -> Unit
                }
            }
        }
        // F03/telemetry only — the result fence above uses myIntent/generation,
        // which is already published before submit() can deliver a result.
        // A rejected atomic submit returns REJECTED_SEQUENCE (-1): keep the
        // previous token so `lastSubmittedSequence == 0L` still means "this
        // dialog issued no tap" and inherited-Confirmed sync is not disabled
        // forever by a dead-consumer rejection.
        if (seq > 0L) lastSubmittedSequence = seq
    }

    /**
     * PR #90 Phase C: gate the inherited-Confirmed CheckBox sync while a
     * consent dialog is pending. The app-level styling still sees every status;
     * only the automatic value rewrite is suppressed. No write is involved.
     */
    internal fun setConsentPending(pending: Boolean) {
        consentPending = pending
    }

    /**
     * PR #90 Phase C: restore the confirmable pre-dialog CheckBox state after
     * cancel/back/outside/show-failure with ZERO writes. Generation advances
     * atomically with lastUiValue so a racing inherited sync cannot restore the
     * superseded value. [lastGood] is deliberately NOT touched: restoring a
     * value is a UI action, never a new confirmation or an "effect OFF" claim.
     */
    @Synchronized
    internal fun restoreConsentUi(value: Boolean) {
        if (!alive) return
        generation++
        lastUiValue = value
    }

    /**
     * Detach UI callbacks only (Activity.onDestroy / dialog rebuild).
     * The shared coordinator consumer and any in-flight commit are untouched.
     */
    fun dispose() {
        alive = false
        uiJob.cancel()
    }

    // --- JVM-test seams (internal, same module) -------------------------------
    internal fun currentLastGood(): Boolean = lastGood

    internal fun currentGeneration(): Long = generation

    internal fun isAlive(): Boolean = alive

    /**
     * TEST-ONLY observer of every per-intent outcome, invoked BEFORE the UI
     * fence/queue. Lets a JVM test assert exactly-once delivery (e.g. one
     * Confirmed(false) for a queued OFF) without depending on dispatcher timing.
     */
    @Volatile
    internal var outcomeObserverForTests: ((BbcWriteOutcome) -> Unit)? = null
}
