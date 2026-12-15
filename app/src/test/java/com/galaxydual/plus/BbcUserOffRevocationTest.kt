// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
//
// PR #96 Phase 2 (P1-1/P1-2): user OFF is an authorization REVOCATION, not just
// an effect write. These tests drive the REAL holder + coordinator + store
// (remoteHookPolicyStore over a split local/daemon fake) so the revocation
// semantics are pinned end-to-end, not at a single seam.
package com.galaxydual.plus

import android.content.SharedPreferences
import com.galaxydual.hook.BbcPreactivationHookReader
import com.galaxydual.hook.PolicySource
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.coroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class BbcUserOffRevocationTest {

    private enum class CommitMode {
        OK, FAIL_AFTER_FLUSH, LANDED_REPLY_LOST, THROW_CE, THROW_RUNTIME
    }

    /**
     * Split optimistic-local / durable-daemon fake. FAIL_AFTER_FLUSH models a
     * commit(false) that already polluted the local mMap; LANDED_REPLY_LOST
     * persists durably but still reports failure; THROW_CE throws inside
     * editor.commit() after the local flush.
     */
    private class FakeSharedPrefs(
        val durable: MutableMap<String, Any>,
    ) : SharedPreferences {
        val local: MutableMap<String, Any> = LinkedHashMap(durable)
        var mode: CommitMode = CommitMode.OK
        /** Pre-editor getLong failure on the epoch key (no commit entered). */
        var throwOnEpochGetLong = false
        val editorCommits = Collections.synchronizedList(mutableListOf<Set<String>>())

        fun freshInstance(): FakeSharedPrefs = FakeSharedPrefs(durable)

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(local)
        override fun getString(key: String?, defValue: String?): String? =
            local[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (local[key] as? Set<*>)?.mapNotNull { it as? String }?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = local[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long {
            if (throwOnEpochGetLong && key == PolicySource.POLICY_KEY_BBC_CONSENT_EPOCH) {
                throw ClassCastException("epoch wrong type")
            }
            return local[key] as? Long ?: defValue
        }
        override fun getFloat(key: String?, defValue: Float): Float = local[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            local[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = local.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any>()
            private fun put(key: String?, value: Any?): SharedPreferences.Editor {
                if (key != null && value != null) pending[key] = value
                return this
            }
            override fun putString(key: String?, value: String?) = put(key, value)
            override fun putStringSet(key: String?, values: MutableSet<String>?) =
                put(key, values?.toSet())
            override fun putInt(key: String?, value: Int) = put(key, value)
            override fun putLong(key: String?, value: Long) = put(key, value)
            override fun putFloat(key: String?, value: Float) = put(key, value)
            override fun putBoolean(key: String?, value: Boolean) = put(key, value)
            override fun remove(key: String?): SharedPreferences.Editor {
                pending.remove(key); return this
            }
            override fun clear(): SharedPreferences.Editor { pending.clear(); return this }
            override fun commit(): Boolean {
                editorCommits.add(pending.keys.toSet())
                local.putAll(pending) // optimistic flush happens either way
                return when (mode) {
                    CommitMode.THROW_CE -> throw CancellationException("interrupted mid-commit")
                    CommitMode.THROW_RUNTIME ->
                        throw RuntimeException("non-CE failure mid-commit")
                    CommitMode.FAIL_AFTER_FLUSH -> false
                    CommitMode.LANDED_REPLY_LOST -> { durable.putAll(pending); false }
                    CommitMode.OK -> { durable.putAll(pending); true }
                }
            }
            override fun apply() { local.putAll(pending); durable.putAll(pending) }
        }
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    private inner class Harness(
        private val scope: TestScope,
        durableInit: Map<String, Any>,
    ) {
        val holder = BbcActivationConsentHolder()
        val durable: MutableMap<String, Any> = LinkedHashMap(durableInit)
        var prefs: FakeSharedPrefs = FakeSharedPrefs(durable)
        var session: BbcConsentSessionIdentity =
            BbcConsentSessionIdentity(1L, Any(), prefs)
        val commitValues = Collections.synchronizedList(mutableListOf<Boolean>())
        var firstCommitGate: CompletableDeferred<Unit>? = null
        private var gatedCommitsDone = false
        /** Extra action run inside the OFF store commit (R7 late-ack model). */
        var onOffCommit: (() -> Unit)? = null

        val coordinator: BbcToggleCoordinator

        init {
            resetRemotePoisonForTests()
            val dispatcher = StandardTestDispatcher(scope.testScheduler)
            val appScope = CoroutineScope(SupervisorJob() + dispatcher)
            scope.coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
            coordinator = BbcToggleCoordinator(
                scope = appScope,
                state = BbcToggleRuntimeState(
                    initialConfirmed = false, sequence = holder.sequence,
                ),
                commit = { ConfirmedStore(it) },
                io = dispatcher,
                consentCommitAt = { generation ->
                    val s = session
                    if (s.generation != generation) {
                        BbcConsentWriteResult(BbcWriteOutcome.Unknown, 0L)
                    } else {
                        val outcome = remoteHookPolicyStore { prefs }
                            .setBbcConsentGrantDetailed()
                        BbcConsentWriteResult(outcome, generation, s)
                    }
                },
                consentRead = { generation ->
                    val s = session
                    if (s.generation != generation) {
                        BbcConsentDurableSnapshot.failClosed().forGeneration(generation)
                    } else {
                        remoteHookPolicyStore { prefs }
                            .readBbcConsentAuthoritative()
                            .forSession(s)
                    }
                },
                effectRead = {
                    BbcEffectReadResult(
                        remoteHookPolicyStore { prefs }.readBbcInjectionEnabledAuthoritative(),
                        session,
                    )
                },
                commitWithSession = { value, _ ->
                    commitValues.add(value)
                    val gate = firstCommitGate
                    if (gate != null && !gatedCommitsDone) {
                        gatedCommitsDone = true
                        gate.await()
                    }
                    if (!value) onOffCommit?.invoke()
                    // Mirror GalaxyApp.performBbcRuntimeCommit: propagate the
                    // detailed attempt's commitEntered with its touched session.
                    val detailed = remoteHookPolicyStore { prefs }
                        .setBbcRuntimeAndEnablePendingCommitEntryDetailed(
                            value, pending = false,
                        )
                    // M4: a non-CE throwable escaping the commit seam AFTER
                    // the detailed call (the store already converted the
                    // editor RuntimeException to Unknown/commitEntered) must
                    // still be caught by the coordinator's Throwable lane.
                    if (prefs.mode == CommitMode.THROW_RUNTIME) {
                        throw RuntimeException("non-CE throw after detailed call")
                    }
                    BbcRuntimeWriteResult(detailed.outcome, session, detailed.commitEntered)
                },
                currentSession = { session },
                consentHolder = holder,
                ordinaryOnAuthorizer = { holder.captureOnAuthorization() },
            )
        }

        private fun ConfirmedStore(value: Boolean): BbcWriteOutcome =
            remoteHookPolicyStore { prefs }
                .setBbcRuntimeAndEnablePendingDetailed(value, pending = false)

        fun bind(gen: Long) {
            holder.onServiceGenerationChanged(gen)
            session = BbcConsentSessionIdentity(gen, Any(), prefs)
        }

        fun rebindFresh(gen: Long) {
            prefs = prefs.freshInstance()
            bind(gen)
        }

        fun resolveNow() {
            coordinator.submitConsentRead()
            scope.testScheduler.advanceUntilIdle()
        }

        /** MainActivity accept() equivalent: dialog intent + pending enable + consent write. */
        fun grantViaDialog() {
            val seq = holder.startConsentIntent()
            holder.notePendingEnable(seq, holder.currentGeneration())
            coordinator.submitConsentWrite(seq, holder.currentGeneration(), onResult = {})
            scope.testScheduler.advanceUntilIdle()
        }

        fun epoch(): Long = durable[PolicySource.POLICY_KEY_BBC_CONSENT_EPOCH] as? Long ?: 0L
        fun grantedEpoch(): Long =
            durable[PolicySource.POLICY_KEY_BBC_CONSENT_GRANTED_EPOCH] as? Long ?: 0L
        fun durableRuntime(): Boolean? =
            durable[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED] as? Boolean
        fun hookOpenOnFresh(): Boolean =
            BbcPreactivationHookReader.effectOpen(true, prefs.freshInstance())
    }

    private fun grantedDurable(): Map<String, Any> = linkedMapOf(
        PolicySource.POLICY_KEY_BBC_PREACTIVATION_OPTIN to true,
        PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED to true,
        PolicySource.POLICY_KEY_INSTALL_CLASSIFICATION to
            PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
        PolicySource.POLICY_KEY_BBC_CONSENT_EPOCH to 0L,
        PolicySource.POLICY_KEY_BBC_CONSENT_GRANTED_EPOCH to 0L,
    )

    private fun TestScope.grantedHarness(): Harness {
        val h = Harness(this, grantedDurable())
        h.bind(1L)
        h.resolveNow()
        assertEquals(BbcActivationConsentState.Granted, h.holder.currentState())
        return h
    }

    @Test
    fun r1_grantedConfirmedOff_nextOnRequiresConsent_regrantRestoresHookOpen() = runTest {
        val h = grantedHarness()
        val main = StandardTestDispatcher(testScheduler)
        val ui1 = BbcConsentTestHarness(h.holder, h.coordinator, main)
        ui1.userToggle(false)
        testScheduler.advanceUntilIdle()

        // OFF landed durably as a revocation and revoked in-memory authorization.
        assertEquals(false, h.durableRuntime())
        assertEquals(1L, h.epoch())
        assertEquals(0L, h.grantedEpoch())
        assertEquals(BbcActivationConsentState.NotGranted, h.holder.currentState())
        assertNull("OFF must clear the authorizing capture", h.holder.captureOnAuthorization())

        // Same holder across a simulated UI rebuild: next ON still demands consent,
        // and no ordinary runtime=true commit happens in the meantime.
        h.commitValues.clear()
        h.prefs.editorCommits.clear()
        ui1.dispose()
        val ui2 = BbcConsentTestHarness(h.holder, h.coordinator, main)
        ui2.seedFromHolder()
        ui2.userToggle(true)
        testScheduler.advanceUntilIdle()
        assertEquals("next ordinary ON after OFF must show the consent dialog",
            1, ui2.dialogsShown.size)
        assertFalse("no runtime=true store commit without a grant",
            h.commitValues.contains(true))
        assertFalse(h.durableRuntime() ?: true)

        ui2.accept()
        testScheduler.advanceUntilIdle()
        assertEquals(BbcActivationConsentState.Granted, h.holder.currentState())
        assertEquals(h.session, h.holder.captureOnAuthorization())
        assertEquals("fresh-instance epoch pair must match after regrant",
            h.epoch(), h.grantedEpoch())
        assertEquals(true, h.durableRuntime())
        assertTrue("hook gate must be open on a fresh instance", h.hookOpenOnFresh())
        ui2.dispose()
    }

    @Test
    fun r2_legacyConfirmedOff_nextOnRequiresConsent_regrantRestoresHookOpen() = runTest {
        val h = Harness(
            this,
            linkedMapOf(
                PolicySource.POLICY_KEY_INSTALL_CLASSIFICATION to
                    PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                PolicySource.POLICY_KEY_BBC_LEGACY_MIGRATED to true,
                PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED to true,
            ),
        )
        h.bind(1L)
        h.holder.markInstallClassificationConfirmed(1L)
        h.resolveNow()
        assertEquals(BbcActivationConsentState.Legacy(true), h.holder.currentState())

        val main = StandardTestDispatcher(testScheduler)
        val ui = BbcConsentTestHarness(h.holder, h.coordinator, main)
        ui.userToggle(false)
        testScheduler.advanceUntilIdle()
        assertEquals(BbcActivationConsentState.NotGranted, h.holder.currentState())
        assertNull(h.holder.captureOnAuthorization())
        assertEquals(1L, h.epoch())
        assertEquals(0L, h.grantedEpoch())

        h.commitValues.clear()
        ui.userToggle(true)
        testScheduler.advanceUntilIdle()
        assertEquals("legacy authorization must NOT survive a confirmed OFF",
            1, ui.dialogsShown.size)
        assertFalse(h.commitValues.contains(true))

        ui.accept()
        testScheduler.advanceUntilIdle()
        assertEquals(BbcActivationConsentState.Granted, h.holder.currentState())
        assertEquals(h.epoch(), h.grantedEpoch())
        assertEquals(true, h.durableRuntime())
        assertTrue(h.hookOpenOnFresh())
        ui.dispose()
    }

    @Test
    fun r3_rapidOffOnStalledConsumer_offLands_noOrdinaryTrueWithoutGrant() = runTest {
        val h = grantedHarness()
        val gate = CompletableDeferred<Unit>()
        h.firstCommitGate = gate
        val outcomes = Collections.synchronizedList(mutableListOf<BbcWriteOutcome>())

        h.coordinator.submit(true) { outcomes.add(it) } // blocker ON, gated in store
        testScheduler.runCurrent()
        assertEquals(listOf(true), h.commitValues)

        h.coordinator.submit(false) { outcomes.add(it) } // user OFF revocation
        h.coordinator.submit(true) { outcomes.add(it) } // ordinary ON right behind it
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        // OFF epoch landed even though a newer ON was queued behind it; the ON
        // produced no runtime=true commit (its captured authorization is gone).
        assertEquals("OFF must land despite the trailing ON",
            listOf(true, false), h.commitValues)
        assertEquals(false, h.durableRuntime())
        assertEquals(1L, h.epoch())
        assertEquals(0L, h.grantedEpoch())
        assertEquals(BbcActivationConsentState.NotGranted, h.holder.currentState())

        // Durable mismatch stays until an explicit grant re-stamps the pair.
        h.grantViaDialog()
        assertEquals(BbcActivationConsentState.Granted, h.holder.currentState())
        assertEquals(true, h.durableRuntime())
        assertEquals(h.epoch(), h.grantedEpoch())
        assertTrue(h.hookOpenOnFresh())
    }

    @Test
    fun r7_lateOffAckAfterNewerConcludedGrant_grantedPreserved() = runTest {
        val h = grantedHarness()
        // Model a grant concluding while the OFF commit is in flight: inside the
        // OFF store commit, a NEWER dialog grant (higher sequence) concludes
        // through the real holder seam first. (The single consumer serializes
        // lanes, so this seam-level interleave is the only way to model the
        // outcome-fold ordering the seq guard protects.)
        h.onOffCommit = {
            val grantSeq = h.holder.nextIntentSequence()
            h.holder.markConsentWriteOutcome(
                BbcWriteOutcome.Confirmed(true), grantSeq, 1L,
                consumerOwnsEnable = true, session = h.session,
            )
        }
        h.coordinator.submit(false) {}
        testScheduler.advanceUntilIdle()

        assertEquals("late OFF ack must not clobber the newer concluded grant",
            BbcActivationConsentState.Granted, h.holder.currentState())
        assertEquals(h.session, h.holder.captureOnAuthorization())
        // The OFF commit itself still landed its epoch bump durably; the pair
        // mismatches until a fresh grant/resync re-stamps it.
        assertEquals(1L, h.epoch())
        assertEquals(0L, h.grantedEpoch())
    }

    @Test
    fun r4_unknownOffCommitFalsePreDaemon_fencesTouched_freshGrantMatches() = runTest {
        val h = grantedHarness()
        h.prefs.mode = CommitMode.FAIL_AFTER_FLUSH
        h.coordinator.submit(false) {}
        testScheduler.advanceUntilIdle()

        assertEquals(BbcActivationConsentState.Unknown, h.holder.currentState())
        assertEquals("fence must attribute the touched session",
            h.session, h.holder.currentFenceSession())
        assertNull(h.holder.captureOnAuthorization())
        assertEquals(-1L, h.holder.pendingRevokeSequence())
        // Local mMap polluted, daemon durable untouched.
        assertEquals(false,
            h.prefs.local[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED])
        assertEquals(0L, h.epoch())
        assertEquals(true, h.durableRuntime())

        // Same-prefs resync (direct and via the coordinator lane) cannot revive.
        h.holder.resolve(
            remoteHookPolicyStore { h.prefs }.readBbcConsentAuthoritative()
                .forSession(h.session),
        )
        assertEquals(BbcActivationConsentState.Unknown, h.holder.currentState())
        h.resolveNow()
        assertEquals(BbcActivationConsentState.Unknown, h.holder.currentState())

        // Same-instance grant lands; a FRESH instance snapshot pair matches.
        h.prefs.mode = CommitMode.OK
        h.grantViaDialog()
        assertEquals(BbcActivationConsentState.Granted, h.holder.currentState())
        h.rebindFresh(2L)
        h.resolveNow()
        assertEquals(BbcActivationConsentState.Granted, h.holder.currentState())
        assertEquals("fresh-instance epoch pair must match", h.epoch(), h.grantedEpoch())
        assertTrue(h.hookOpenOnFresh())
    }

    @Test
    fun r5_unknownOffLandedReplyLost_fenceInstalled_freshResyncNotGranted() = runTest {
        val h = grantedHarness()
        h.prefs.mode = CommitMode.LANDED_REPLY_LOST
        h.coordinator.submit(false) {}
        testScheduler.advanceUntilIdle()

        assertEquals(BbcActivationConsentState.Unknown, h.holder.currentState())
        assertEquals(h.session, h.holder.currentFenceSession())
        // The OFF actually landed durably despite the Unknown reply.
        assertEquals(false, h.durableRuntime())
        assertEquals(1L, h.epoch())
        assertEquals(0L, h.grantedEpoch())

        // Fresh-prefs resync sees the epoch mismatch and stays NotGranted.
        h.rebindFresh(2L)
        h.resolveNow()
        assertEquals(BbcActivationConsentState.NotGranted, h.holder.currentState())
        assertNull(h.holder.captureOnAuthorization())
    }

    @Test
    fun r6_noCommitUnknownOff_noSessionlessFence_admissionStands_thenMatchingReadGrants() =
        runTest {
            val h = grantedHarness()
            val fenceBefore = h.holder.currentFenceSession()
            val commitsBefore = h.prefs.editorCommits.size
            // Pre-editor getLong throw: no commit is entered for the OFF.
            h.prefs.throwOnEpochGetLong = true
            h.coordinator.submit(false) {}
            testScheduler.advanceUntilIdle()

            assertEquals("admission NotGranted must stand (no fence fabricated)",
                BbcActivationConsentState.NotGranted, h.holder.currentState())
            assertEquals(fenceBefore, h.holder.currentFenceSession())
            assertEquals("no editor commit may be entered",
                commitsBefore, h.prefs.editorCommits.size)
            assertEquals(-1L, h.holder.pendingRevokeSequence())
            assertEquals(true, h.durableRuntime())
            assertEquals(0L, h.epoch())

            // A later different-prefs stamped matching read authorizes again.
            h.rebindFresh(2L)
            h.resolveNow()
            assertEquals(BbcActivationConsentState.Granted, h.holder.currentState())
        }

    @Test
    fun r8_ceThrowingCommitSeam_holderUnknownFencedToAttemptedSession() = runTest {
        val h = grantedHarness()
        h.prefs.mode = CommitMode.THROW_CE
        h.coordinator.submit(false) {}
        testScheduler.advanceUntilIdle()

        assertEquals(BbcActivationConsentState.Unknown, h.holder.currentState())
        assertEquals("CE OFF must fence the attempted current session",
            h.session, h.holder.currentFenceSession())
        assertNull(h.holder.captureOnAuthorization())
        assertTrue("the single consumer must survive the CE",
            h.coordinator.isConsumerActive())
        assertEquals(true, h.durableRuntime())
        assertEquals(0L, h.epoch())
    }

    @Test
    fun r9_offAdmissionIsImmediate_holderRevokedBeforeDrain() = runTest {
        val h = grantedHarness()
        // StandardTestDispatcher consumer has not run: submit(false) admission
        // alone must revoke the holder synchronously.
        val seq = h.coordinator.submit(false) {}
        assertTrue(seq > 0L)
        assertEquals(BbcActivationConsentState.NotGranted, h.holder.currentState())
        assertNull(h.holder.captureOnAuthorization())
        assertTrue(h.holder.currentState().requiresConsentFor(true))

        testScheduler.advanceUntilIdle()
        assertEquals(1L, h.epoch())
        assertEquals(false, h.durableRuntime())
    }

    @Test
    fun r10_pendingRevokeSuppressesResolve() = runTest {
        val h = grantedHarness()
        val confirmedBefore = h.holder.confirmedGrantSequence()
        // Admit the OFF WITHOUT draining the consumer: admission alone sets
        // pendingRevokeSequence and revokes the holder synchronously.
        val offSeq = h.coordinator.submit(false) {}
        assertTrue(offSeq > 0L)
        assertEquals(offSeq, h.holder.pendingRevokeSequence())
        // Local durable read is still the pre-OFF truth: opt-in TRUE and a
        // coherent 0/0 epoch pair, so only the pending revoke can suppress.
        assertEquals(true, h.prefs.local[PolicySource.POLICY_KEY_BBC_PREACTIVATION_OPTIN])
        assertEquals(0L, h.epoch())
        assertEquals(0L, h.grantedEpoch())

        // Direct authoritative resolve over the harness prefs (NOT
        // resolveNow(), which would drain the consumer and settle the OFF).
        h.holder.resolve(
            remoteHookPolicyStore { h.prefs }.readBbcConsentAuthoritative()
                .forSession(h.session),
        )

        assertEquals(BbcActivationConsentState.NotGranted, h.holder.currentState())
        assertNull(h.holder.captureOnAuthorization())
        assertEquals(offSeq, h.holder.pendingRevokeSequence())
        assertEquals(confirmedBefore, h.holder.confirmedGrantSequence())

        testScheduler.advanceUntilIdle()
        assertEquals(1L, h.epoch())
        assertEquals(false, h.durableRuntime())
    }

    @Test
    fun r11_parkedConsumerEnable_pendingRevokeVetoesWithoutMint() = runTest {
        val h = grantedHarness()
        val parked = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        h.coordinator.beforeEffectSequenceMintHook = {
            parked.complete(Unit)
            resume.await()
        }
        // Dialog grant whose consumer-owned enable parks before minting.
        val grantSeq = h.holder.startConsentIntent()
        h.holder.notePendingEnable(grantSeq, h.holder.currentGeneration())
        h.coordinator.submitConsentWrite(
            grantSeq, h.holder.currentGeneration(), onResult = {},
        )
        testScheduler.advanceUntilIdle()
        assertTrue("the enable must be parked before its mint", parked.isCompleted)

        // DIRECT coordinator submits: no supersede/abandon bookkeeping, so
        // latestAbandonSequence cannot veto the resumed enable. The trailing
        // ON records latest intent=true, so that veto passes too. Only
        // hasPendingRevokeAfter(reason) can stop the enable.
        val offSeq = h.coordinator.submit(false) {}
        val onSeq = h.coordinator.submit(true) {}
        assertTrue(offSeq > grantSeq)
        assertTrue(onSeq > offSeq)
        val latestBeforeResume = h.coordinator.latestSequence()
        assertEquals(onSeq, latestBeforeResume)

        resume.complete(Unit)
        testScheduler.advanceUntilIdle()
        h.coordinator.beforeEffectSequenceMintHook = null

        assertEquals("the parked enable must never mint",
            latestBeforeResume, h.coordinator.latestSequence())
        assertEquals("only the OFF commit may run", listOf(false), h.commitValues)
        assertEquals(BbcActivationConsentState.NotGranted, h.holder.currentState())
        assertEquals(false, h.durableRuntime())
        assertEquals(1L, h.epoch())
    }

    @Test
    fun r12_throwRuntimeCommitSeam_holderUnknownFencedToAttemptedSession() = runTest {
        val h = grantedHarness()
        h.prefs.mode = CommitMode.THROW_RUNTIME
        h.coordinator.submit(false) {}
        testScheduler.advanceUntilIdle()

        assertEquals(BbcActivationConsentState.Unknown, h.holder.currentState())
        assertEquals("non-CE OFF must fence the attempted current session",
            h.session, h.holder.currentFenceSession())
        assertNull(h.holder.captureOnAuthorization())
        assertEquals(-1L, h.holder.pendingRevokeSequence())
        assertTrue("the single consumer must survive the throwable",
            h.coordinator.isConsumerActive())
        assertEquals(true, h.durableRuntime())
        assertEquals(0L, h.epoch())
        assertEquals(false,
            h.prefs.local[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED])

        // Subsequent work still executes on the same consumer: a fresh grant
        // recovers to Granted on the consent lane, then an ordinary ON drives
        // the toggle lane (the consumer enable alone stays vetoed by the
        // recorded OFF latest-intent, so submit it explicitly).
        h.prefs.mode = CommitMode.OK
        h.grantViaDialog()
        assertEquals(BbcActivationConsentState.Granted, h.holder.currentState())
        h.coordinator.submit(true) {}
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(false, true), h.commitValues)
        assertEquals(true, h.durableRuntime())
    }

    @Test
    fun r13_differentPrefsResyncAfterFailAfterFlush_reauthorizesFromDurableTruth() = runTest {
        val h = grantedHarness()
        h.prefs.mode = CommitMode.FAIL_AFTER_FLUSH
        h.coordinator.submit(false) {}
        testScheduler.advanceUntilIdle()
        assertEquals(BbcActivationConsentState.Unknown, h.holder.currentState())
        assertEquals(h.session, h.holder.currentFenceSession())

        // R11 pin: FAIL_AFTER_FLUSH never landed a durable revocation — the
        // daemon durable pair is still a matching 0/0, opt-in=true and
        // runtime=true; only the polluted local mMap saw the OFF. A
        // different-prefs resync therefore legitimately re-authorizes from
        // durable truth. This is NOT a fence bypass: had the revocation
        // landed durably, the epoch mismatch would stay NotGranted (r5).
        assertEquals(0L, h.epoch())
        assertEquals(0L, h.grantedEpoch())
        assertEquals(true, h.durableRuntime())
        assertEquals(false,
            h.prefs.local[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED])

        h.rebindFresh(2L)
        h.resolveNow()

        assertEquals(BbcActivationConsentState.Granted, h.holder.currentState())
        assertEquals(h.session, h.holder.captureOnAuthorization())
        assertEquals("epoch pair durable unchanged by the resync", 0L, h.epoch())
        assertEquals(0L, h.grantedEpoch())
        assertEquals(true, h.durableRuntime())
        assertTrue(h.hookOpenOnFresh())
    }
}
