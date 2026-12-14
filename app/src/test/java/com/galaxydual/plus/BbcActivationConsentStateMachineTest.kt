// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
//
// PR #90 Phase C (C1-C6): executable state-machine tests for the app-scoped BBC
// activation/consent model. All order/IO is driven by TestScheduler gates or
// real-thread latches — no sleeps, no Robolectric, no source-substring pins.
package com.galaxydual.plus

import com.galaxydual.hook.PolicySource
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BbcActivationConsentStateMachineTest {

    /** Boolean-ish helper: true/false/null map to TRUE/ABSENT/UNAVAILABLE. */
    private fun read(
        generation: Long,
        optIn: Boolean?,
        classification: String? = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
        runtime: Boolean? = false,
        migrated: Boolean? = null,
        coherent: Boolean = true,
        enablePending: Boolean? = null,
        consentEpoch: Long = 0L,
        grantedConsentEpoch: Long = 0L,
    ) = bbcConsentAuthoritativeReadLegacyBoolean(
        generation, optIn, classification, migrated, runtime, coherent,
    ).copy(
        enablePending = enablePending,
        consentEpoch = consentEpoch,
        grantedConsentEpoch = grantedConsentEpoch,
    )

    /** Explicit enum helper for the ABSENT-vs-FALSE-vs-UNAVAILABLE parity cases. */
    private fun read(
        generation: Long,
        optIn: BbcOptInValue,
        classification: String? = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
        runtime: Boolean? = false,
        migrated: Boolean? = null,
        coherent: Boolean = true,
        enablePending: Boolean? = null,
        consentEpoch: Long = 0L,
        grantedConsentEpoch: Long = 0L,
    ) = BbcConsentAuthoritativeRead(
        generation, optIn, classification, migrated, runtime, coherent, enablePending,
        consentEpoch = consentEpoch,
        grantedConsentEpoch = grantedConsentEpoch,
    )

    /**
     * R6-02: explicit four-state runtime read. The Boolean helpers above cannot
     * express ABSENT/UNAVAILABLE, which the resync veto must distinguish.
     */
    private fun runtimeRead(
        generation: Long,
        runtime: BbcRuntimePrefValue,
        optIn: BbcOptInValue = BbcOptInValue.TRUE,
        enablePending: Boolean? = true,
        session: BbcConsentSessionIdentity? = null,
    ) = BbcConsentAuthoritativeRead(
        serviceGeneration = generation,
        optIn = optIn,
        classification = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
        migrated = null,
        legacyRuntimeEnabled = when (runtime) {
            BbcRuntimePrefValue.TRUE -> true
            BbcRuntimePrefValue.FALSE -> false
            else -> null
        },
        coherent = runtime != BbcRuntimePrefValue.UNAVAILABLE,
        enablePending = enablePending,
        runtime = runtime,
        session = session,
    )

    /** Shared app-scoped coordinator on one TestScheduler, as in BbcToggleConcurrencyTest. */
    private fun TestScope.newCoordinator(
        holder: BbcActivationConsentHolder,
        consentCommit: suspend () -> BbcWriteOutcome,
        io: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
        effectCommits: MutableList<Boolean>? = null,
    ): BbcToggleCoordinator {
        val appScope = CoroutineScope(SupervisorJob() + io)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        return BbcToggleCoordinator(
            scope = appScope,
            state = BbcToggleRuntimeState(initialConfirmed = false, sequence = holder.sequence),
            commit = { value -> effectCommits?.add(value); BbcWriteOutcome.Confirmed(value) },
            io = io,
            consentCommit = consentCommit,
            consentRead = { generation -> read(generation, false) },
            consentHolder = holder,
        )
    }

    private fun TestScope.harness(holder: BbcActivationConsentHolder, coordinator: BbcToggleCoordinator) =
        BbcConsentTestHarness(holder, coordinator, StandardTestDispatcher(testScheduler))

    /**
     * R7-02: the holder stamp authorizing an ordinary ON. Granted/Legacy from
     * a stamped read (or a granting session-stamped consent write) captures
     * that session; a same-session Unknown fence, a generation change, or
     * leaving Granted/Legacy invalidates it; NotGranted/Initializing capture
     * null and unstamped authorization fails closed.
     */
    @Test
    fun captureOnAuthorization_stampsGrantedAndLegacy_fenceAndGenerationInvalidate() {
        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val other = BbcConsentSessionIdentity(1L, Any(), Any())

        // Initializing / NotGranted: nothing to capture.
        val idle = BbcActivationConsentHolder()
        idle.onServiceGenerationChanged(1L)
        assertNull(idle.captureOnAuthorization())
        assertFalse(idle.isOnAuthorizationStillValid(s1))
        assertFalse(idle.isOnAuthorizationStillValid(null))
        idle.resolve(
            BbcConsentAuthoritativeRead(
                serviceGeneration = 1L,
                optIn = BbcOptInValue.FALSE,
                classification = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
                migrated = null,
                legacyRuntimeEnabled = false,
                session = s1,
            ),
        )
        assertEquals(BbcActivationConsentState.NotGranted, idle.currentState())
        assertNull(idle.captureOnAuthorization())
        assertFalse(idle.isOnAuthorizationStillValid(s1))

        // Granted from a stamped read captures exactly that session.
        val granted = BbcActivationConsentHolder()
        granted.onServiceGenerationChanged(1L)
        granted.resolve(
            BbcConsentAuthoritativeRead(
                serviceGeneration = 1L,
                optIn = BbcOptInValue.TRUE,
                classification = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
                migrated = null,
                legacyRuntimeEnabled = false,
                session = s1,
            ),
        )
        assertEquals(BbcActivationConsentState.Granted, granted.currentState())
        assertSame(s1, granted.captureOnAuthorization())
        assertTrue(granted.isOnAuthorizationStillValid(s1))
        assertFalse("a different session is not the authorizer", granted.isOnAuthorizationStillValid(other))
        assertFalse(granted.isOnAuthorizationStillValid(null))

        // A same-session Unknown fence invalidates the token even though the
        // session identity itself is unchanged (session equality is not valid).
        val fenceSeq = granted.nextIntentSequence()
        assertTrue(
            granted.markConsentWriteOutcome(
                BbcWriteOutcome.Unknown, fenceSeq, 1L, session = s1,
            ),
        )
        assertEquals(BbcActivationConsentState.Unknown, granted.currentState())
        assertNull(granted.captureOnAuthorization())
        assertFalse(
            "same-session fence must invalidate a captured token",
            granted.isOnAuthorizationStillValid(s1),
        )

        // Leaving Granted clears the stamp.
        val leaving = BbcActivationConsentHolder()
        leaving.onServiceGenerationChanged(1L)
        leaving.resolve(
            BbcConsentAuthoritativeRead(
                serviceGeneration = 1L, optIn = BbcOptInValue.TRUE,
                classification = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
                migrated = null, legacyRuntimeEnabled = false, session = s1,
            ),
        )
        assertSame(s1, leaving.captureOnAuthorization())
        leaving.resolve(
            BbcConsentAuthoritativeRead(
                serviceGeneration = 1L, optIn = BbcOptInValue.FALSE,
                classification = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
                migrated = null, legacyRuntimeEnabled = false, session = s1,
            ),
        )
        assertEquals(BbcActivationConsentState.NotGranted, leaving.currentState())
        assertNull(leaving.captureOnAuthorization())
        assertFalse(leaving.isOnAuthorizationStillValid(s1))

        // A generation change clears the stamp (and drops to Initializing).
        val rebound = BbcActivationConsentHolder()
        rebound.onServiceGenerationChanged(1L)
        rebound.resolve(
            BbcConsentAuthoritativeRead(
                serviceGeneration = 1L, optIn = BbcOptInValue.TRUE,
                classification = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
                migrated = null, legacyRuntimeEnabled = false, session = s1,
            ),
        )
        assertSame(s1, rebound.captureOnAuthorization())
        rebound.onServiceGenerationChanged(2L)
        assertEquals(BbcActivationConsentState.Initializing, rebound.currentState())
        assertNull(rebound.captureOnAuthorization())
        assertFalse(rebound.isOnAuthorizationStillValid(s1))

        // Legacy from a stamped, classification-confirmed read captures it.
        val legacy = BbcActivationConsentHolder()
        legacy.onServiceGenerationChanged(1L)
        legacy.markInstallClassificationConfirmed(1L)
        legacy.resolve(
            BbcConsentAuthoritativeRead(
                serviceGeneration = 1L, optIn = BbcOptInValue.ABSENT,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = true, legacyRuntimeEnabled = false, session = s1,
            ),
        )
        assertEquals(BbcActivationConsentState.Legacy(false), legacy.currentState())
        assertSame(s1, legacy.captureOnAuthorization())
        assertTrue(legacy.isOnAuthorizationStillValid(s1))
        assertFalse(legacy.isOnAuthorizationStillValid(other))

        // R7-02 round 2 audit: an unstamped legacy resolve that remains in
        // the same authorized state must PRESERVE the existing stamp, not
        // rewrite it to null.
        legacy.resolve(
            BbcConsentAuthoritativeRead(
                serviceGeneration = 1L, optIn = BbcOptInValue.ABSENT,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = true, legacyRuntimeEnabled = false, session = null,
            ),
        )
        assertEquals(BbcActivationConsentState.Legacy(false), legacy.currentState())
        assertSame(s1, legacy.captureOnAuthorization())
        assertTrue(legacy.isOnAuthorizationStillValid(s1))

        // Granted from a session-stamped consent write captures that session.
        val written = BbcActivationConsentHolder()
        written.onServiceGenerationChanged(1L)
        val writeSeq = written.nextIntentSequence()
        assertTrue(
            written.markConsentWriteOutcome(
                BbcWriteOutcome.Confirmed(true), writeSeq, 1L, session = s1,
            ),
        )
        assertEquals(BbcActivationConsentState.Granted, written.currentState())
        assertSame(s1, written.captureOnAuthorization())
        assertTrue(written.isOnAuthorizationStillValid(s1))

        // An unstamped grant fails closed: no token can be captured.
        val unstamped = BbcActivationConsentHolder()
        unstamped.onServiceGenerationChanged(1L)
        val unstampedSeq = unstamped.nextIntentSequence()
        assertTrue(
            unstamped.markConsentWriteOutcome(
                BbcWriteOutcome.Confirmed(true), unstampedSeq, 1L, session = null,
            ),
        )
        assertEquals(BbcActivationConsentState.Granted, unstamped.currentState())
        assertNull(unstamped.captureOnAuthorization())
        assertFalse(unstamped.isOnAuthorizationStillValid(s1))

        // R7-02 round 2 (Major): a later STAMPED coherent TRUE resolve in the
        // SAME generation must stamp the previously unstamped-origin Granted.
        // Granted is a singleton, so next===cur.state would otherwise return
        // early and leave authorizedSession null for the whole generation,
        // blocking every ordinary ON as Unknown.
        unstamped.resolve(
            BbcConsentAuthoritativeRead(
                serviceGeneration = 1L, optIn = BbcOptInValue.TRUE,
                classification = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
                migrated = null, legacyRuntimeEnabled = false, session = s1,
            ),
        )
        assertEquals(BbcActivationConsentState.Granted, unstamped.currentState())
        assertSame(s1, unstamped.captureOnAuthorization())
        assertTrue(unstamped.isOnAuthorizationStillValid(s1))
    }

    @Test
    fun freshInit_isNotGrantedUnchecked_andFirstOnGoesStraightToDialog() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false)) // fresh classification, no opt-in
        assertEquals(BbcActivationConsentState.NotGranted, holder.currentState())
        val ui = holder.currentState().toggleUi()
        assertEquals(false, ui.checked)
        assertFalse("fresh install must not be styled neutral forever", ui.neutral)
        assertTrue(holder.currentState().requiresConsentFor(true))
        assertFalse(holder.currentState().requiresConsentFor(false))

        val h = harness(holder, newCoordinator(holder, { BbcWriteOutcome.Unknown }))
        assertEquals("fresh checkbox must be unchecked", false, h.lastSettledChecked)
        h.userToggle(true)
        assertEquals("first ON must show exactly one consent dialog", 1, h.dialogsShown.size)
        assertEquals("no effect toggle before consent", 0, h.toggleCalls.size)
        h.dispose()
    }

    @Test
    fun acceptConfirmed_grantsAndAppliesEffectExactlyOnce() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val commits = mutableListOf<Boolean>()
        val coordinator = newCoordinator(holder, { BbcWriteOutcome.Confirmed(true) }, effectCommits = commits)
        val h = harness(holder, coordinator)

        h.userToggle(true)
        h.accept()
        testScheduler.advanceUntilIdle()

        assertEquals(BbcActivationConsentState.Granted, holder.currentState())
        assertEquals(listOf(true), h.toggleCalls)
        assertEquals("consent grant must trigger exactly one effect intent", listOf(true), commits)
        assertEquals(1, h.dialogsShown.size)
        h.dispose()
    }

    @Test
    fun acceptUnknown_installsFence_rendersNeutral_andNeverToggles() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val commits = mutableListOf<Boolean>()
        val h = harness(
            holder,
            newCoordinator(holder, { BbcWriteOutcome.Unknown }, effectCommits = commits),
        )

        h.userToggle(true)
        val seq = h.dialogsShown.single()
        h.accept(seq)
        testScheduler.advanceUntilIdle()

        assertEquals(BbcActivationConsentState.Unknown, holder.currentState())
        assertTrue(holder.currentState().toggleUi().neutral)
        assertNull("neutral state must never fabricate a checked value", holder.currentState().toggleUi().checked)
        assertEquals(0, h.toggleCalls.size)
        assertEquals(0, commits.size)
        assertEquals(listOf(seq), h.failureToasts)

        // A repeat of the SAME failed intent must not double-toast.
        h.accept(seq)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(seq), h.failureToasts)
        h.dispose()
    }

    @Test
    fun cancel_restoresPriorStateWithZeroWrites_andReopenStillAsks() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        var consentWrites = 0
        val commits = mutableListOf<Boolean>()
        val h = harness(
            holder,
            newCoordinator(holder, { consentWrites++; BbcWriteOutcome.Confirmed(true) }, effectCommits = commits),
        )

        h.userToggle(true)
        h.cancel()
        assertEquals("cancel must restore the confirmable pre-dialog OFF", false, h.lastSettledChecked)
        assertEquals(false, h.controller.currentLastGood())
        assertEquals(0, consentWrites)
        assertEquals(0, commits.size)
        assertEquals(0, h.toggleCalls.size)
        assertEquals(BbcActivationConsentState.NotGranted, holder.currentState())

        // Activity/controller-like rebuild sharing the app-scoped holder.
        h.dispose()
        val h2 = harness(holder, newCoordinator(holder, { BbcWriteOutcome.Confirmed(true) }))
        h2.seedFromHolder()
        assertEquals(false, h2.lastSettledChecked)
        h2.userToggle(true)
        assertEquals("reopen must still require consent", 1, h2.dialogsShown.size)
        h2.dispose()
    }

    @Test
    fun legacyInit_usesRuntimeValue_offRevokes_nextOnAsks() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.markInstallClassificationConfirmed(1L)
        holder.resolve(
            read(
                1L, optIn = false,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = true, // the Hook-equivalent durable marker is required
                runtime = true,
            ),
        )
        assertEquals(BbcActivationConsentState.Legacy(true), holder.currentState())
        assertEquals(true, holder.currentState().toggleUi().checked)
        assertFalse(holder.currentState().requiresConsentFor(true))

        val h = harness(holder, newCoordinator(holder, { BbcWriteOutcome.Confirmed(true) }))
        assertEquals(true, h.lastSettledChecked)
        h.userToggle(false)
        testScheduler.advanceUntilIdle()
        // P1-1 pin update: a legacy OFF is now an authorization REVOCATION
        // (admission immediately, confirmed at drain), so the next ON must
        // ask consent exactly like a granted install's OFF — the pre-P1-1
        // "legacy OFF then ON never asks" expectation no longer holds.
        // Settled-legacy OFF coverage: BbcUserOffRevocationTest.r2.
        h.userToggle(true)
        assertEquals("a legacy OFF revokes authorization; the next ON must ask",
            1, h.dialogsShown.size)
        assertEquals(listOf(false), h.toggleCalls)
        h.dispose()
    }

    @Test
    fun preUpgradeWithoutDurableMarker_neverAuthorizesLegacy() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(
            read(
                1L, optIn = false,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = null, // marker absent/unreadable: same rule as the Hook gate
                runtime = true,
            ),
        )
        assertEquals(BbcActivationConsentState.Initializing, holder.currentState())
        assertTrue(holder.currentState().requiresConsentFor(true))
        holder.resolve(
            read(
                1L, optIn = false,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = false,
                runtime = true,
            ),
        )
        assertEquals(BbcActivationConsentState.Initializing, holder.currentState())

        // SEC-F2: the reserved MIGRATED value needs the durable marker too
        // (same rule as the Hook gate), even once the App has confirmed the
        // classification for this generation.
        holder.markInstallClassificationConfirmed(1L)
        holder.resolve(
            read(
                1L, optIn = false,
                classification = PolicySource.INSTALL_CLASSIFICATION_MIGRATED,
                migrated = null,
                runtime = true,
            ),
        )
        assertEquals(BbcActivationConsentState.Initializing, holder.currentState())
        holder.resolve(
            read(
                1L, optIn = false,
                classification = PolicySource.INSTALL_CLASSIFICATION_MIGRATED,
                migrated = true,
                runtime = true,
            ),
        )
        assertEquals(BbcActivationConsentState.Legacy(true), holder.currentState())
        assertFalse(holder.currentState().requiresConsentFor(true))
    }

    @Test
    fun failedCommitOnCurrentGeneration_advancesExistingUnknownFence() {
        val h = BbcActivationConsentHolder()
        h.onServiceGenerationChanged(1)
        h.markConsentWriteOutcome(BbcWriteOutcome.Unknown, 1, 1) // fence@1
        assertEquals(BbcActivationConsentState.Unknown, h.currentState())
        h.onServiceGenerationChanged(2) // Unknown preserved, fence@1
        h.markConsentWriteOutcome(BbcWriteOutcome.Unknown, 2, 2) // failed commit on CURRENT gen
        h.resolve(read(2, true, null, migrated = true)) // polluted read must not clear it
        assertEquals(
            "a same-generation read must never clear a fence raised on that generation",
            BbcActivationConsentState.Unknown,
            h.currentState(),
        )

        // Only a Confirmed commit on gen 2 clears that fence.
        assertTrue(h.markConsentWriteOutcome(BbcWriteOutcome.Confirmed(true), 3, 2))
        assertEquals(BbcActivationConsentState.Granted, h.currentState())

        // The other clearing path: a NEWER-generation authoritative read.
        val g = BbcActivationConsentHolder()
        g.onServiceGenerationChanged(1)
        g.markConsentWriteOutcome(BbcWriteOutcome.Unknown, 1, 1)
        g.onServiceGenerationChanged(2)
        g.markConsentWriteOutcome(BbcWriteOutcome.Unknown, 2, 2)
        g.resolve(read(2, true))
        assertEquals(BbcActivationConsentState.Unknown, g.currentState())
        g.onServiceGenerationChanged(3)
        g.resolve(read(3, true))
        assertEquals(BbcActivationConsentState.Granted, g.currentState())
    }

    @Test
    fun lateBindClassificationFailure_doesNotDowngradeGrantedOrLegacy() {
        val granted = BbcActivationConsentHolder()
        granted.onServiceGenerationChanged(1L)
        granted.resolve(read(1L, optIn = true))
        assertEquals(BbcActivationConsentState.Granted, granted.currentState())
        granted.markInstallClassificationFailed(1L)
        assertEquals("a late bind-time failure must not undo a confirmed grant",
            BbcActivationConsentState.Granted, granted.currentState())

        val legacy = BbcActivationConsentHolder()
        legacy.onServiceGenerationChanged(2L)
        legacy.markInstallClassificationConfirmed(2L)
        legacy.resolve(
            read(
                2L, optIn = false,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = true,
                runtime = true,
            ),
        )
        assertEquals(BbcActivationConsentState.Legacy(true), legacy.currentState())
        legacy.markInstallClassificationFailed(2L)
        assertEquals("a late bind-time failure must not undo a durable Legacy resync",
            BbcActivationConsentState.Legacy(true), legacy.currentState())
        assertFalse(legacy.currentState().requiresConsentFor(true))
    }

    @Test
    fun unknownState_reAsksConsentOnNextOn() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val h = harness(holder, newCoordinator(holder, { BbcWriteOutcome.Unknown }))

        h.userToggle(true)
        h.accept()
        testScheduler.advanceUntilIdle()
        assertEquals(BbcActivationConsentState.Unknown, holder.currentState())

        h.userToggle(true)
        assertEquals("Unknown must re-ask consent", 2, h.dialogsShown.size)
        h.dispose()
    }

    @Test
    fun inheritedConfirmedWhileConsentDialogPending_mustNotOverwriteCheckbox() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = holder.sequence)
        val appScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime, commit = { BbcWriteOutcome.Confirmed(it) },
            io = StandardTestDispatcher(testScheduler), consentCommit = { BbcWriteOutcome.Unknown },
            consentHolder = holder,
        )
        val h = BbcConsentTestHarness(holder, coordinator, StandardTestDispatcher(testScheduler))
        h.userToggle(true) // dialog pending => setConsentPending(true)
        assertTrue(h.dialogPending)
        testScheduler.runCurrent() // let the collector subscribe

        // An inherited Confirmed lands while the dialog is pending. It must
        // DISAGREE with the seeded checkbox (false), otherwise the
        // `status.value != lastUiValue` condition would hide a removed gate.
        assertTrue(runtime.mark(BbcWriteOutcome.Confirmed(true)))
        testScheduler.advanceUntilIdle()
        assertEquals(
            "inherited Confirmed must not settle a pending-consent CheckBox",
            0, h.restored.size,
        )
        assertFalse(h.controller.currentLastGood())

        // After the dialog is cancelled the gate is released again: the same
        // inherited value now legitimately restores the box.
        h.cancel()
        assertFalse(h.dialogPending)
        assertTrue(runtime.mark(BbcWriteOutcome.Confirmed(false)))
        testScheduler.advanceUntilIdle() // let the collector observe the intermediate value
        assertTrue(runtime.mark(BbcWriteOutcome.Confirmed(true)))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(true), h.restored)
        assertTrue(h.controller.currentLastGood())
        h.dispose()
    }

    @Test
    fun offShortCircuitsWithZeroConsentReadsOrWrites() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        var consentWrites = 0
        var authoritativeReads = 0
        val appScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = BbcToggleRuntimeState(initialConfirmed = false, sequence = holder.sequence),
            commit = { BbcWriteOutcome.Confirmed(it) },
            io = StandardTestDispatcher(testScheduler),
            consentCommit = { consentWrites++; BbcWriteOutcome.Confirmed(true) },
            consentRead = { gen -> authoritativeReads++; read(gen, false) },
            consentHolder = holder,
        )
        val h = BbcConsentTestHarness(holder, coordinator, StandardTestDispatcher(testScheduler))

        h.userToggle(false)
        h.userToggle(false)
        assertEquals(listOf(false, false), h.toggleCalls)
        assertEquals("OFF must never read authorization state", 0, h.consentStateReads)
        assertEquals(0, consentWrites)
        assertEquals(0, authoritativeReads)
        assertEquals(0, h.dialogsShown.size)
        h.dispose()
    }

    @Test
    fun staleAcceptAfterNewerOff_isDropped() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        var consentWrites = 0
        val h = harness(
            holder,
            newCoordinator(holder, { consentWrites++; BbcWriteOutcome.Confirmed(true) }),
        )
        h.userToggle(true)
        val stale = h.dialogsShown.single()
        h.userToggle(false) // newer OFF invalidates the pending dialog
        h.accept(stale)      // late positive callback from the old dialog
        testScheduler.advanceUntilIdle()

        assertEquals(0, consentWrites)
        assertEquals(listOf(false), h.toggleCalls)
        assertEquals(BbcActivationConsentState.NotGranted, holder.currentState())
        h.dispose()
    }

    @Test
    fun consentWriteRunsOnIoDispatcherNeverOnMain() = runBlocking {
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "bbc-consent-io") }.asCoroutineDispatcher()
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val readEntered = CountDownLatch(1)
        var commitThread = ""
        var readThread = ""
        try {
            val holder = BbcActivationConsentHolder()
            holder.onServiceGenerationChanged(1L)
            holder.resolve(read(1L, optIn = false))
            val effectCommits = mutableListOf<Boolean>()
            val coordinator = BbcToggleCoordinator(
                scope = appScope, state = BbcToggleRuntimeState(initialConfirmed = false, sequence = holder.sequence),
                // Oracle integrity: the phase-2 enable must reach a REAL effect
                // commit. A no-op driveConsumerEnable can no longer satisfy the
                // UI-observation list alone.
                commit = { value -> effectCommits.add(value); BbcWriteOutcome.Confirmed(value) }, io = io,
                consentCommit = {
                    commitThread = Thread.currentThread().name
                    entered.countDown()
                    release.await() // genuinely blocking binder-style seam
                    BbcWriteOutcome.Confirmed(true)
                },
                consentRead = { generation ->
                    readThread = Thread.currentThread().name
                    readEntered.countDown()
                    read(generation, false)
                },
                consentHolder = holder,
            )
            val h = BbcConsentTestHarness(holder, coordinator, Dispatchers.Unconfined)
            val mainThread = Thread.currentThread().name

            h.userToggle(true)
            h.accept() // called on the test/Main thread
            assertTrue("consent commit must start", entered.await(5, TimeUnit.SECONDS))
            assertTrue("consent commit must run on the IO lane: $commitThread",
                commitThread.contains("bbc-consent-io"))
            assertFalse("consent commit must not run on Main", commitThread == mainThread)
            assertEquals("no effect toggle while the consent write is blocked", 0, h.toggleCalls.size)

            release.countDown()
            withTimeout(5_000L) { while (holder.currentState() !is BbcActivationConsentState.Granted) yield() }
            withTimeout(5_000L) { while (h.toggleCalls.isEmpty()) yield() }
            assertEquals(listOf(true), h.toggleCalls)
            // The UI observation is emitted by the holder BEFORE the consumer
            // enqueues the effect write, so wait for the REAL commit separately.
            withTimeout(5_000L) { while (effectCommits.isEmpty()) yield() }
            assertEquals("the observed enable must be a REAL effect commit",
                listOf(true), effectCommits)

            // The authoritative consent READ lane must be just as off-Main as
            // the write, and must share the same app-scoped IO consumer.
            coordinator.submitConsentRead {}
            assertTrue("consent read must start", readEntered.await(5, TimeUnit.SECONDS))
            assertTrue("consent read must run on the IO lane: $readThread",
                readThread.contains("bbc-consent-io"))
            assertFalse("consent read must not run on Main", readThread == mainThread)
            h.dispose()
        } finally {
            // Latch finally: never leave the blocked consent worker waiting
            // when an assertion above fails.
            release.countDown()
            appScope.cancel()
            io.close()
        }
    }

    @Test
    fun disposedUi_dropsLateConsentCallback_butDurableFenceStillLands() = runBlocking {
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "bbc-consent-teardown-io") }.asCoroutineDispatcher()
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val settled = CountDownLatch(1)
        try {
            val holder = BbcActivationConsentHolder()
            holder.onServiceGenerationChanged(1L)
            holder.resolve(read(1L, optIn = false))
            val coordinator = BbcToggleCoordinator(
                scope = appScope, state = BbcToggleRuntimeState(initialConfirmed = false, sequence = holder.sequence),
                commit = { BbcWriteOutcome.Confirmed(it) }, io = io,
                consentCommit = {
                    entered.countDown()
                    release.await()
                    BbcWriteOutcome.Unknown
                },
                consentHolder = holder,
            )
            val h = BbcConsentTestHarness(holder, coordinator, Dispatchers.Unconfined)
            h.userToggle(true)
            val seq = h.dialogsShown.single()
            h.accept(seq)
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            // Activity teardown while the consent commit is still blocked.
            h.dispose()
            assertFalse(h.alive)
            val checkedAtTeardown = h.lastSettledChecked

            release.countDown()
            // A read queued behind the write gives a deterministic happens-after
            // signal for the late consent callback on the same IO consumer.
            coordinator.submitConsentRead { settled.countDown() }
            assertTrue(settled.await(5, TimeUnit.SECONDS))

            assertEquals(BbcActivationConsentState.Unknown, holder.currentState())
            assertEquals("no effect toggle on a disposed UI", 0, h.toggleCalls.size)
            assertEquals("no failure toast on a disposed UI", 0, h.failureToasts.size)
            assertEquals("no dialog state mutation on a disposed UI", listOf(seq), h.dialogsShown)
            assertEquals(checkedAtTeardown, h.lastSettledChecked)
        } finally {
            // Latch finally: never leave the blocked consent worker waiting
            // when an assertion above fails.
            release.countDown()
            appScope.cancel()
            io.close()
        }
    }

    @Test
    fun pendingEnable_isConsumedExactlyOnce_afterGrant() {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        val seq = holder.nextIntentSequence()
        holder.notePendingEnable(seq, 1L)

        assertFalse("a different intent cannot consume the enable", holder.consumePendingEnable(seq - 1, 1L))
        assertFalse("an unauthorized state cannot replay the enable", holder.consumePendingEnableForReplay(1L))
        assertTrue(holder.markConsentWriteOutcome(BbcWriteOutcome.Confirmed(true), seq, 1L))
        assertEquals(BbcActivationConsentState.Granted, holder.currentState())

        assertTrue("the rebuilt UI consumes the enable once", holder.consumePendingEnableForReplay(1L))
        assertFalse("a second replay must be dropped", holder.consumePendingEnableForReplay(1L))
        assertFalse("a late UI callback must not toggle again", holder.consumePendingEnable(seq, 1L))
    }

    @Test
    fun pendingEnable_isInvalidatedByOffUnknownAndGenerationChange() {
        // OFF / cancel: abandon kills the handoff, so a late Confirmed cannot
        // resurrect an enable the user explicitly rejected.
        val off = BbcActivationConsentHolder()
        off.onServiceGenerationChanged(1L)
        off.resolve(read(1L, optIn = false))
        val offSeq = off.nextIntentSequence()
        off.notePendingEnable(offSeq, 1L)
        off.abandonIntent(offSeq)
        assertFalse(off.consumePendingEnable(offSeq, 1L))
        assertTrue("a stale reply must be dropped", off.markConsentWriteOutcome(BbcWriteOutcome.Confirmed(true), offSeq, 1L).not())
        assertEquals(BbcActivationConsentState.NotGranted, off.currentState())

        // Unknown commit: drop the enable and keep the durable fence.
        val failed = BbcActivationConsentHolder()
        failed.onServiceGenerationChanged(1L)
        val failedSeq = failed.nextIntentSequence()
        failed.notePendingEnable(failedSeq, 1L)
        failed.markConsentWriteOutcome(BbcWriteOutcome.Unknown, failedSeq, 1L)
        assertEquals(BbcActivationConsentState.Unknown, failed.currentState())
        assertFalse(failed.consumePendingEnable(failedSeq, 1L))
        assertFalse(failed.consumePendingEnableForReplay(1L))

        // Binder death: an enable recorded on the dead instance cannot be
        // replayed against a new service generation.
        val rebound = BbcActivationConsentHolder()
        rebound.onServiceGenerationChanged(1L)
        val staleSeq = rebound.nextIntentSequence()
        rebound.notePendingEnable(staleSeq, 1L)
        rebound.onServiceGenerationChanged(2L)
        assertFalse(rebound.consumePendingEnable(staleSeq, 1L))
        assertFalse(rebound.consumePendingEnableForReplay(2L))
    }

    /**
     * Process death / rebind convergence: a NEW holder + coordinator sees the
     * durable opt-in key but a runtime preference of false. No Activity, no
     * callback, no state-flow replay — the app consumer that owns the opt-in
     * lane must still write the effect enable exactly once.
     */
    @Test
    fun freshProcessOptInTrueRuntimeFalse_convergesViaConsumerExactlyOnce() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = BbcOptInValue.TRUE, runtime = false, enablePending = true))
        assertEquals(BbcActivationConsentState.Granted, holder.currentState())

        val effectCommits = mutableListOf<Boolean>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> effectCommits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentCommitAt = { generation -> BbcConsentWriteResult(BbcWriteOutcome.Unknown, generation) },
            consentRead = { generation ->
                read(generation, optIn = BbcOptInValue.TRUE, runtime = false, enablePending = true)
            },
            consentHolder = holder,
        )

        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("durable opt-in + pending marker must drive exactly one runtime enable",
            listOf(true), effectCommits)
        assertEquals(true, runtime.confirmedOrUnknown)
        assertEquals("no UI/abandon was involved", 0L, holder.latestAbandonSequence())

        // Repeated resyncs (or a rebuilt UI replay) must not write it again.
        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(true), effectCommits)
    }

    /**
     * Phase 2 fixer (BLOCKING 1): a durable OFF writes ONLY the effect pref,
     * so a cold-start resync with optin=true must NOT re-enable it. The
     * app-only enable-pending marker is cleared in the SAME commit as the OFF
     * and survives process death; without it the resync reverses the user.
     */
    private class ColdStartDurable {
        var optIn: Boolean = false
        var pending: Boolean = false
        var runtimeEnabled: Boolean = false

        fun read(generation: Long) = BbcConsentAuthoritativeRead(
            serviceGeneration = generation,
            optIn = if (optIn) BbcOptInValue.TRUE else BbcOptInValue.ABSENT,
            classification = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
            migrated = null,
            legacyRuntimeEnabled = runtimeEnabled,
            coherent = true,
            enablePending = pending,
        )
    }

    @Test
    fun coldStartPendingMarkerTrue_runtimeFalse_enablesExactlyOnce() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = BbcOptInValue.TRUE, runtime = false, enablePending = true))
        val effectCommits = mutableListOf<Boolean>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> effectCommits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentCommitAt = { generation -> BbcConsentWriteResult(BbcWriteOutcome.Unknown, generation) },
            consentRead = { generation ->
                read(generation, optIn = BbcOptInValue.TRUE, runtime = false, enablePending = true)
            },
            consentHolder = holder,
        )

        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("fresh process + pending marker -> exactly one enable", listOf(true), effectCommits)
        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("a repeated resync must not enable twice", listOf(true), effectCommits)
    }

    @Test
    fun coldStartOptInTrueButNoPendingMarker_neverCommitsAnyEnable() = runTest {
        val holder = BbcActivationConsentHolder()
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = holder.sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = BbcOptInValue.TRUE, runtime = false, enablePending = false))
        val effectCommits = mutableListOf<Boolean>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> effectCommits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentCommitAt = { generation -> BbcConsentWriteResult(BbcWriteOutcome.Unknown, generation) },
            consentRead = { generation ->
                read(generation, optIn = BbcOptInValue.TRUE, runtime = false, enablePending = false)
            },
            consentHolder = holder,
        )

        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("optin=true alone is not a pending enable", BbcActivationConsentState.Granted, holder.currentState())
        assertTrue("no enable commit may be enqueued", effectCommits.isEmpty())
        // R6-02/S2-5: the coherent snapshot's runtime is now folded as a
        // PROVISIONAL read (it was dead data before). It is still never Confirmed
        // and never drives the effect preference.
        assertEquals(BbcEffectStatus.ProvisionalRead(false), runtime.effectStatus.value)
    }

    /**
     * R6-02/S2-5: the runtime carried by the coherent consent snapshot is
     * actually consumed by the app state (provisional, session-stamped) instead
     * of being dead data read by nobody.
     */
    @Test
    fun coherentConsentReadFoldsRuntimeProvisional() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { BbcWriteOutcome.Confirmed(it) }, io = dispatcher,
            consentRead = { gen ->
                runtimeRead(gen, BbcRuntimePrefValue.FALSE, enablePending = false, session = s1)
            },
            currentSession = { s1 },
            consentHolder = holder,
        )

        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()

        assertEquals(BbcEffectStatus.ProvisionalRead(false), runtime.effectStatus.value)
        assertNull("a read is never a write acknowledgement", runtime.confirmedOrUnknown)
    }

    @Test
    fun grantThenOffThenColdStart_neverReenables() = runTest {
        val durable = ColdStartDurable()
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(durable.read(1L))
        val firstCommits = mutableListOf<Boolean>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            // ONE atomic runtime commit: value + marker(false). This is what
            // HookPolicyStore.setBbcRuntimeAndEnablePendingDetailed does.
            commit = { value ->
                durable.runtimeEnabled = value
                durable.pending = false
                firstCommits.add(value)
                BbcWriteOutcome.Confirmed(value)
            },
            io = dispatcher,
            consentCommitAt = { generation ->
                durable.optIn = true
                durable.pending = true
                BbcConsentWriteResult(BbcWriteOutcome.Confirmed(true), generation)
            },
            consentRead = { generation -> durable.read(generation) },
            consentHolder = holder,
        )
        val h = harness(holder, coordinator)

        h.userToggle(true)
        h.accept()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(true), firstCommits)
        assertEquals(BbcActivationConsentState.Granted, holder.currentState())

        // The user's OFF clears the marker in the SAME commit as runtime=false.
        h.userToggle(false)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(true, false), firstCommits)
        assertFalse("OFF must clear the durable enable-pending marker", durable.pending)
        h.dispose()

        // Cold start: a NEW holder sees optin=true + runtime=false, but the
        // marker the OFF cleared did not survive -> zero commits.
        val coldSequence = AtomicLong(0L)
        val coldHolder = BbcActivationConsentHolder(coldSequence)
        val coldRuntime = BbcToggleRuntimeState(initialConfirmed = false, sequence = coldSequence)
        coldHolder.onServiceGenerationChanged(2L)
        coldHolder.resolve(durable.read(2L))
        val coldCommits = mutableListOf<Boolean>()
        val coldScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { coldScope.cancel() }
        val coldCoordinator = BbcToggleCoordinator(
            scope = coldScope, state = coldRuntime,
            commit = { value -> coldCommits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentCommitAt = { generation -> BbcConsentWriteResult(BbcWriteOutcome.Unknown, generation) },
            consentRead = { generation -> durable.read(generation) },
            consentHolder = coldHolder,
        )
        coldCoordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals(BbcActivationConsentState.Granted, coldHolder.currentState())
        assertTrue("a durable user OFF must never be reversed on cold start", coldCommits.isEmpty())
    }

    /**
     * Security P3-1 (PINNED, not fixed): a user OFF whose runtime commit fails
     * (Unknown) leaves `bbc_enable_pending=true` behind. After process death a
     * cold-start coherent read sees optin=true + marker=true + Granted and the
     * resync writes ONE enable, reversing the unpersisted OFF. The durable OFF
     * epoch that would fix this is a consent-lifecycle change (R5-04/R6-02
     * OFF-wins semantics); this test pins the residual risk disclosed in the
     * ADR/release notes instead.
     */
    @Test
    fun grantThenFailedOffThenColdStart_resyncMayReenable() = runTest {
        val durable = ColdStartDurable()
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(durable.read(1L))
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            // Every runtime write fails: the grant's effect enable cannot clear
            // the marker, and the user's OFF cannot clear it either.
            commit = { BbcWriteOutcome.Unknown },
            io = dispatcher,
            consentCommitAt = { generation ->
                durable.optIn = true
                durable.pending = true
                BbcConsentWriteResult(BbcWriteOutcome.Confirmed(true), generation)
            },
            consentRead = { generation -> durable.read(generation) },
            consentHolder = holder,
        )
        val h = harness(holder, coordinator)

        h.userToggle(true)
        h.accept()
        testScheduler.advanceUntilIdle()
        assertEquals(BbcActivationConsentState.Granted, holder.currentState())
        assertTrue("the failed enable leaves the pending marker", durable.pending)

        h.userToggle(false)
        testScheduler.advanceUntilIdle()
        assertTrue("an Unknown OFF must not clear the pending marker", durable.pending)
        h.dispose()

        // Process death: a NEW holder/coordinator reads optin+marker+Granted.
        val coldSequence = AtomicLong(0L)
        val coldHolder = BbcActivationConsentHolder(coldSequence)
        val coldRuntime = BbcToggleRuntimeState(initialConfirmed = false, sequence = coldSequence)
        coldHolder.onServiceGenerationChanged(2L)
        coldHolder.resolve(durable.read(2L))
        val coldCommits = mutableListOf<Boolean>()
        val coldScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { coldScope.cancel() }
        val coldCoordinator = BbcToggleCoordinator(
            scope = coldScope, state = coldRuntime,
            commit = { value -> coldCommits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentCommitAt = { generation -> BbcConsentWriteResult(BbcWriteOutcome.Unknown, generation) },
            consentRead = { generation -> durable.read(generation) },
            consentHolder = coldHolder,
        )
        coldCoordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals(BbcActivationConsentState.Granted, coldHolder.currentState())
        assertEquals(
            "PINNED RESIDUAL RISK: an unpersisted OFF may be reversed by cold-start resync",
            listOf(true),
            coldCommits,
        )
    }

    /**
     * Re-review P1-A: accept() queues the opt-in commit, then the user taps OFF
     * BEFORE the IO consumer is driven (no scheduler advance in between). The
     * consumer drains the toggle lane first, so the now-superseded grant must
     * NOT enter the store at all: its atomic optin=true + marker=true write
     * would re-arm a cold-start enable and reverse the user's OFF.
     */
    @Test
    fun supersededConsentWriteNeverPersistsGrantMarker_coldStartStaysOff() = runTest {
        val durable = ColdStartDurable()
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(durable.read(1L)) // fresh install: NotGranted, runtime=false
        assertEquals(BbcActivationConsentState.NotGranted, holder.currentState())

        val effectCommits = mutableListOf<Boolean>()
        var consentCommits = 0
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            // ONE atomic runtime commit: value + marker(false), as in production.
            commit = { value ->
                durable.runtimeEnabled = value
                durable.pending = false
                effectCommits.add(value)
                BbcWriteOutcome.Confirmed(value)
            },
            io = dispatcher,
            consentCommitAt = { generation ->
                consentCommits++
                durable.optIn = true
                durable.pending = true
                BbcConsentWriteResult(BbcWriteOutcome.Confirmed(true), generation)
            },
            consentRead = { generation -> durable.read(generation) },
            consentHolder = holder,
        )
        val h = harness(holder, coordinator)

        h.userToggle(true) // dialog intent S=1
        val grantIntent = h.dialogsShown.single()
        h.accept(grantIntent) // queued consent write; NO scheduler advance yet
        h.userToggle(false) // newer OFF supersedes S=1 before the consumer drains
        testScheduler.advanceUntilIdle()

        assertEquals("the user's OFF must be the only effect commit",
            listOf(false), effectCommits)
        assertEquals("a superseded grant must never enter the consent store",
            0, consentCommits)
        assertFalse("superseded grant must not persist optin=true", durable.optIn)
        assertFalse("superseded grant must not re-arm the enable marker", durable.pending)
        assertFalse(durable.runtimeEnabled)

        // Cold start with a FRESH holder on a NEW generation: no in-process OFF
        // guard exists, only the durable keys. A stale marker would claim an
        // owed enable and reverse the user's OFF.
        val coldSequence = AtomicLong(0L)
        val coldHolder = BbcActivationConsentHolder(coldSequence)
        val coldRuntime = BbcToggleRuntimeState(initialConfirmed = false, sequence = coldSequence)
        coldHolder.onServiceGenerationChanged(2L)
        coldHolder.resolve(durable.read(2L))
        val coldCommits = mutableListOf<Boolean>()
        val coldScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { coldScope.cancel() }
        val coldCoordinator = BbcToggleCoordinator(
            scope = coldScope, state = coldRuntime,
            commit = { value -> coldCommits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentCommitAt = { gen -> BbcConsentWriteResult(BbcWriteOutcome.Unknown, gen) },
            consentRead = { gen -> durable.read(gen) },
            consentHolder = coldHolder,
        )
        coldCoordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertTrue("cold start must not re-enable a durable OFF", coldCommits.isEmpty())
        assertFalse(durable.runtimeEnabled)
        assertFalse("the enable marker must not survive the OFF", durable.pending)
        h.dispose()
    }

    /**
     * Phase 2 fixer (BLOCKING 6): a resync may claim a NEWER enable ownership R
     * than a still-pending consent intent S. When S later lands Confirmed it
     * must not regress R to S; otherwise a second enable is enqueued.
     */
    @Test
    fun resyncClaimNewerThanGrant_isNotRegressedByLaterConfirmed() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val durable = ColdStartDurable()
        val commits = mutableListOf<Boolean>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentCommitAt = { generation ->
                durable.optIn = true
                BbcConsentWriteResult(BbcWriteOutcome.Confirmed(true), generation)
            },
            consentRead = { generation -> durable.read(generation).copy(enablePending = true) },
            consentHolder = holder,
        )
        val h = harness(holder, coordinator)
        h.userToggle(true)
        val stale = h.dialogsShown.single()

        // Rebind: the resync owns a fresh enable for gen 2 (R > S).
        durable.optIn = true
        holder.onServiceGenerationChanged(2L)
        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("the resync enable must run", listOf(true), commits)
        val owner = holder.latestEnableDrivenSequence()
        assertTrue("resync claim must be newer than the stale dialog", owner > stale)

        // The stale dialog's Confirmed reply (S < R) arrives afterwards.
        holder.notePendingEnable(stale, 2L)
        coordinator.submitConsentWrite(stale, 2L) {}
        testScheduler.advanceUntilIdle()
        assertEquals("a regressed S must not enqueue a second enable", listOf(true), commits)
        assertEquals("enable ownership must stay at R", owner, holder.latestEnableDrivenSequence())
        h.dispose()
    }

    /**
     * Re-review P1-B: a Confirmed grant at gen1 drives an enable whose commit
     * returns Unknown (the durable marker therefore stays true). After a rebind
     * to gen2 the SAME owed enable must be claimable ONCE — the gen1 ownership
     * token is generation-scoped and cannot block a new generation — and a
     * repeated resync at gen2 must not enqueue a second enable.
     */
    @Test
    fun rebindClaimsOwedEnableExactlyOnce_afterUnknownEnable() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val durable = ColdStartDurable()
        val commits = mutableListOf<Boolean>()
        var firstEnable = true
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value ->
                commits.add(value)
                // The FIRST ENABLE fails (not the older OFF): that commit never
                // landed, so the daemon never clears the enable-pending marker.
                val outcome = if (value && firstEnable) {
                    firstEnable = false
                    BbcWriteOutcome.Unknown
                } else BbcWriteOutcome.Confirmed(value)
                if (outcome is BbcWriteOutcome.Confirmed) {
                    durable.runtimeEnabled = value
                    durable.pending = false // one atomic runtime+marker commit
                }
                outcome
            },
            io = dispatcher,
            consentCommitAt = { gen ->
                durable.optIn = true
                durable.pending = true
                BbcConsentWriteResult(BbcWriteOutcome.Confirmed(true), gen)
            },
            // A rebind always sees the STILL-OWED marker on its own instance.
            consentRead = { gen ->
                durable.read(gen).copy(optIn = BbcOptInValue.TRUE, enablePending = true)
            },
            consentHolder = holder,
        )
        val h = harness(holder, coordinator)
        // R5-04: a REAL older Confirmed(false) must be present; the old setup
        // started with no effect mark and accidentally dodged the veto branch.
        h.userToggle(false)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(false), commits)
        assertEquals(BbcEffectStatus.Confirmed(false), runtime.effectStatus.value)
        h.userToggle(true)
        h.accept()
        testScheduler.advanceUntilIdle()
        assertEquals("the gen1 enable was attempted", listOf(false, true), commits)
        assertTrue("an Unknown enable is not an acknowledgement",
            runtime.effectStatus.value is BbcEffectStatus.Unknown)
        assertTrue(durable.pending)
        h.dispose()

        // Binder death / rebind: new prefs instance, same app-scoped holder.
        holder.onServiceGenerationChanged(2L)
        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("the owed enable must be claimed once on the NEW generation",
            listOf(false, true, true), commits)

        repeat(2) {
            coordinator.submitConsentRead {}
            testScheduler.advanceUntilIdle()
        }
        assertEquals("repeated resyncs at gen2 must not enable twice",
            listOf(false, true, true), commits)
    }

    /**
     * R5-04 (P1): an OLD Confirmed(false) must not permanently veto a NEWER
     * accepted grant whose consent commit landed durably but whose reply was
     * lost to a rebind. The fresh session's authoritative read VERIFIES
     * optin=true + enablePending=true, so the owed phase-2 enable must be
     * driven ONCE by the app consumer — no UI/Settings reopen, no restart.
     */
    @Test
    fun oldConfirmedFalseNeverVetoesNewerVerifiedGrantAfterRebind() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        val durable = ColdStartDurable()
        holder.resolve(durable.read(1L))
        assertEquals(BbcActivationConsentState.NotGranted, holder.currentState())

        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val s2 = BbcConsentSessionIdentity(2L, Any(), Any())
        var current: BbcConsentSessionIdentity = s1
        val commits = Collections.synchronizedList(mutableListOf<Boolean>())
        val sessions = Collections.synchronizedList(
            mutableListOf<BbcConsentSessionIdentity?>(),
        )
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            commitWithSession = { value, session ->
                sessions.add(session)
                commits.add(value)
                durable.runtimeEnabled = value
                durable.pending = false // every runtime commit clears the marker atomically
                BbcRuntimeWriteResult(BbcWriteOutcome.Confirmed(value), session ?: current)
            },
            io = dispatcher,
            consentCommitAt = { gen ->
                // The grant REALLY lands, but the reply is lost (rebind gen1->gen2).
                durable.optIn = true
                durable.pending = true
                BbcConsentWriteResult(BbcWriteOutcome.Unknown, gen, s1)
            },
            consentRead = { gen ->
                durable.read(gen).copy(session = if (gen == 1L) s1 else s2)
            },
            currentSession = { current },
            consentHolder = holder,
        )
        val h = harness(holder, coordinator)

        // gen1: the user's OFF succeeds -> a REAL, older Confirmed(false) mark.
        h.userToggle(false)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(false), commits)
        assertEquals(BbcEffectStatus.Confirmed(false), runtime.effectStatus.value)

        // Later: a NEW, explicit ON/consent. The optin+marker commit lands, but
        // the Unknown reply must NOT fabricate a grant or drive phase 2 yet.
        h.userToggle(true)
        val grant = h.dialogsShown.single()
        h.accept(grant)
        testScheduler.advanceUntilIdle()
        assertEquals("an Unknown grant reply must not drive phase 2",
            listOf(false), commits)
        assertTrue(durable.optIn)
        assertTrue(durable.pending)
        assertFalse(holder.currentState() is BbcActivationConsentState.Granted)

        // Rebind before the grant reply is processed; fresh stamped snapshot.
        current = s2
        holder.onServiceGenerationChanged(2L)
        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()

        assertTrue("a fresh authoritative read must resolve Granted",
            holder.currentState() is BbcActivationConsentState.Granted)
        assertEquals("exactly ONE phase-2 ON, despite the old Confirmed(false)",
            listOf(false, true), commits)
        assertEquals("no UI/Settings reopen was needed", 1, h.dialogsShown.size)
        assertEquals(listOf<BbcConsentSessionIdentity?>(null, s2), sessions)
        assertFalse("the enable cleared the durable marker", durable.pending)
        assertEquals(BbcEffectStatus.Confirmed(true), runtime.effectStatus.value)

        repeat(2) {
            coordinator.submitConsentRead {}
            testScheduler.advanceUntilIdle()
        }
        assertEquals("repeated resyncs must never enable twice",
            listOf(false, true), commits)
        h.dispose()
    }

    /**
     * R5-04: the SAME flow, but a genuinely NEWER OFF lands before the resync.
     * The old grant must not be replayed and the durable OFF must stay final.
     */
    @Test
    fun newerOffAfterVerifiedGrant_rebindResyncNeverReenables() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        val durable = ColdStartDurable()
        holder.resolve(durable.read(1L))
        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val s2 = BbcConsentSessionIdentity(2L, Any(), Any())
        var current: BbcConsentSessionIdentity = s1
        val commits = Collections.synchronizedList(mutableListOf<Boolean>())
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            commitWithSession = { value, _ ->
                commits.add(value)
                durable.runtimeEnabled = value
                durable.pending = false // every runtime commit clears the marker
                BbcRuntimeWriteResult(BbcWriteOutcome.Confirmed(value), current)
            },
            io = dispatcher,
            consentCommitAt = { gen ->
                durable.optIn = true
                durable.pending = true
                BbcConsentWriteResult(BbcWriteOutcome.Unknown, gen, s1)
            },
            consentRead = { gen -> durable.read(gen).copy(session = s2) },
            currentSession = { current },
            consentHolder = holder,
        )
        val h = harness(holder, coordinator)

        h.userToggle(false) // old Confirmed(false), then a newer accepted ON
        testScheduler.advanceUntilIdle()
        h.userToggle(true)
        h.accept()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(false), commits)
        assertTrue(durable.pending)

        current = s2
        holder.onServiceGenerationChanged(2L)
        // The user turns OFF AGAIN in the new generation: newer than the grant,
        // and it clears the marker in the same atomic runtime commit.
        h.userToggle(false)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(false, false), commits)
        assertFalse(durable.pending)
        assertFalse(durable.runtimeEnabled)

        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("a newer OFF must never be replayed into an enable",
            listOf(false, false), commits)
        assertEquals(false, runtime.confirmedOrUnknown)
        h.dispose()
    }

    /**
     * R6-02/S2-1: a prior Confirmed(true) is only proof the CURRENT session is
     * ON when the fresh coherent runtime read agrees. Here it really is ON:
     * no second enable may be written (monotonic, generation-scoped ownership).
     */
    @Test
    fun priorConfirmedTrue_runtimeAlreadyTrue_doesNotEnableAgain() = runTest {
        val setup = priorConfirmedTrueSetup { gen ->
            runtimeRead(gen, BbcRuntimePrefValue.TRUE, enablePending = true)
        }

        setup.holder.onServiceGenerationChanged(2L)
        repeat(2) {
            setup.coordinator.submitConsentRead {}
            testScheduler.advanceUntilIdle()
        }
        assertEquals("the resync read really ran twice", 2, setup.reads.get())
        assertEquals(BbcActivationConsentState.Granted, setup.holder.currentState())
        assertEquals("no second enable while the runtime is genuinely ON",
            emptyList<Boolean>(), setup.commits)
        assertEquals(BbcEffectStatus.Confirmed(true), setup.runtime.effectStatus.value)
    }

    /**
     * R6-02/S2-1: the old Confirmed(true) must NOT veto the owed enable when the
     * fresh coherent snapshot says the runtime is FALSE and the durable marker
     * is still pending. Exactly one idempotent ON converges; the next read does
     * not duplicate it (generation-scoped ownership).
     */
    @Test
    fun priorConfirmedTrue_runtimeFalsePending_convergesExactlyOnce() = runTest {
        val setup = priorConfirmedTrueSetup { gen ->
            runtimeRead(gen, BbcRuntimePrefValue.FALSE, enablePending = true)
        }

        setup.holder.onServiceGenerationChanged(2L)
        setup.coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()

        assertEquals("the resync read really ran", 1, setup.reads.get())
        assertEquals(BbcActivationConsentState.Granted, setup.holder.currentState())
        assertEquals("a stale Confirmed(true) may not veto the owed enable",
            listOf(true), setup.commits)

        setup.coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("the idempotent ON converges at most once per generation",
            listOf(true), setup.commits)
    }

    /**
     * R6-02/S2-3: coordinator session-currency test, NOT a seed test. A read
     * stamped with the CURRENT session identity is usable, so its coherent
     * runtime/marker reach the resync and the owed enable is driven exactly
     * once. The final Confirmed(true) is the enable commit's own mark; the
     * provisional seed is superseded by it.
     */
    @Test
    fun currentStampedSessionRead_drivesOwedEnableExactlyOnce() = runTest {
        val s2 = BbcConsentSessionIdentity(2L, Any(), Any())
        val setup = priorConfirmedTrueSetup(session = s2) { gen ->
            runtimeRead(gen, BbcRuntimePrefValue.FALSE, enablePending = true, session = s2)
        }

        setup.holder.onServiceGenerationChanged(2L)
        setup.coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()

        assertEquals("a stamped read still drives the owed enable exactly once",
            listOf(true), setup.commits)
        assertEquals(BbcEffectStatus.Confirmed(true), setup.runtime.effectStatus.value)
    }

    /**
     * R6-02/S2-1 + R5-04/TR-03, R7-01: a Confirmed(false) APPLIED after the
     * grant is a real newer OFF. A fresh STAMPED session reading
     * runtime=FALSE replaces the PRESENTATION with a provisional read, but
     * the MARK stays the sequence-veto evidence: no enable may be claimed.
     */
    @Test
    fun newerConfirmedFalseStillVetoesResyncAfterGrant() = runTest {
        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val s2 = BbcConsentSessionIdentity(2L, Any(), Any())
        val setup = priorConfirmedTrueSetup(session = s2) { gen ->
            runtimeRead(gen, BbcRuntimePrefValue.FALSE, enablePending = true, session = s2)
        }

        setup.holder.onServiceGenerationChanged(2L)
        assertTrue(setup.runtime.mark(
            BbcWriteOutcome.Confirmed(false), setup.runtime.nextSequence(), s1,
        ))
        setup.coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()

        assertEquals("the resync read really ran", 1, setup.reads.get())
        assertEquals("a newer durable OFF must never be overridden",
            emptyList<Boolean>(), setup.commits)
        assertEquals(
            "gen2's stamped FALSE replaces only the presentation (R7-01)",
            BbcEffectStatus.ProvisionalRead(false), setup.runtime.effectStatus.value,
        )
        assertEquals("the OFF mark itself is retained for the veto",
            false, setup.runtime.appliedConfirmedValue())
        assertTrue("the OFF evidence keeps its own session",
            s1 isSameSession setup.runtime.appliedSession())
    }

    /**
     * R7-01/E1: a gen1 Confirmed(false) must not freeze the row forever. A
     * gen2 Granted snapshot with an ABSENT runtime key (and no enable owed)
     * presents checked=true/neutral (unverified) while the OFF mark remains
     * history and no enable commits.
     */
    @Test
    fun gen1ConfirmedOff_gen2GrantedAbsentNoPending_provisionalAbsentCheckedNeutralNoEnable() = runTest {
        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val s2 = BbcConsentSessionIdentity(2L, Any(), Any())
        val setup = priorConfirmedTrueSetup(session = s2) { gen ->
            runtimeRead(gen, BbcRuntimePrefValue.ABSENT, enablePending = false, session = s2)
        }

        setup.holder.onServiceGenerationChanged(2L)
        assertTrue(setup.runtime.mark(
            BbcWriteOutcome.Confirmed(false), setup.runtime.nextSequence(), s1,
        ))
        setup.coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()

        assertEquals("the resync read really ran", 1, setup.reads.get())
        assertEquals(BbcActivationConsentState.Granted, setup.holder.currentState())
        assertEquals(
            BbcEffectStatus.ProvisionalRuntimeRead(BbcRuntimePrefValue.ABSENT, null),
            setup.runtime.effectStatus.value,
        )
        val projection = bbcToggleUiProjection(
            setup.holder.currentState(), setup.runtime.effectStatus.value, null,
        )
        assertEquals("authorized + ABSENT seeds checked", true, projection.checked)
        assertTrue("an ABSENT read is unverified", projection.neutral)
        assertEquals("no enable is owed (pending absent)", emptyList<Boolean>(), setup.commits)
        assertEquals("the gen1 OFF mark is retained as history",
            false, setup.runtime.appliedConfirmedValue())
    }

    /**
     * R7-01/E3: the veto survives the presentation correction. A Confirmed
     * OFF applied at/after the grant still blocks the owed resync enable
     * even though gen2's ABSENT read now owns the presentation.
     */
    @Test
    fun gen1NewerOff_gen2AbsentPending_presentationAbsentButVetoBlocksEnable() = runTest {
        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val s2 = BbcConsentSessionIdentity(2L, Any(), Any())
        val setup = priorConfirmedTrueSetup(session = s2) { gen ->
            runtimeRead(gen, BbcRuntimePrefValue.ABSENT, enablePending = true, session = s2)
        }

        setup.holder.onServiceGenerationChanged(2L)
        val offSequence = setup.runtime.nextSequence()
        assertTrue(setup.runtime.mark(BbcWriteOutcome.Confirmed(false), offSequence, s1))
        assertTrue(
            "precondition: the OFF is at/after the grant reason",
            offSequence >= setup.holder.effectiveGrantSequence(),
        )
        setup.coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()

        assertEquals("the resync read really ran", 1, setup.reads.get())
        assertEquals(
            BbcEffectStatus.ProvisionalRuntimeRead(BbcRuntimePrefValue.ABSENT, null),
            setup.runtime.effectStatus.value,
        )
        assertEquals("the newer OFF veto still blocks the owed enable",
            emptyList<Boolean>(), setup.commits)
        assertEquals(false, setup.runtime.appliedConfirmedValue())
        assertEquals(offSequence, setup.runtime.appliedSequence())
    }

    /**
     * R7-01/E4: an OFF applied BEFORE the grant is only the prior setting.
     * Gen2's ABSENT + pending snapshot still converges the owed enable
     * exactly once.
     */
    @Test
    fun olderOffBeforeGrant_gen2AbsentPending_enablesExactlyOnce() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val s2 = BbcConsentSessionIdentity(2L, Any(), Any())

        val offSequence = runtime.nextSequence()
        assertTrue(runtime.mark(BbcWriteOutcome.Confirmed(false), offSequence, s1))
        val grant = holder.startConsentIntent()
        assertTrue(holder.markConsentWriteOutcome(
            BbcWriteOutcome.Confirmed(true), grant, 1L, consumerOwnsEnable = true,
        ))
        assertTrue(
            "precondition: the OFF predates the grant reason",
            offSequence < holder.effectiveGrantSequence(),
        )

        val commits = mutableListOf<Boolean>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentRead = { gen ->
                runtimeRead(gen, BbcRuntimePrefValue.ABSENT, enablePending = true, session = s2)
            },
            currentSession = { s2 },
            consentHolder = holder,
        )

        holder.onServiceGenerationChanged(2L)
        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("the older OFF must not veto the owed enable", listOf(true), commits)

        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("the owed enable converges at most once", listOf(true), commits)
    }

    /**
     * R6-02/F5 (R-04): an INCOHERENT snapshot is all-or-nothing evidence. Even
     * when a caller filled in runtime=FALSE, it must neither seed the effect
     * axis nor claim the owed enable. The holder is deliberately Granted on the
     * new generation first, so a missing coherent guard WOULD converge here.
     */
    @Test
    fun incoherentConsentRead_runtimeNotFolded_andResyncClaimsNothing() = runTest {
        val s2 = BbcConsentSessionIdentity(2L, Any(), Any())
        val setup = priorConfirmedTrueSetup(session = s2) { gen ->
            runtimeRead(gen, BbcRuntimePrefValue.FALSE, enablePending = true, session = s2)
                .copy(coherent = false)
        }
        setup.holder.onServiceGenerationChanged(2L)
        // Granted on the new generation from a coherent read that touches no
        // grant-attempt bookkeeping: only the incoherent read below can decide
        // whether an enable is claimed.
        setup.holder.resolve(
            runtimeRead(2L, BbcRuntimePrefValue.TRUE, enablePending = false, session = s2),
        )
        assertTrue(setup.holder.currentState() is BbcActivationConsentState.Granted)

        setup.coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()

        assertEquals("the incoherent read really ran", 1, setup.reads.get())
        assertEquals("an incoherent snapshot must not seed the effect axis",
            BbcEffectStatus.Confirmed(true), setup.runtime.effectStatus.value)
        assertEquals("an incoherent snapshot must never claim the owed enable",
            emptyList<Boolean>(), setup.commits)
    }

    /**
     * N1: a Confirmed OFF keeps its MARK for the resync veto even when a newer
     * session's TRUE read corrects the UI presentation. The presentation must
     * be allowed to move (the mark alone is not a UI value), but the OFF
     * applied at/after the grant still vetoes the owed enable.
     */
    @Test
    fun newerSessionTrueReadCorrectsOffPresentation_butOffStillVetoesResync() = runTest {
        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val s2 = BbcConsentSessionIdentity(2L, Any(), Any())
        val setup = priorConfirmedTrueSetup(session = s2) { gen ->
            runtimeRead(gen, BbcRuntimePrefValue.TRUE, enablePending = true, session = s2)
        }
        setup.holder.onServiceGenerationChanged(2L)
        val offSequence = setup.runtime.nextSequence()
        assertTrue(setup.runtime.mark(BbcWriteOutcome.Confirmed(false), offSequence, s1))
        assertTrue(
            "precondition: the durable OFF is at/after the grant reason",
            offSequence >= setup.holder.effectiveGrantSequence(),
        )

        setup.coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()

        assertEquals("the newer session's TRUE read may correct the presentation",
            BbcEffectStatus.ProvisionalRead(true), setup.runtime.effectStatus.value)
        assertEquals("the MARK stays OFF", false, setup.runtime.appliedConfirmedValue())
        assertEquals("the OFF veto still blocks the owed enable",
            emptyList<Boolean>(), setup.commits)
    }

    /**
     * N1 on the CONSENT-ENABLE path (not only the resync path): a Confirmed
     * grant drives the consumer enable through [newerConfirmedOffVetoes]. A
     * newer session's TRUE read may correct the PRESENTATION to a provisional
     * ON, but the durable Confirmed OFF mark applied at/after the grant must
     * still veto: no enable may commit.
     */
    @Test
    fun newerConfirmedOffVetoesConsumerEnableAfterTrueReadCorrectsPresentation() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val s2 = BbcConsentSessionIdentity(2L, Any(), Any())
        val commits = mutableListOf<Boolean>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentCommitAt = { generation ->
                BbcConsentWriteResult(BbcWriteOutcome.Confirmed(true), generation, s1)
            },
            currentSession = { s1 },
            consentHolder = holder,
        )

        val grant = holder.startConsentIntent()
        holder.notePendingEnable(grant, 1L)
        // A durable OFF applied at/after the grant is the strongest OFF evidence.
        val offSequence = runtime.nextSequence()
        assertTrue(runtime.mark(BbcWriteOutcome.Confirmed(false), offSequence, s1))
        assertTrue("precondition: the OFF is at/after the grant reason",
            offSequence >= grant)
        // A genuinely newer session's TRUE read corrects only the presentation.
        runtime.seedEffectFromPersistedRead(BbcRuntimePrefValue.TRUE, s2)
        assertEquals(BbcEffectStatus.ProvisionalRead(true), runtime.effectStatus.value)
        assertEquals("the durable mark stays OFF", false, runtime.appliedConfirmedValue())

        coordinator.submitConsentWrite(grant, 1L) {}
        testScheduler.advanceUntilIdle()

        assertEquals(
            "a newer Confirmed OFF must veto the consumer enable even when the " +
                "presentation shows a provisional TRUE read",
            emptyList<Boolean>(), commits,
        )
        assertEquals("no Confirmed may overwrite the OFF mark",
            BbcEffectStatus.ProvisionalRead(true), runtime.effectStatus.value)
    }

    /**
     * R6-02/S2-1 + TR-04: an UNAVAILABLE runtime is never evidence that the
     * effect is ON. With a Granted holder and a prior Confirmed(true), no enable
     * may be claimed from a failed read; the NEXT coherent FALSE read converges
     * exactly once.
     */
    @Test
    fun resyncWithUnavailableRuntime_doesNotClaimOn_thenCoherentFalseConvergesOnce() = runTest {
        var runtimeValue = BbcRuntimePrefValue.TRUE
        val setup = priorConfirmedTrueSetup { gen ->
            runtimeRead(gen, runtimeValue, enablePending = true)
        }
        setup.holder.onServiceGenerationChanged(2L)

        // 1) Coherent TRUE: the holder becomes Granted and the runtime vetoes.
        setup.coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals(BbcActivationConsentState.Granted, setup.holder.currentState())
        assertTrue(setup.commits.isEmpty())

        // 2) Unreadable runtime: never claim ON from a failed read.
        runtimeValue = BbcRuntimePrefValue.UNAVAILABLE
        setup.coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("a failed read may not drive an enable",
            emptyList<Boolean>(), setup.commits)

        // 3) Coherent FALSE: the owed enable converges exactly once.
        runtimeValue = BbcRuntimePrefValue.FALSE
        setup.coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(true), setup.commits)
    }

    /** Shared setup for the prior-Confirmed(true) resync cases above. */
    private class PriorConfirmedTrueSetup(
        val holder: BbcActivationConsentHolder,
        val runtime: BbcToggleRuntimeState,
        val coordinator: BbcToggleCoordinator,
        val commits: MutableList<Boolean>,
        val reads: AtomicInteger,
    )

    private fun TestScope.priorConfirmedTrueSetup(
        session: BbcConsentSessionIdentity? = null,
        read: (Long) -> BbcConsentAuthoritativeRead,
    ): PriorConfirmedTrueSetup {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val grant = holder.startConsentIntent()
        assertTrue(holder.markConsentWriteOutcome(
            BbcWriteOutcome.Confirmed(true), grant, 1L, consumerOwnsEnable = true,
        ))
        // A stamped scenario marks the stale ON on the PRIOR session so the
        // fresh read must correct it; unstamped keeps the legacy mark shape.
        val priorSession = session?.let {
            BbcConsentSessionIdentity(it.generation - 1, Any(), Any())
        }
        assertTrue(runtime.mark(
            BbcWriteOutcome.Confirmed(true), runtime.nextSequence(), priorSession,
        ))
        assertEquals("precondition: the stale ON is what used to veto",
            BbcEffectStatus.Confirmed(true), runtime.effectStatus.value)

        val commits = mutableListOf<Boolean>()
        val reads = AtomicInteger()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentRead = { gen ->
                reads.incrementAndGet()
                read(gen)
            },
            currentSession = { session },
            consentHolder = holder,
        )
        return PriorConfirmedTrueSetup(holder, runtime, coordinator, commits, reads)
    }

    /**
     * R6-02/S2-2: a Confirmed reply that outlives its session must be folded as
     * Unknown, attributed to the session that actually touched prefs. The new
     * session's resync must then be free to converge the owed enable.
     */
    @Test
    fun runtimeCommitOutcomeCarriesTouchedSession() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = true))
        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val s2 = BbcConsentSessionIdentity(2L, Any(), Any())
        var current: BbcConsentSessionIdentity = s1
        var rebindOnCommit = true
        val outcomes = mutableListOf<BbcWriteOutcome>()
        val commits = mutableListOf<Boolean>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            commitWithSession = { value, session ->
                // The synchronous commit really touches s1, then a rebind lands
                // before its reply is folded into the app state.
                if (rebindOnCommit) {
                    rebindOnCommit = false
                    current = s2
                    holder.onServiceGenerationChanged(2L)
                }
                commits.add(value)
                BbcRuntimeWriteResult(BbcWriteOutcome.Confirmed(value), session ?: s1)
            },
            io = dispatcher,
            consentRead = { gen -> runtimeRead(gen, BbcRuntimePrefValue.FALSE, session = s2) },
            currentSession = { current },
            consentHolder = holder,
        )

        coordinator.submit(true) { outcomes.add(it) }
        testScheduler.advanceUntilIdle()

        assertEquals("a Confirmed reply from a rebound session folds as Unknown",
            listOf<BbcWriteOutcome>(BbcWriteOutcome.Unknown), outcomes)
        assertEquals(BbcEffectStatus.Unknown, runtime.effectStatus.value)
        assertTrue("the applied mark remembers the session that actually touched prefs",
            s1 isSameSession runtime.appliedSession())

        // The stale Unknown is not a Confirmed(true) veto: the new session's
        // resync converges the still-owed enable.
        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("the owed enable converges on the new session",
            listOf(true, true), commits)
    }

    /**
     * R6-02/S2-3 + F3: an effect read that finishes after a rebind describes a
     * dead instance. It must not seed the rebuilt UI; the coordinator queues ONE
     * fresh read for the new session, which is the one that is folded.
     */
    @Test
    fun effectReadFromDeadSession_isNotFoldedAfterRebind() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(sequence = sequence)
        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val s2 = BbcConsentSessionIdentity(2L, Any(), Any())
        var current: BbcConsentSessionIdentity = s1
        var readValue = BbcRuntimePrefValue.TRUE
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reported = mutableListOf<BbcRuntimePrefValue>()
        var calls = 0
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { BbcWriteOutcome.Confirmed(it) }, io = dispatcher,
            currentSession = { current },
            effectRead = {
                calls++
                // Production samples the session at read START and stamps it.
                val captured = current
                if (calls == 1) {
                    entered.complete(Unit)
                    release.await()
                }
                BbcEffectReadResult(readValue, captured)
            },
            consentHolder = holder,
        )

        coordinator.submitEffectRead(onResult = { reported.add(it) })
        testScheduler.advanceUntilIdle()
        assertTrue(entered.isCompleted)

        // Rebind while the read is in flight: its value belongs to the dead one.
        current = s2
        readValue = BbcRuntimePrefValue.FALSE
        release.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals("the stale read is retried exactly once for the new session",
            2, calls)
        assertEquals("the dead read's caller gets an honest UNAVAILABLE; the " +
            "internal retry only converges state and delivers no second UI callback",
            listOf<BbcRuntimePrefValue>(BbcRuntimePrefValue.UNAVAILABLE), reported)
        assertEquals(BbcEffectStatus.ProvisionalRead(false), runtime.effectStatus.value)
    }

    /**
     * R6-02/F3 (R-03): the automatic re-read is bounded to ONE retry per
     * generation. A seam that keeps returning a dead identity must not spin the
     * consumer: exactly two calls (the original read plus one retry), then quiet.
     * Removing the generation bound makes this test non-terminating, which is
     * exactly the spin the bound prevents.
     */
    @Test
    fun effectReadRetry_isBoundedWhenSeamKeepsReturningDeadSession() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(sequence = sequence)
        val dead = BbcConsentSessionIdentity(1L, Any(), Any())
        val current = BbcConsentSessionIdentity(2L, Any(), Any())
        var calls = 0
        val reported = mutableListOf<BbcRuntimePrefValue>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { BbcWriteOutcome.Confirmed(it) }, io = dispatcher,
            currentSession = { current },
            effectRead = {
                calls++
                // R-03 hard cap: if the generation bound regresses, fail with a
                // plain assertion (calls == 2) instead of spinning forever. The
                // throw is folded to UNAVAILABLE by the coordinator, which ends
                // the retry loop; the calls assertion below is what fails.
                if (calls > 3) {
                    throw IllegalStateException(
                        "effect-read retry exceeded its generation bound: calls=$calls",
                    )
                }
                BbcEffectReadResult(BbcRuntimePrefValue.FALSE, dead)
            },
            consentHolder = holder,
        )

        coordinator.submitEffectRead(onResult = { reported.add(it) })
        testScheduler.advanceUntilIdle()

        assertEquals("one original read plus exactly one retry, then quiet", 2, calls)
        assertEquals("only the caller's read reports; the internal retry is silent",
            listOf<BbcRuntimePrefValue>(BbcRuntimePrefValue.UNAVAILABLE), reported)
        assertEquals("a dead read never seeds the effect axis",
            BbcEffectStatus.Provisional, runtime.effectStatus.value)
    }

    /**
     * R6-02/S2-3 (TR-05): a CONSENT read that finishes after a rebind must
     * neither fold its runtime into the effect axis nor drive the owed enable
     * from its marker. The new session's own read does both.
     *
     * R-05: the caller callback is sanitized too — a dead instance's raw
     * snapshot is never handed out; it receives a fail-closed result that
     * preserves only the read's generation.
     */
    @Test
    fun consentReadFromDeadSession_isNotFoldedAndDrivesNoEnable() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val s2 = BbcConsentSessionIdentity(2L, Any(), Any())
        var current: BbcConsentSessionIdentity = s1
        var readSession: BbcConsentSessionIdentity = s1
        var readPending = true
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val commits = mutableListOf<Boolean>()
        val reported = mutableListOf<BbcConsentAuthoritativeRead>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentRead = { gen ->
                entered.complete(Unit)
                release.await()
                runtimeRead(
                    gen, BbcRuntimePrefValue.FALSE,
                    enablePending = readPending, session = readSession,
                )
            },
            currentSession = { current },
            consentHolder = holder,
        )

        coordinator.submitConsentRead(onResult = { reported.add(it) })
        testScheduler.runCurrent()
        assertTrue(entered.isCompleted)

        current = s2
        holder.onServiceGenerationChanged(2L)
        release.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals("a dead session's runtime must not seed the effect axis",
            BbcEffectStatus.Provisional, runtime.effectStatus.value)
        assertTrue("a dead session's marker must not drive an enable", commits.isEmpty())
        val dead = reported.single()
        assertEquals("the sanitized callback keeps the read's generation",
            1L, dead.serviceGeneration)
        assertFalse("a dead snapshot is reported fail-closed", dead.coherent)
        assertEquals(BbcOptInValue.UNAVAILABLE, dead.optIn)
        assertEquals(BbcRuntimePrefValue.UNAVAILABLE, dead.runtime)
        assertNull("a dead session is not handed to the caller", dead.session)

        // The new session's own read folds (and the cleared marker enables none).
        readSession = s2
        readPending = false
        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals(BbcEffectStatus.ProvisionalRead(false), runtime.effectStatus.value)
        assertTrue(commits.isEmpty())
    }

    /**
     * O1: while a new bind's prefs are unresolved the full session identity is
     * still null, but its generation is already published. The F3 retry must
     * use that generation-only view, otherwise a dropped dead-session read is
     * never retried in this window.
     */
    @Test
    fun effectReadRetry_usesGenerationWhenSessionIdentityIsUnresolved() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(sequence = sequence)
        val dead = BbcConsentSessionIdentity(1L, Any(), Any())
        var calls = 0
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { BbcWriteOutcome.Confirmed(it) }, io = dispatcher,
            // The bind is published (generation known) but its prefs are not
            // resolved yet, so the full identity is still null.
            currentSession = { null },
            currentSessionGeneration = { 2L },
            effectRead = {
                calls++
                BbcEffectReadResult(BbcRuntimePrefValue.FALSE, dead)
            },
            consentHolder = holder,
        )

        coordinator.submitEffectRead()
        testScheduler.advanceUntilIdle()

        assertEquals("the generation-only view still bounds one retry", 2, calls)
    }

    /**
     * R5-04: a failed/incoherent rebind read must not consume the owed enable;
     * the NEXT fresh authoritative read converges it exactly once. No sleeps,
     * no polling — the read seam count is deterministic on the TestScheduler.
     */
    @Test
    fun failedResyncReadThenFreshRead_convergesOwedEnableExactlyOnce() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        val durable = ColdStartDurable()
        holder.resolve(durable.read(1L))
        val commits = mutableListOf<Boolean>()
        var reads = 0
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentCommitAt = { gen ->
                durable.optIn = true
                durable.pending = true
                BbcConsentWriteResult(BbcWriteOutcome.Unknown, gen)
            },
            consentRead = { gen ->
                reads++
                // First rebind read is an authoritative READ FAILURE: no value,
                // no marker, no authorization may be produced from it.
                if (reads == 1) BbcConsentDurableSnapshot.failClosed().forGeneration(gen)
                else durable.read(gen)
            },
            consentHolder = holder,
        )
        val h = harness(holder, coordinator)

        h.userToggle(false) // old Confirmed(false)
        testScheduler.advanceUntilIdle()
        h.userToggle(true)
        h.accept()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(false), commits)
        h.dispose()

        holder.onServiceGenerationChanged(2L)
        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("a failed read may not claim the owed enable", listOf(false), commits)
        assertFalse(holder.currentState() is BbcActivationConsentState.Granted)

        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("the next authoritative read converges exactly once",
            listOf(false, true), commits)
        assertTrue(holder.currentState() is BbcActivationConsentState.Granted)
        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(false, true), commits)
    }

    /**
     * R5-04: process death simulation. A brand-new holder has NO grant-attempt
     * record; with no marker it must never enable, and with a verified marker
     * it must converge exactly once even though no UI ever reopens.
     */
    @Test
    fun processDeathFreshHolder_markerAbsentNeverEnables_markerTrueEnablesOnce() = runTest {
        val sequence = AtomicLong(0L)
        val durable = ColdStartDurable()
        durable.optIn = true // durable opt-in survived the process death
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        assertEquals(BbcEffectStatus.Provisional, runtime.effectStatus.value)
        holder.onServiceGenerationChanged(7L)
        val commits = mutableListOf<Boolean>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentRead = { gen -> durable.read(gen) },
            consentHolder = holder,
        )

        // Marker absent: optin=true alone is NOT an owed enable.
        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals(BbcActivationConsentState.Granted, holder.currentState())
        assertTrue(commits.isEmpty())
        assertEquals(0L, holder.effectiveGrantSequence())

        // The daemon's marker appears on a genuinely fresh session: owed enable.
        durable.pending = true
        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("a verified marker drives exactly one enable", listOf(true), commits)
        repeat(2) {
            coordinator.submitConsentRead {}
            testScheduler.advanceUntilIdle()
        }
        assertEquals(listOf(true), commits)
    }

    /**
     * R5-04, holder level: an OFF recorded BEFORE the grant is the prior setting
     * and must not block a verified grant at the SAME generation; a NEWER OFF
     * must keep blocking after a rebind, and an unverified attempt promotes to
     * no reason at all.
     */
    @Test
    fun verifiedGrantAttempt_promotesReasonAndClearsOnlyOlderOffBlock() {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))

        val oldOff = holder.supersedeActiveIntent()
        val grant = holder.startConsentIntent()
        holder.notePendingEnable(grant, 1L)
        assertEquals("an unverified attempt is not a grant reason",
            0L, holder.effectiveGrantSequence())
        assertEquals("the OFF is OLDER than the later grant", true, oldOff < grant)

        // Fresh read verifies durable optin=true + marker: promote and unblock.
        holder.resolve(read(1L, optIn = BbcOptInValue.TRUE, enablePending = true))
        assertEquals(grant, holder.effectiveGrantSequence())
        assertTrue("an OFF OLDER than the verified grant may not block resync",
            holder.tryClaimResyncEnable(1L, grant, true, holder.nextIntentSequence()))
        assertTrue("the old OFF stayed older", oldOff < grant)

        // A genuinely newer OFF keeps winning after a rebind.
        val newerOff = holder.supersedeActiveIntent()
        assertTrue(newerOff > grant)
        holder.onServiceGenerationChanged(2L)
        holder.resolve(read(2L, optIn = BbcOptInValue.TRUE, enablePending = true))
        assertFalse("a newer OFF must still block the owed enable",
            holder.tryClaimResyncEnable(2L, grant, true, holder.nextIntentSequence()))
        assertEquals("promotion never fabricates a Confirmed grant",
            0L, holder.confirmedGrantSequence())

        // R5 review: a holder ALREADY Granted plus an INCOHERENT read that
        // optimistically reports optin=true + marker=true must NOT promote a
        // newer attempt or clear the OFF block. All-or-nothing: an incoherent
        // snapshot verifies nothing, so no "verified" grant may be derived from
        // it — the Granted state was inherited from cur.state, not this read.
        val beforeIncoherent = holder.effectiveGrantSequence()
        val olderOff = holder.supersedeActiveIntent() // fresh OFF block at gen 2
        val attemptAfterOff = holder.startConsentIntent()
        holder.notePendingEnable(attemptAfterOff, 2L)
        assertTrue(olderOff < attemptAfterOff)
        holder.resolve(
            read(2L, optIn = BbcOptInValue.TRUE, coherent = false, enablePending = true),
        )
        assertEquals("an incoherent read fabricates no verified grant",
            beforeIncoherent, holder.effectiveGrantSequence())
        assertFalse("an incoherent read may not clear the OFF block",
            holder.tryClaimResyncEnable(2L, attemptAfterOff, true, holder.nextIntentSequence()))
    }

    /**
     * Re-review P1-B, holder level: enable ownership is a (generation, sequence)
     * token — an old generation's Confirmed drive cannot block the new instance,
     * the new instance may claim only once, and a newer OFF keeps the block.
     */
    @Test
    fun resyncEnableOwnership_isGenerationScopedAndOncePerGeneration() {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val grant = holder.startConsentIntent()
        assertTrue(holder.markConsentWriteOutcome(
            BbcWriteOutcome.Confirmed(true), grant, 1L, consumerOwnsEnable = true,
        ))
        assertEquals(grant, holder.latestEnableDrivenSequence())
        assertTrue(holder.isEnableOwner(grant, 1L))
        assertFalse("no second enable in the granting generation",
            holder.tryClaimResyncEnable(1L, grant, true, holder.nextIntentSequence()))

        // Rebind: the gen-1 token is evidence for gen 1 only.
        holder.onServiceGenerationChanged(2L)
        holder.resolve(read(2L, optIn = BbcOptInValue.TRUE, enablePending = true))
        assertFalse("a dead generation's token is not ownership of gen 2",
            holder.isEnableOwner(grant, 2L))
        val claim = holder.nextIntentSequence()
        assertTrue("the owed enable is claimable once on the NEW generation",
            holder.tryClaimResyncEnable(2L, grant, true, claim))
        assertEquals(claim, holder.latestEnableDrivenSequence())
        assertTrue(holder.isEnableOwner(claim, 2L))
        assertFalse("the same generation cannot claim twice",
            holder.tryClaimResyncEnable(2L, grant, true, holder.nextIntentSequence()))

        // A newer OFF at gen 3 still wins over the owed marker.
        holder.onServiceGenerationChanged(3L)
        holder.resolve(read(3L, optIn = BbcOptInValue.TRUE, enablePending = true))
        holder.supersedeActiveIntent()
        assertFalse("a newer OFF at the new generation blocks the resync",
            holder.tryClaimResyncEnable(3L, grant, true, holder.nextIntentSequence()))
    }

    /**
     * Re-review P1-B OFF guard: the generation-scoped ownership re-arm must not
     * weaken the newer-OFF rule. A fresh OFF at gen2 installs a higher abandon
     * sequence and blocks that generation's resync even though the durable
     * marker still reads true and the effect axis is still Unknown.
     */
    @Test
    fun newerOffAfterRebind_blocksOwedResyncEnable() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val commits = mutableListOf<Boolean>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Unknown },
            io = dispatcher,
            consentCommitAt = { gen -> BbcConsentWriteResult(BbcWriteOutcome.Confirmed(true), gen) },
            consentRead = { gen ->
                read(gen, optIn = BbcOptInValue.TRUE, runtime = false, enablePending = true)
            },
            consentHolder = holder,
        )
        val h = harness(holder, coordinator)
        h.userToggle(true)
        h.accept()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(true), commits) // gen1 enable, Unknown
        h.dispose()

        holder.onServiceGenerationChanged(2L)
        // The user turns OFF in the NEW generation: app-scoped abandon + block.
        holder.supersedeActiveIntent()
        assertTrue(holder.latestAbandonSequence() > holder.confirmedGrantSequence())

        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("a newer OFF at gen2 must block the owed enable", listOf(true), commits)
    }

    /** A newer OFF after a grant wins: the resync must not re-enable the effect. */
    @Test
    fun newerOffAfterGrant_suppressesResyncDrivenEnable() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = true, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = BbcOptInValue.TRUE, runtime = true))
        val commits = mutableListOf<Boolean>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentCommitAt = { generation -> BbcConsentWriteResult(BbcWriteOutcome.Unknown, generation) },
            consentRead = { generation -> read(generation, optIn = BbcOptInValue.TRUE, runtime = true) },
            consentHolder = holder,
        )

        // The user's OFF supersedes the grant in the shared sequence domain.
        holder.supersedeActiveIntent()
        coordinator.submit(runtime.nextSequence(), false) {}
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(false), commits)

        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertEquals("a newer OFF must never be overridden by a resync enable",
            listOf(false), commits)
        assertEquals(BbcActivationConsentState.Granted, holder.currentState())
    }

    /**
     * FINAL RACE (grant path): the TEST-ONLY seam parks the consumer right after
     * the enable was minted AND ADMITTED to the same-axis slot (the seam runs
     * after admission, outside the writer lock). Production's atomic submit mints the OFF at
     * submission time on the shared counter, so the OFF recorded here is
     * strictly NEWER than the enable: it must win the slot/fence and be the
     * only runtime commit. (The original test's older-explicit-sequence premise
     * is no longer expressible through the production API; see inline comment.)
     */
    @Test
    fun consumerEnableCannotDisplaceOffEnqueuedAfterEffectSequenceMint() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val commits = Collections.synchronizedList(mutableListOf<Boolean>())

        val minted = CompletableDeferred<Long>()
        val release = CompletableDeferred<Unit>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentCommitAt = { gen -> BbcConsentWriteResult(BbcWriteOutcome.Confirmed(true), gen) },
            consentRead = { gen -> read(gen, false) },
            consentHolder = holder,
        )
        coordinator.effectSequenceMintHook = { effectSequence ->
            minted.complete(effectSequence)
            release.await()
        }

        val grant = holder.startConsentIntent() // AUTHORISATION sequence
        coordinator.submitConsentWrite(grant, 1L) {}

        testScheduler.advanceUntilIdle() // consumer parks in the post-admission seam
        assertTrue("the consumer must be paused after the mint", minted.isCompleted)

        // The old premise ("OFF enqueued with an explicit sequence OLDER than
        // the enable") is not expressible through the production API: atomic
        // submit(value, onResult) mints at SUBMISSION time from the shared
        // counter, so an OFF submitted after the mint is strictly newer. Assert
        // the reachable invariant instead: the newer OFF wins the slot/fence and
        // is the ONLY runtime commit; the enable must not displace it.
        holder.supersedeActiveIntent()
        runtime.noteLatestUserIntent(false)
        val offSequence = coordinator.submit(false) {}
        assertTrue("the OFF must be enqueued after the effect-sequence mint",
            offSequence > minted.getCompleted())
        release.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals("the OFF must be the only runtime commit", listOf(false), commits)
        assertEquals(false, runtime.confirmedOrUnknown)
        // With the atomic submit the OFF's own Confirmed mark acknowledges its
        // intent at the SAME sequence, so latestIntentProjectedValue() is null
        // (the old "newer intent over a stale OFF commit" premise is gone). The
        // single UI projection still renders UNCHECKED from Confirmed(false).
        assertNull("a confirmed OFF acknowledges its own atomic intent",
            runtime.latestIntentProjectedValue())
        assertEquals(false, bbcToggleUiProjection(
            holder.currentState(), runtime.effectStatus.value,
            runtime.latestIntentProjectedValue(),
        ).checked)
        assertEquals(BbcEffectStatus.Confirmed(false), runtime.effectStatus.value)
    }

    /**
     * FINAL RACE (resync path): same post-admission pause, but the enable is
     * claimed by a cold-start resync instead of a Confirmed grant. The OFF
     * recorded inside the test-only pause must stay the single runtime commit.
     */
    @Test
    fun resyncEnableCannotDisplaceOffEnqueuedAfterEffectSequenceMint() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val grant = holder.startConsentIntent()
        assertTrue(holder.markConsentWriteOutcome(
            BbcWriteOutcome.Confirmed(true), grant, 1L, consumerOwnsEnable = true,
        ))
        holder.onServiceGenerationChanged(2L) // new instance still owes the enable
        holder.resolve(read(2L, optIn = BbcOptInValue.TRUE, enablePending = true))

        val commits = Collections.synchronizedList(mutableListOf<Boolean>())
        val minted = CompletableDeferred<Long>()
        val release = CompletableDeferred<Unit>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentRead = { gen -> read(gen, optIn = BbcOptInValue.TRUE, enablePending = true) },
            consentHolder = holder,
        )
        coordinator.effectSequenceMintHook = { effectSequence ->
            minted.complete(effectSequence)
            release.await()
        }

        coordinator.submitConsentRead {}

        testScheduler.advanceUntilIdle()
        assertTrue("the consumer must be paused after the mint", minted.isCompleted)

        // Production submits OFF atomically (mint at submission time on the
        // shared counter), so the old "OFF enqueued with an older explicit
        // sequence" premise cannot be expressed here. An OFF recorded inside the
        // mint hook is strictly NEWER than the parked enable: it wins the slot
        // and the pre-commit fence and is the only runtime commit.
        holder.supersedeActiveIntent() // OFF also blocks this generation's resync
        runtime.noteLatestUserIntent(false)
        val offSequence = coordinator.submit(false) {}
        assertTrue("the OFF must be enqueued after the effect-sequence mint",
            offSequence > minted.getCompleted())
        release.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals("the OFF must be the only runtime commit", listOf(false), commits)
        assertEquals(false, runtime.confirmedOrUnknown)
        // Atomic submit pairs the OFF intent with its commit sequence, so a
        // Confirmed(false) mark clears the pending intent (null, not false).
        // The one UI projection still resolves to UNCHECKED via Confirmed(false).
        assertNull("a confirmed OFF acknowledges its own atomic intent",
            runtime.latestIntentProjectedValue())
        assertEquals(false, bbcToggleUiProjection(
            holder.currentState(), runtime.effectStatus.value,
            runtime.latestIntentProjectedValue(),
        ).checked)
        assertEquals(BbcEffectStatus.Confirmed(false), runtime.effectStatus.value)
    }

    /**
     * Rebase review counterexample 2: a resync read that returns WITHOUT
     * enqueueing an enable must not mint from the shared intent counter. The
     * old mint-above-the-early-returns raised latestSequence() past an OFF that
     * was already queued at a lower sequence; the #81 pre-commit fence then
     * dropped that OFF. The OFF is submitted while the authoritative read is
     * parked and must be the only runtime commit.
     */
    @Test
    fun nonEnqueueingResyncRead_doesNotBurnSequenceOrDropQueuedOff() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val commits = Collections.synchronizedList(mutableListOf<Boolean>())
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentRead = { gen ->
                entered.complete(Unit)
                release.await()
                read(gen, BbcOptInValue.TRUE, runtime = false, enablePending = false)
            },
            consentHolder = holder,
        )

        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertTrue("the authoritative read must be parked", entered.isCompleted)

        val offSequence = coordinator.submit(false) {}
        release.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals("a no-op resync must not drop the OFF queued during the read",
            listOf(false), commits)
        assertEquals("no non-enqueueing bookkeeping mint may advance the fence",
            offSequence, runtime.latestSequence())
        assertEquals(BbcEffectStatus.Confirmed(false), runtime.effectStatus.value)
    }

    /**
     * Deterministic rotation: ONE virtual TestScheduler drives the app IO
     * consumer AND both UI collectors. `commits` is synchronized, and the
     * completion barrier is the FULL effect pipeline — `effectStatus` is
     * published by `state.mark()` after its atomic state update, not by the
     * raw commit list. No real thread spin / no happens-before race remains.
     */
    @Test
    fun rotationDuringBlockedConsentWrite_convergesWithExactlyOneEffectToggle() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val effectConfirmed = CompletableDeferred<Unit>()
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        try {
            val holder = BbcActivationConsentHolder()
            holder.onServiceGenerationChanged(1L)
            holder.resolve(read(1L, optIn = false))
            val commits = Collections.synchronizedList(mutableListOf<Boolean>())
            val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = holder.sequence)
            val coordinator = BbcToggleCoordinator(
                scope = appScope, state = runtime,
                commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) }, io = dispatcher,
                consentCommit = {
                    entered.complete(Unit)
                    release.await()
                    BbcWriteOutcome.Confirmed(true)
                },
                consentHolder = holder,
            )
            // Barrier tied to the published mark, not to the commit seam.
            val effectObserver = launch(dispatcher) {
                runtime.effectStatus.first { it == BbcEffectStatus.Confirmed(true) }
                effectConfirmed.complete(Unit)
            }
            val a = BbcConsentTestHarness(holder, coordinator, dispatcher)

            // Fresh install: first tap is durable runtime OFF.
            a.userToggle(false)
            withTimeout(5_000L) { testScheduler.advanceUntilIdle() }
            commits.clear() // below we count only the ENABLE handoff

            a.userToggle(true) // first ON -> consent dialog
            a.accept()         // enqueue consent write; A's callback will be dropped
            withTimeout(5_000L) { testScheduler.advanceUntilIdle() }
            assertTrue("the consent commit must be blocked before rotation", entered.isCompleted)
            a.dispose()        // rotation: UI-only teardown; the commit survives
            assertFalse("a disposed UI must be dead", a.alive)

            // Rebuilt Activity shares only the app-scoped holder/coordinator.
            val b = BbcConsentTestHarness(holder, coordinator, dispatcher)
            b.seedFromHolder() // still NotGranted while the consent write is blocked
            assertEquals(0, b.toggleCalls.size)

            release.complete(Unit)
            withTimeout(5_000L) { testScheduler.advanceUntilIdle() }
            withTimeout(5_000L) { effectConfirmed.await() }

            assertEquals(BbcActivationConsentState.Granted, holder.currentState())
            assertEquals("rebuilt UI must agree with the effect instead of showing a false ON",
                true, b.lastSettledChecked)
            assertEquals("exactly one effect toggle across the rotation", listOf(true), b.toggleCalls)
            assertEquals("exactly one effect enable commit", listOf(true), commits)
            assertEquals(true, runtime.confirmedOrUnknown)
            assertEquals("the dead UI must never dispatch the enable", listOf(false), a.toggleCalls)
            assertEquals("granted install must not re-ask after reopen", 0, b.dialogsShown.size)
            b.dispose()
            effectObserver.cancel()
        } finally {
            appScope.cancel()
        }
    }

    /**
     * Same deterministic virtual-time model as the rotation test above: the
     * old consent write is parked on a CompletableDeferred, and the post-release
     * barrier waits for the published `Confirmed(true)` effect mark before any
     * UI assertion. No real-thread scheduling remains in this test.
     */
    @Test
    fun rotationThenReopenedDialog_doesNotDoubleToggle_thePendingEnable() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val effectConfirmed = CompletableDeferred<Unit>()
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        try {
            val holder = BbcActivationConsentHolder()
            holder.onServiceGenerationChanged(1L)
            holder.resolve(read(1L, optIn = false))
            val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = holder.sequence)
            val coordinator = BbcToggleCoordinator(
                scope = appScope, state = runtime,
                commit = { BbcWriteOutcome.Confirmed(it) }, io = dispatcher,
                consentCommit = {
                    entered.complete(Unit)
                    release.await()
                    BbcWriteOutcome.Confirmed(true)
                },
                consentHolder = holder,
            )
            val effectObserver = launch(dispatcher) {
                runtime.effectStatus.first { it == BbcEffectStatus.Confirmed(true) }
                effectConfirmed.complete(Unit)
            }
            val a = BbcConsentTestHarness(holder, coordinator, dispatcher)
            a.userToggle(true)
            a.accept()
            withTimeout(5_000L) { testScheduler.advanceUntilIdle() }
            assertTrue("the consent commit must be blocked before rotation", entered.isCompleted)
            a.dispose()

            val b = BbcConsentTestHarness(holder, coordinator, dispatcher)
            b.seedFromHolder()
            b.userToggle(true) // a NEW dialog is pending before the old write lands
            assertEquals(1, b.dialogsShown.size)

            release.complete(Unit)
            withTimeout(5_000L) { testScheduler.advanceUntilIdle() }
            withTimeout(5_000L) { effectConfirmed.await() }
            assertEquals("a pending dialog must suppress the replay", 0, b.toggleCalls.size)

            b.cancel() // OFF-wins invalidates the stale enable intent
            assertEquals(0, b.toggleCalls.size)
            assertEquals(BbcActivationConsentState.Granted, holder.currentState())

            b.userToggle(true) // Granted: this one explicit tap is the single effect intent
            assertEquals(listOf(true), b.toggleCalls)
            b.dispose()
            effectObserver.cancel()
        } finally {
            appScope.cancel()
        }
    }

    // ---- PR #90 review: ONE UI projection / authorization parity -------------

    private fun TestScope.coordinatorWithEffect(
        holder: BbcActivationConsentHolder,
        confirmedEffect: Boolean,
    ): BbcToggleCoordinator {
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = holder.sequence)
        assertTrue(runtime.mark(BbcWriteOutcome.Confirmed(confirmedEffect), 1L))
        val appScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        return BbcToggleCoordinator(
            scope = appScope,
            state = runtime,
            commit = { BbcWriteOutcome.Confirmed(it) },
            io = StandardTestDispatcher(testScheduler),
            consentCommit = { BbcWriteOutcome.Unknown },
            consentHolder = holder,
        )
    }

    @Test
    fun coldStartOptInTrueWithRuntimeFalse_rendersUnchecked() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = BbcOptInValue.TRUE, runtime = false))
        assertEquals(BbcActivationConsentState.Granted, holder.currentState())
        assertNull("authorization must never fabricate a checkbox value",
            holder.currentState().toggleUi().checked)

        val h = harness(holder, coordinatorWithEffect(holder, confirmedEffect = false))
        testScheduler.advanceUntilIdle()
        assertEquals("consent=true + runtime=false must render UNCHECKED", false, h.lastSettledChecked)
        assertEquals(0, h.toggleCalls.size)
        h.dispose()

        // Even with no effect mark at all (Provisional), a grant alone must not
        // fabricate ON: the neutral seed leaves the box unchecked.
        val h2 = harness(holder, newCoordinator(holder, { BbcWriteOutcome.Unknown }))
        testScheduler.advanceUntilIdle()
        assertEquals(false, h2.lastSettledChecked)
        h2.dispose()
    }

    @Test
    fun grantedEmissionAfterConfirmedFalse_doesNotRecheckTheBox() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false)) // NotGranted, effect OFF
        val h = harness(holder, coordinatorWithEffect(holder, confirmedEffect = false))
        testScheduler.advanceUntilIdle()
        assertEquals(false, h.lastSettledChecked)

        // A rebind/resync finds durable opt-in=true. The newer authorization is
        // Granted, but the confirmed effect is still OFF: OFF wins.
        holder.resolve(read(1L, optIn = BbcOptInValue.TRUE, runtime = false))
        testScheduler.advanceUntilIdle()
        assertEquals(BbcActivationConsentState.Granted, holder.currentState())
        assertEquals(false, h.lastSettledChecked)
        assertEquals("Granted authorization must not dispatch an effect by itself", 0, h.toggleCalls.size)
        h.dispose()
    }

    /**
     * PR #90 P1-3: a rebuilt View must NOT flip a user's in-flight OFF back ON.
     * The effect axis replays Confirmed(true) to the new per-View locals while
     * the OFF commit has not landed. Only the APP-SCOPED latest intent (recorded
     * at coordinator submit) can keep the box OFF — including after an Unknown
     * outcome, which is not an acknowledgement.
     */
    @Test
    fun rebuildDuringInFlightOff_keepsUserOffAfterReplayAndUnknown() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = true)) // Granted; OFF needs no consent
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = holder.sequence)
        val inheritedSeq = runtime.nextSequence() // reserve the inherited mark's sequence
        assertTrue("seed the inherited effect ON", runtime.mark(BbcWriteOutcome.Confirmed(true), inheritedSeq))
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val outcome = CompletableDeferred<BbcWriteOutcome>()
        val coordinator = BbcToggleCoordinator(
            scope = appScope,
            state = runtime,
            commit = { outcome.await() }, // in flight until released below
            io = dispatcher,
            consentCommit = { BbcWriteOutcome.Unknown },
            consentHolder = holder,
        )

        val a = BbcConsentTestHarness(holder, coordinator, dispatcher)
        testScheduler.advanceUntilIdle()
        assertEquals(true, a.lastSettledChecked) // Confirmed(true) replay

        // Tap OFF: intent is recorded app-scoped; the commit blocks.
        a.userToggle(false)
        testScheduler.advanceUntilIdle()
        assertEquals(false, a.lastSettledChecked)

        // Rebuild the View BEFORE the OFF result lands. Its per-View locals are
        // fresh (pendingIntentChecked = null) but the app-scoped intent survives.
        val b = BbcConsentTestHarness(holder, coordinator, dispatcher)
        b.seedFromHolder()
        testScheduler.advanceUntilIdle()
        assertEquals("a rebuilt View must keep the in-flight OFF", false, b.lastSettledChecked)
        assertEquals("the old View must also stay OFF", false, a.lastSettledChecked)

        // A stale/inherited Confirmed(true) replay cannot supersede the newer
        // OFF intent (its sequence is older, so the fence drops it).
        assertFalse(runtime.mark(BbcWriteOutcome.Confirmed(true), inheritedSeq))
        testScheduler.advanceUntilIdle()
        assertEquals(false, b.lastSettledChecked)

        // The OFF commit reports Unknown: the user's last intent still wins.
        outcome.complete(BbcWriteOutcome.Unknown)
        testScheduler.advanceUntilIdle()
        assertEquals("Unknown must not revert to the stale Confirmed ON", false, b.lastSettledChecked)
        assertEquals(false, a.lastSettledChecked)
        a.dispose()
        b.dispose()
    }

    /**
     * P1-A counterexample 1: the newest OFF tap must be what the checkbox
     * renders, even while an older ON intent is still projected app-scoped
     * because its commit is blocked in the single writer.
     */
    @Test
    fun newestOffTapWinsOverStillProjectedOlderOnIntent() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = true)) // Granted: no consent dialog on ON
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = holder.sequence)
        val confirmedSeq = runtime.nextSequence()
        assertTrue(runtime.mark(BbcWriteOutcome.Confirmed(false), confirmedSeq))
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val blocked = CompletableDeferred<BbcWriteOutcome>()
        val coordinator = BbcToggleCoordinator(
            scope = appScope,
            state = runtime,
            commit = { blocked.await() }, // ON enters the writer and parks here
            io = dispatcher,
            consentCommit = { BbcWriteOutcome.Unknown },
            consentHolder = holder,
        )
        val h = BbcConsentTestHarness(holder, coordinator, dispatcher)
        testScheduler.advanceUntilIdle()
        assertEquals(false, h.lastSettledChecked)

        h.userToggle(true) // ON@seq2: submitted, but the commit is blocked
        testScheduler.advanceUntilIdle()
        assertEquals(true, h.lastSettledChecked)
        assertEquals(0, h.dialogsShown.size)

        h.userToggle(false) // OFF@seq3 must be authoritative at render time
        testScheduler.advanceUntilIdle()
        assertEquals("the newest tap must not be rendered with the previous intent",
            false, h.lastSettledChecked)
        assertEquals(listOf(true, false), h.toggleCalls)

        blocked.complete(BbcWriteOutcome.Unknown)
        testScheduler.advanceUntilIdle()
        assertEquals(false, h.lastSettledChecked)
        h.dispose()
    }

    /**
     * P1-A counterexample 2: after the user accepts the dialog, the checkbox
     * must immediately show the chosen ON, not the older app-scoped OFF intent
     * left behind by the blocked preceding tap.
     */
    @Test
    fun acceptRendersChosenOnOverStaleProjectedOff() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        // An Unknown fence demands consent on ON but keeps the config gate open
        // (R5-02 closes it only for NotGranted), so the inherited confirmed ON
        // is still projectable while the dialog is being tested.
        holder.markConsentWriteOutcome(BbcWriteOutcome.Unknown, 1L, 1L)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = holder.sequence)
        val inherited = runtime.nextSequence()
        assertTrue(runtime.mark(BbcWriteOutcome.Confirmed(true), inherited))
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val blocked = CompletableDeferred<BbcWriteOutcome>()
        val coordinator = BbcToggleCoordinator(
            scope = appScope,
            state = runtime,
            commit = { blocked.await() }, // OFF's commit is still in flight
            io = dispatcher,
            consentCommit = { BbcWriteOutcome.Confirmed(true) },
            consentHolder = holder,
        )
        val h = BbcConsentTestHarness(holder, coordinator, dispatcher)
        testScheduler.advanceUntilIdle()
        assertEquals(true, h.lastSettledChecked) // inherited Confirmed(true)

        h.userToggle(false) // OFF@seq2 blocked in the writer
        testScheduler.advanceUntilIdle()
        assertEquals(false, h.lastSettledChecked)

        h.userToggle(true)
        assertEquals(1, h.dialogsShown.size)
        h.accept() // user just chose ON; the stale OFF must not repaint the box
        assertEquals("accept must render the user's ON immediately",
            true, h.lastSettledChecked)
        // Release the blocked OFF commit so the queued consent write can land;
        // neither it nor its Unknown outcome may undo the chosen ON.
        blocked.complete(BbcWriteOutcome.Unknown)
        testScheduler.advanceUntilIdle()
        assertEquals(true, h.lastSettledChecked)
        assertEquals(listOf(false, true), h.toggleCalls)
        assertEquals(BbcActivationConsentState.Granted, holder.currentState())
        h.dispose()
    }

    /**
     * P1-A cancel case, updated by R6-01/S1-7: cancel restores with ZERO effect
     * writes, but it must NOT mask a still-projected OFF with an invented ON.
     * The app-scoped OFF intent is the only evidence of a write that may still
     * be queued; dropping it (the old behavior) let a later effect emission
     * repaint ON over a durable OFF. An async effect emission must therefore
     * keep the OFF projection, and no effect write may be issued.
     */
    @Test
    fun cancelKeepsQueuedOffProjectionInsteadOfInventingOnRestore() = runTest {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        // Unknown fence: ON still asks consent, but the config gate stays open
        // so an inherited Confirmed(true) is a legitimate pre-dialog value.
        holder.markConsentWriteOutcome(BbcWriteOutcome.Unknown, 1L, 1L)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = holder.sequence)
        val inherited = runtime.nextSequence()
        assertTrue(runtime.mark(BbcWriteOutcome.Confirmed(true), inherited))
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { BbcWriteOutcome.Confirmed(it) }, io = dispatcher,
            consentCommit = { BbcWriteOutcome.Unknown }, consentHolder = holder,
        )
        val h = BbcConsentTestHarness(holder, coordinator, dispatcher)
        testScheduler.advanceUntilIdle()
        assertEquals(true, h.lastSettledChecked)

        // A dead UI's older OFF intent is still app-scoped/projected.
        runtime.noteToggleIntent(inherited + 1L, false)
        h.userToggle(true) // opens the dialog; the box still shows the pre-dialog ON
        assertEquals(true, h.lastSettledChecked)

        h.cancel()
        assertEquals("cancel must keep projecting the queued OFF", false, h.lastSettledChecked)
        assertEquals(0, h.toggleCalls.size)

        // An async effect emission re-renders: it must not settle an invented ON.
        assertTrue(runtime.mark(BbcWriteOutcome.Unknown))
        testScheduler.advanceUntilIdle()
        assertEquals("cancel may not mask the OFF projection with a stale ON",
            false, h.lastSettledChecked)
        assertEquals(0, h.toggleCalls.size)
        h.dispose()
    }

    @Test
    fun projection_pendingIntentWins_thenConfirmedEffect_thenNeutral() {
        assertEquals(
            "an unacknowledged user intent wins over a stale confirmed OFF",
            true,
            bbcToggleUiProjection(BbcActivationConsentState.Granted, BbcEffectStatus.Confirmed(false), true).checked,
        )
        // P1-3 explicit directions: a pending OFF must beat a Confirmed ON,
        // and a pending intent must beat both Provisional and Unknown effects.
        assertEquals(
            "a pending OFF wins over a replayed Confirmed ON",
            false,
            bbcToggleUiProjection(BbcActivationConsentState.Granted, BbcEffectStatus.Confirmed(true), false).checked,
        )
        assertEquals(true, bbcToggleUiProjection(
            BbcActivationConsentState.Granted, BbcEffectStatus.Provisional, true,
        ).checked)
        assertEquals(false, bbcToggleUiProjection(
            BbcActivationConsentState.Granted, BbcEffectStatus.Provisional, false,
        ).checked)
        assertEquals(true, bbcToggleUiProjection(
            BbcActivationConsentState.Granted, BbcEffectStatus.Unknown, true,
        ).checked)
        assertEquals(false, bbcToggleUiProjection(
            BbcActivationConsentState.Granted, BbcEffectStatus.Unknown, false,
        ).checked)
        assertEquals(
            false,
            bbcToggleUiProjection(BbcActivationConsentState.Granted, BbcEffectStatus.Confirmed(false), null).checked,
        )
        val initializing = bbcToggleUiProjection(
            BbcActivationConsentState.Initializing, BbcEffectStatus.Provisional, null,
        )
        assertNull(initializing.checked)
        assertTrue(initializing.neutral)
        val unknown = bbcToggleUiProjection(
            BbcActivationConsentState.Granted, BbcEffectStatus.Unknown, null,
        )
        assertNull("an unknown effect supplies no checkbox value", unknown.checked)
        assertTrue(unknown.neutral)
    }

    @Test
    fun explicitFalseOptIn_deniesEvenWithConfirmedLegacyMarker() {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.markInstallClassificationConfirmed(1L)
        holder.resolve(
            read(
                1L, optIn = BbcOptInValue.FALSE,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = true, runtime = true,
            ),
        )
        assertEquals("explicit opt-out wins exactly like the Hook gate",
            BbcActivationConsentState.NotGranted, holder.currentState())
        assertTrue(holder.currentState().requiresConsentFor(true))
    }

    @Test
    fun unreadableAuthoritativeSnapshot_neverAuthorizesLegacy() {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.markInstallClassificationConfirmed(1L)
        holder.resolve(
            read(
                1L, optIn = BbcOptInValue.UNAVAILABLE,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = true, runtime = true, coherent = false,
            ),
        )
        assertEquals(BbcActivationConsentState.Initializing, holder.currentState())
        assertTrue(holder.currentState().requiresConsentFor(true))

        // A same-generation read cannot lift the durable Unknown fence either.
        holder.markConsentWriteOutcome(BbcWriteOutcome.Unknown, 1L, 1L)
        holder.resolve(
            read(
                1L, optIn = BbcOptInValue.UNAVAILABLE,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = true, runtime = true, coherent = false,
            ),
        )
        assertEquals(BbcActivationConsentState.Unknown, holder.currentState())
    }

    @Test
    fun legacyRequiresClassificationConfirmedForTheGeneration() {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        val legacyRead = read(
            1L, optIn = BbcOptInValue.ABSENT,
            classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
            migrated = true, runtime = false,
        )
        holder.resolve(legacyRead)
        assertEquals("an unconfirmed read must stay retryable/neutral",
            BbcActivationConsentState.Initializing, holder.currentState())
        assertTrue(holder.currentState().requiresConsentFor(true))

        holder.markInstallClassificationConfirmed(1L)
        holder.resolve(legacyRead)
        assertEquals(BbcActivationConsentState.Legacy(false), holder.currentState())
        assertEquals(false, holder.currentState().toggleUi().checked)
        assertFalse(holder.currentState().requiresConsentFor(true))
    }

    // --- R6-01 / S1-1..S1-6: allocator vs admission, one writer critical section ---

    /**
     * S1-1: opening a consent dialog mints an ALLOCATOR sequence; it must not
     * fence an already admitted user OFF. The old fence used the shared
     * allocator, so this OFF was silently discarded and a stale grant's marker
     * survived. The OFF must be the only runtime commit and clear the marker.
     */
    @Test
    fun explicitOffThenOnDialogCancel_releasedStaleGrantNeverEnables() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = true, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        // Authorization Unknown: the next ON asks for consent.
        val unknownSeq = holder.nextIntentSequence()
        holder.markConsentWriteOutcome(BbcWriteOutcome.Unknown, unknownSeq, 1L)
        val commits = Collections.synchronizedList(mutableListOf<Boolean>())
        // TEST PROXY for the APP-ONLY durable enable-pending marker: the
        // framework-free harness has no real prefs store, so this local models
        // the marker's transitions (the grant commit writes optin+marker,
        // every runtime commit clears it in the same edit). It is NOT evidence
        // that the OFF callback ran; [h.toggleOutcomes] asserts that
        // separately. A real prefs-backed assertion lives in the durability
        // tests, not here.
        var durableEnablePendingMarker = true
        val grantOutcomes = Collections.synchronizedList(mutableListOf<BbcWriteOutcome>())
        val commitEntered = CompletableDeferred<Unit>()
        val releaseCommit = CompletableDeferred<Unit>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value ->
                if (!value) durableEnablePendingMarker = false
                commits.add(value)
                BbcWriteOutcome.Confirmed(value)
            },
            io = dispatcher,
            consentCommitAt = { generation ->
                commitEntered.complete(Unit)
                releaseCommit.await()
                durableEnablePendingMarker = true // the grant commit wrote optin+marker
                BbcConsentWriteResult(BbcWriteOutcome.Confirmed(true), generation)
            },
            consentHolder = holder,
        )
        val h = harness(holder, coordinator)
        testScheduler.advanceUntilIdle()

        val grant = holder.startConsentIntent()
        assertEquals(BbcWorkEnqueue.Accepted,
            coordinator.submitConsentWrite(grant, 1L) { grantOutcomes.add(it) })
        testScheduler.advanceUntilIdle()
        assertTrue("the old grant write must be in flight", commitEntered.isCompleted)

        h.explicitOff() // durable OFF admitted behind the in-flight grant
        h.userToggle(true) // ON tap opens the consent dialog
        assertEquals(1, h.dialogsShown.size)
        h.cancel() // back/outside: zero writes

        releaseCommit.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals("the admitted OFF must be the only runtime commit", listOf(false), commits)
        assertFalse("the OFF commit must clear the enable-pending marker",
            durableEnablePendingMarker)
        assertEquals(false, runtime.confirmedOrUnknown)
        assertEquals("the UI must not keep a fake ON", false, h.lastSettledChecked)
        assertTrue("the cancelled grant must never report Confirmed: $grantOutcomes",
            grantOutcomes.none { it is BbcWriteOutcome.Confirmed })
        assertEquals("the OFF callback must fire exactly once",
            listOf<BbcWriteOutcome>(BbcWriteOutcome.Confirmed(false)), h.toggleOutcomes)
        h.dispose()
    }

    /**
     * S1-1/S1-2: same dialog dance, but the released grant write replies
     * Unknown (it may still have landed durably). Cancel models the shared
     * back/outside/show-failure path. The queued OFF must still commit.
     */
    @Test
    fun explicitOffThenOnDialogConsentUnknown_releasedWriteNeverEnables() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = true, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        val unknownSeq = holder.nextIntentSequence()
        holder.markConsentWriteOutcome(BbcWriteOutcome.Unknown, unknownSeq, 1L)
        val commits = Collections.synchronizedList(mutableListOf<Boolean>())
        // TEST PROXY for the APP-ONLY durable marker (no real prefs in the JVM
        // harness); see the cancel test above.
        var durableEnablePendingMarker = true
        val grantOutcomes = Collections.synchronizedList(mutableListOf<BbcWriteOutcome>())
        val commitEntered = CompletableDeferred<Unit>()
        val releaseCommit = CompletableDeferred<Unit>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value ->
                if (!value) durableEnablePendingMarker = false
                commits.add(value)
                BbcWriteOutcome.Confirmed(value)
            },
            io = dispatcher,
            consentCommitAt = { generation ->
                commitEntered.complete(Unit)
                releaseCommit.await()
                // The commit may have landed even though the reply is Unknown.
                durableEnablePendingMarker = true
                BbcConsentWriteResult(BbcWriteOutcome.Unknown, generation)
            },
            consentHolder = holder,
        )
        val h = harness(holder, coordinator)
        testScheduler.advanceUntilIdle()

        val grant = holder.startConsentIntent()
        coordinator.submitConsentWrite(grant, 1L) { grantOutcomes.add(it) }
        testScheduler.advanceUntilIdle()
        assertTrue(commitEntered.isCompleted)

        h.explicitOff()
        h.userToggle(true)
        h.cancel() // back/outside/show-failure share this callback

        releaseCommit.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals("the admitted OFF must be the only runtime commit", listOf(false), commits)
        assertFalse("the OFF commit must clear the enable-pending marker",
            durableEnablePendingMarker)
        assertEquals(false, runtime.confirmedOrUnknown)
        assertEquals(false, h.lastSettledChecked)
        assertTrue("the cancelled grant must never report Confirmed: $grantOutcomes",
            grantOutcomes.none { it is BbcWriteOutcome.Confirmed })
        assertEquals("the OFF callback must fire exactly once",
            listOf<BbcWriteOutcome>(BbcWriteOutcome.Confirmed(false)), h.toggleOutcomes)
        h.dispose()
    }

    /**
     * Positive control for the flow above: accepting the dialog is the user's
     * final ON choice, so exactly one ON commits and it is the final value.
     */
    @Test
    fun explicitOffThenOnDialogAccept_choosesOnOnce() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = true, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        val unknownSeq = holder.nextIntentSequence()
        holder.markConsentWriteOutcome(BbcWriteOutcome.Unknown, unknownSeq, 1L)
        val commits = Collections.synchronizedList(mutableListOf<Boolean>())
        // TEST PROXY for the APP-ONLY durable marker (no real prefs in the JVM
        // harness); see the cancel tests above.
        var durableEnablePendingMarker = true
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value ->
                if (value) durableEnablePendingMarker = false
                commits.add(value)
                BbcWriteOutcome.Confirmed(value)
            },
            io = dispatcher,
            consentCommitAt = { generation ->
                durableEnablePendingMarker = true
                BbcConsentWriteResult(BbcWriteOutcome.Confirmed(true), generation)
            },
            consentHolder = holder,
        )
        val h = harness(holder, coordinator)
        testScheduler.advanceUntilIdle()

        h.explicitOff()
        h.userToggle(true)
        h.accept()
        testScheduler.advanceUntilIdle()

        // Exact order: the queued OFF is drained first, then the accepted ON.
        assertEquals("the accepted ON must be the final value",
            listOf(false, true), commits)
        assertFalse("the ON commit clears the enable-pending marker",
            durableEnablePendingMarker)
        assertEquals(true, runtime.confirmedOrUnknown)
        assertEquals(true, h.lastSettledChecked)
        assertEquals("the OFF callback must fire exactly once",
            listOf<BbcWriteOutcome>(BbcWriteOutcome.Confirmed(false)), h.toggleOutcomes)
        h.dispose()
    }

    /**
     * S1-2: a user OFF submitted between the enable's precheck and its sequence
     * mint must win. The resumed enable re-checks under the admission lock,
     * aborts WITHOUT minting, and the OFF commits with an honest callback.
     */
    @Test
    fun preMintPause_consumerEnableMustNotDisplaceAtomicOff() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        val commits = Collections.synchronizedList(mutableListOf<Boolean>())
        val parked = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentCommitAt = { generation ->
                BbcConsentWriteResult(BbcWriteOutcome.Confirmed(true), generation)
            },
            consentHolder = holder,
        )
        coordinator.beforeEffectSequenceMintHook = {
            parked.complete(Unit)
            resume.await()
        }
        val h = harness(holder, coordinator)

        val grant = holder.startConsentIntent()
        coordinator.submitConsentWrite(grant, 1L) {}
        testScheduler.advanceUntilIdle()
        assertTrue("the enable must be parked before its mint", parked.isCompleted)

        // Production MainActivity path (harness explicitOff): app-scoped
        // supersession + recorded intent + controller's atomic submit.
        h.explicitOff()
        val admittedOff = coordinator.admittedHighWater()
        assertTrue("the OFF is admitted while the enable is paused", admittedOff > 0L)

        resume.complete(Unit)
        testScheduler.advanceUntilIdle()

        // T-01 discrimination: the resumed enable must not even MINT. The
        // allocator equals the admitted high-water only when nothing was
        // allocated after the OFF (an aborted mint would leave it higher).
        assertEquals("the resumed enable must not mint an effect sequence",
            admittedOff, runtime.latestSequence())
        assertEquals("the OFF must be the only runtime commit", listOf(false), commits)
        assertEquals("no ON may be admitted after the OFF",
            admittedOff, coordinator.admittedHighWater())
        assertEquals("the OFF callback must not vanish",
            listOf<BbcWriteOutcome>(BbcWriteOutcome.Confirmed(false)), h.toggleOutcomes)
        assertEquals(false, runtime.confirmedOrUnknown)
        h.dispose()
    }

    /**
     * S1-2/S1-6 resync variant: the claim is decided in the same critical
     * section as the mint. A paused resync must neither displace the OFF nor
     * advance the enable-ownership token without an admitted enable.
     */
    @Test
    fun preMintPause_resyncEnableMustNotDisplaceAtomicOff() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val grant = holder.startConsentIntent()
        assertTrue(holder.markConsentWriteOutcome(
            BbcWriteOutcome.Confirmed(true), grant, 1L, consumerOwnsEnable = true,
        ))
        holder.onServiceGenerationChanged(2L) // new instance still owes the enable
        holder.resolve(read(2L, optIn = BbcOptInValue.TRUE, enablePending = true))

        val commits = Collections.synchronizedList(mutableListOf<Boolean>())
        val parked = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentRead = { gen ->
                read(gen, optIn = BbcOptInValue.TRUE, enablePending = true)
            },
            consentHolder = holder,
        )
        coordinator.beforeEffectSequenceMintHook = {
            parked.complete(Unit)
            resume.await()
        }

        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertTrue("the resync enable must be parked before its mint", parked.isCompleted)
        assertEquals(grant, holder.latestEnableDrivenSequence())

        // Production OFF path (harness): app-scoped supersession + recorded
        // intent + the controller's atomic submit, instead of hand-building
        // the intent with test-only calls.
        val h = harness(holder, coordinator)
        h.userToggle(false)
        val offSequence = coordinator.admittedHighWater()
        assertTrue("the OFF really entered the writer lane", offSequence > 0L)

        resume.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals("the OFF must be the only runtime commit", listOf(false), commits)
        assertEquals("the OFF callback must not vanish",
            listOf<BbcWriteOutcome>(BbcWriteOutcome.Confirmed(false)), h.toggleOutcomes)
        assertEquals("no claim may advance without an admitted enable",
            grant, holder.latestEnableDrivenSequence())
        assertEquals(offSequence, coordinator.admittedHighWater())
        assertEquals("the resumed resync must not mint an effect sequence",
            offSequence, runtime.latestSequence())
        h.dispose()
    }

    /**
     * Resync analog of BbcUserOffRevocationTest.r11 (consumer-enable lane):
     * the SAME pending-revoke veto, but at the resync callsite
     * (`resyncEnableStillWanted`). The OFF is admitted via DIRECT
     * `coordinator.submit(false)` -- no supersede/abandon bookkeeping, so
     * `latestAbandonSequence` cannot veto -- plus a trailing direct
     * `submit(true)` recording latest intent true. Veto-neutralization, traced
     * against resyncEnableStillWanted at resume: runtime is FALSE (not
     * UNAVAILABLE), the applied mark is false@0 < grant (prior setting, not a
     * newer OFF), latestIntentProjectedValue()==true, latestAbandonSequence==0
     * <= grant. Only `hasPendingRevokeAfter(grant)` (pending==offSeq>grant)
     * can stop the mint. Mutant trace: deleting that line lets the resume
     * reach the mint; `tryClaimResyncEnable` then refuses (the admitted OFF
     * already revoked the holder to NotGranted) so no enable is admitted
     * either way -- but the allocator advance is the discriminator, hence the
     * `latestSequence` assertion is load-bearing, not the commits list.
     * Placed here (not BbcUserOffRevocationTest) because the resync-owed
     * setup is this file's session-less read() shape; the one production
     * wiring this harness adds is `ordinaryOnAuthorizer`, which is what
     * keeps the trailing direct ON from committing over the revocation.
     */
    @Test
    fun preMintPause_resyncEnableDirectOffPendingRevokeVetoesWithoutMint() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val grant = holder.startConsentIntent()
        assertTrue(holder.markConsentWriteOutcome(
            BbcWriteOutcome.Confirmed(true), grant, 1L, consumerOwnsEnable = true,
        ))
        holder.onServiceGenerationChanged(2L) // new instance still owes the enable
        holder.resolve(read(2L, optIn = BbcOptInValue.TRUE, enablePending = true))

        val commits = Collections.synchronizedList(mutableListOf<Boolean>())
        val parked = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentRead = { gen ->
                read(gen, optIn = BbcOptInValue.TRUE, enablePending = true)
            },
            consentHolder = holder,
            ordinaryOnAuthorizer = { holder.captureOnAuthorization() },
        )
        coordinator.beforeEffectSequenceMintHook = {
            parked.complete(Unit)
            resume.await()
        }

        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertTrue("the resync enable must be parked before its mint", parked.isCompleted)
        assertEquals(grant, holder.latestEnableDrivenSequence())

        // DIRECT submits (r11 shape): no supersede/abandon, so neither the
        // abandon veto nor the latest-intent veto can stop the resumed
        // resync -- only the pending revoke can.
        val offSeq = coordinator.submit(false) {}
        val onSeq = coordinator.submit(true) {}
        assertTrue(offSeq > grant)
        assertTrue(onSeq > offSeq)
        assertTrue("direct submits must not record an abandon veto",
            holder.latestAbandonSequence() <= grant)
        assertEquals("the trailing direct ON must record latest intent true",
            true, runtime.latestIntentProjectedValue())
        assertEquals("the OFF admission must arm the pending revoke",
            offSeq, holder.pendingRevokeSequence())
        val latestBeforeResume = coordinator.latestSequence()
        assertEquals(onSeq, latestBeforeResume)

        resume.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals("the resumed resync must not mint an effect sequence",
            latestBeforeResume, coordinator.latestSequence())
        assertEquals("the OFF must be the only runtime commit", listOf(false), commits)
        assertEquals("no claim may advance without an admitted enable",
            grant, holder.latestEnableDrivenSequence())
        assertEquals(BbcActivationConsentState.NotGranted, holder.currentState())
    }

    /**
     * H1a: a Confirmed grant outcome at/below a pending user-OFF revocation
     * must never grant. Setup keeps intent seq2 FRESH -- after the seq1 grant
     * appliedIntentSequence==1, and markUserOffAdmitted(3) deliberately does
     * not advance it -- so the stale check cannot mask the pin (a stale
     * outcome would return false and leave NotGranted, neither of which
     * happens here). Only `intentSequence > pendingRevokeSequence` in
     * markConsentWriteOutcome stops the grant, routing it to the Unknown
     * fence instead: without H1a this settles Granted with
     * confirmedGrantSequence==2 and a live capture (the pending revoke
     * stays: the grants-block clear also requires intent>pending).
     */
    @Test
    fun grantIntentBelowPendingRevoke_neverGrantsKeepsConfirmedGrant() {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        val session = BbcConsentSessionIdentity(1L, Any(), Any())

        val grantSeq = holder.startConsentIntent()
        assertEquals(1L, grantSeq)
        assertTrue(holder.markConsentWriteOutcome(
            BbcWriteOutcome.Confirmed(true), grantSeq, 1L,
            consumerOwnsEnable = true, session = session,
        ))
        assertEquals(BbcActivationConsentState.Granted, holder.currentState())
        assertEquals(1L, holder.confirmedGrantSequence())

        val attemptSeq = holder.nextIntentSequence()
        assertEquals(2L, attemptSeq)
        holder.notePendingEnable(attemptSeq, 1L)
        val offSeq = holder.nextIntentSequence()
        assertEquals(3L, offSeq)
        holder.markUserOffAdmitted(offSeq)
        assertEquals(3L, holder.pendingRevokeSequence())
        assertEquals(BbcActivationConsentState.NotGranted, holder.currentState())
        assertNull(holder.captureOnAuthorization())

        assertTrue(holder.markConsentWriteOutcome(
            BbcWriteOutcome.Confirmed(true), attemptSeq, 1L,
            consumerOwnsEnable = true, session = session,
        ))
        assertEquals(BbcActivationConsentState.Unknown, holder.currentState())
        assertEquals("the confirmed grant must stay at seq1",
            1L, holder.confirmedGrantSequence())
        assertNull(holder.captureOnAuthorization())
        assertEquals("a non-granting outcome must not settle the pending revoke",
            3L, holder.pendingRevokeSequence())
    }

    /**
     * H2: a Confirmed(false) OFF reply that touched a DEAD generation's
     * session is downgraded to Unknown and fenced on that touched session
     * (commit treated as entered there, even with commitEntered=false).
     * Without H2 the Confirmed(false) branch settles NotGranted and CLEARS
     * the fence (fenceGeneration=-1, fenceSession=null) -- the dead
     * instance's reply would silently authorize the new generation's reads.
     */
    @Test
    fun confirmedOffFromDeadGeneration_fencesUnknownOnTouchedSession() {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        val gen1Session = BbcConsentSessionIdentity(1L, Any(), Any())
        val grantSeq = holder.startConsentIntent()
        assertTrue(holder.markConsentWriteOutcome(
            BbcWriteOutcome.Confirmed(true), grantSeq, 1L,
            consumerOwnsEnable = true, session = gen1Session,
        ))
        assertEquals(BbcActivationConsentState.Granted, holder.currentState())

        holder.onServiceGenerationChanged(2L)
        assertEquals(BbcActivationConsentState.Initializing, holder.currentState())

        val offSeq = holder.nextIntentSequence()
        assertTrue("the OFF outcome must outrank the concluded grant",
            offSeq > grantSeq)
        assertTrue(holder.markUserOffOutcome(
            BbcWriteOutcome.Confirmed(false), offSeq,
            touchedSession = gen1Session, commitEntered = false,
        ))
        assertEquals(BbcActivationConsentState.Unknown, holder.currentState())
        assertSame("the fence must attribute the dead gen1 session",
            gen1Session, holder.currentFenceSession())
        assertNull(holder.captureOnAuthorization())
    }

    /**
     * F-02(1): when the consumer-owned enable displaces an older pending
     * toggle (ReplacedOlder), the displaced `onReplaced` must fire EXACTLY ONCE
     * and OUTSIDE the admission lock. The probe thread can only finish its own
     * submit while the callback is still running if the lock is not held.
     */
    @Test
    fun consumerEnableReplacingOlderPendingToggle_firesOnReplacedOnceOutsideLock() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false)) // ON asks consent
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        val commits = Collections.synchronizedList(mutableListOf<Boolean>())
        val replaced = AtomicInteger(0)
        val probeCompleted = AtomicBoolean(false)
        val commitEntered = CompletableDeferred<Unit>()
        val releaseCommit = CompletableDeferred<Unit>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentCommitAt = { generation ->
                commitEntered.complete(Unit)
                releaseCommit.await()
                BbcConsentWriteResult(BbcWriteOutcome.Confirmed(true), generation)
            },
            consentHolder = holder,
        )
        val h = harness(holder, coordinator)
        testScheduler.advanceUntilIdle()

        h.userToggle(true) // dialog
        h.accept() // grant write submitted; it parks inside consentCommitAt
        testScheduler.advanceUntilIdle()
        assertTrue(commitEntered.isCompleted)

        // An older ON is pending in the same-axis slot while the grant is in
        // flight; the consumer enable will be newer and displace it.
        val olderSeq = runtime.nextSequence()
        assertEquals(BbcWorkEnqueue.Accepted, coordinator.submit(olderSeq, true, onReplaced = {
            replaced.incrementAndGet()
            // Probe needing writerLock: if the callback ran INSIDE the lock,
            // this thread cannot finish before the callback returns.
            val done = CountDownLatch(1)
            Thread {
                coordinator.submitEffectRead()
                done.countDown()
            }.start()
            // Generous real-thread handshake timeout: this is a hang guard,
            // not a latency SLA. 10s keeps a loaded CI box from failing
            // spuriously (the probe normally completes in microseconds).
            probeCompleted.set(done.await(10, TimeUnit.SECONDS))
        }) { })

        releaseCommit.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals("the displaced callback must fire exactly once", 1, replaced.get())
        assertTrue("onReplaced must run outside writerLock", probeCompleted.get())
        assertEquals("only the enable commits; the displaced ON must not",
            listOf(true), commits)
        h.dispose()
    }

    /**
     * S1-6: the claim token is the ACTUAL minted sequence, not
     * `latestSequence()+1`. Another intent minted during the pre-mint pause
     * must not leave the owner token pointing at a number that was never
     * admitted.
     */
    @Test
    fun claimTokenEqualsActuallyAdmittedEnableSequence() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = false, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        holder.resolve(read(1L, optIn = false))
        val grant = holder.startConsentIntent()
        assertTrue(holder.markConsentWriteOutcome(
            BbcWriteOutcome.Confirmed(true), grant, 1L, consumerOwnsEnable = true,
        ))
        holder.onServiceGenerationChanged(2L)
        holder.resolve(read(2L, optIn = BbcOptInValue.TRUE, enablePending = true))

        val commits = Collections.synchronizedList(mutableListOf<Boolean>())
        val parked = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value -> commits.add(value); BbcWriteOutcome.Confirmed(value) },
            io = dispatcher,
            consentRead = { gen ->
                read(gen, optIn = BbcOptInValue.TRUE, enablePending = true)
            },
            consentHolder = holder,
        )
        coordinator.beforeEffectSequenceMintHook = {
            parked.complete(Unit)
            resume.await()
        }

        coordinator.submitConsentRead {}
        testScheduler.advanceUntilIdle()
        assertTrue(parked.isCompleted)
        // Mint without abandoning: the predicted claim would now be stale.
        holder.startConsentIntent()

        resume.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(true), commits)
        val admitted = coordinator.admittedHighWater()
        assertTrue(admitted > 0L)
        assertEquals("the claim token must be the ADMITTED enable sequence",
            admitted, holder.latestEnableDrivenSequence())
    }

    /**
     * S1-7: cancel must not mask a queued OFF with an invented ON. A later
     * Confirmed(false) for that OFF has to clear the projection.
     *
     * F-04: the queued OFF is created through the PRODUCTION path (harness OFF
     * tap -> atomic coordinator submit), not by hand-writing an intent plus a
     * test-only explicit-sequence submit. F-05: after the Confirmed the
     * meaningful assertion is that the pending intent is CLEARED (the rendered
     * value alone could stay false for the wrong reason), proven by
     * latestIntentProjectedValue()/per-View pending both being null. The
     * live-projection flip back to ON no longer proves it: under P1-1 the
     * Confirmed OFF revoked holder authorization (NotGranted gate), so a
     * later effect-axis Confirmed(true) mark alone keeps the box false.
     */
    @Test
    fun cancelThenOppositeConfirmed_clearsPendingProjection() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        holder.onServiceGenerationChanged(1L) // Initializing: ON still asks consent
        val runtime = BbcToggleRuntimeState(initialConfirmed = true, sequence = sequence)
        assertTrue(runtime.mark(BbcWriteOutcome.Confirmed(true), runtime.nextSequence()))
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val offCommit = CompletableDeferred<BbcWriteOutcome>()
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { offCommit.await() }, io = dispatcher,
            consentCommit = { BbcWriteOutcome.Unknown }, consentHolder = holder,
        )
        val h = harness(holder, coordinator)
        testScheduler.advanceUntilIdle()
        assertEquals(true, h.lastSettledChecked)

        // Production OFF tap: the app-scoped intent is recorded and atomically
        // submitted; its commit stays queued until released below.
        h.userToggle(false)
        assertEquals("the queued OFF projects immediately", false, h.lastSettledChecked)
        h.userToggle(true) // dialog
        h.cancel()
        // The queued OFF (not an invented ON) is what cancel must restore.
        assertEquals(false, h.lastSettledChecked)

        offCommit.complete(BbcWriteOutcome.Confirmed(false))
        testScheduler.advanceUntilIdle()
        assertEquals("the OFF callback must fire exactly once",
            listOf<BbcWriteOutcome>(BbcWriteOutcome.Confirmed(false)), h.toggleOutcomes)
        assertNull("the opposite Confirmed must acknowledge the pending intent",
            runtime.latestIntentProjectedValue())
        assertNull("Confirmed(false) must clear the per-View pending projection",
            h.currentPendingIntentChecked())
        assertEquals(0, h.toggleCalls.count { it })

        // P1-1 pin update: the Confirmed OFF also REVOKED holder authorization
        // (NotGranted closes the config gate in the projection), so a later
        // effect-axis Confirmed(true) mark alone can no longer flip the box
        // back — that now requires a fresh consent grant. (Pre-P1-1 the OFF
        // outcome never touched the holder and the mark flipped the box.)
        assertTrue(runtime.mark(BbcWriteOutcome.Confirmed(true), runtime.nextSequence()))
        testScheduler.advanceUntilIdle()
        assertEquals("revoked authorization (NotGranted) keeps the gate closed",
            false, h.lastSettledChecked)
        h.dispose()
    }

    /**
     * S1-1 rotation variant: an Activity rebuild dismisses the dialog SILENTLY
     * (no cancel), so the queued OFF must still commit and clear the marker.
     */
    @Test
    fun rotationWhileOffQueued_dialogDismissedSilently_offStillCommits() = runTest {
        val sequence = AtomicLong(0L)
        val holder = BbcActivationConsentHolder(sequence)
        val runtime = BbcToggleRuntimeState(initialConfirmed = true, sequence = sequence)
        holder.onServiceGenerationChanged(1L)
        val commits = Collections.synchronizedList(mutableListOf<Boolean>())
        // TEST PROXY for the APP-ONLY durable marker (no real prefs in the JVM
        // harness); changed only by runtime commits.
        var durableEnablePendingMarker = true
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        coroutineContext[Job]?.invokeOnCompletion { appScope.cancel() }
        val coordinator = BbcToggleCoordinator(
            scope = appScope, state = runtime,
            commit = { value ->
                if (!value) durableEnablePendingMarker = false
                commits.add(value)
                BbcWriteOutcome.Confirmed(value)
            },
            io = dispatcher,
            consentHolder = holder,
        )
        val first = harness(holder, coordinator)
        testScheduler.advanceUntilIdle()

        first.explicitOff() // OFF admitted, not yet drained
        first.userToggle(true) // ON tap opens the dialog
        assertEquals(1, first.dialogsShown.size)
        // Rotation: the dialog is dismissed silently, NOT cancelled.
        first.dispose()
        val rebuilt = harness(holder, coordinator)
        rebuilt.seedFromHolder()

        testScheduler.advanceUntilIdle()
        assertEquals("the admitted OFF must survive rotation", listOf(false), commits)
        assertFalse(durableEnablePendingMarker)
        assertEquals(false, rebuilt.lastSettledChecked)
        assertEquals("the effect axis must reflect the durable OFF",
            BbcEffectStatus.Confirmed(false), runtime.effectStatus.value)
        assertEquals("the ONE projection must render unchecked",
            false,
            bbcToggleUiProjection(
                holder.currentState(),
                runtime.effectStatus.value,
                runtime.latestIntentProjectedValue(),
            ).checked,
        )
        rebuilt.dispose()
    }

    // ---- PR3 epoch resolve mapping (design §3.2/§3.3) -------------------------

    @Test
    fun epochTrueMatch_grants_andTrueMismatch_isNotGranted() {
        val matched = BbcActivationConsentHolder()
        matched.onServiceGenerationChanged(1L)
        matched.resolve(
            read(1L, optIn = true, consentEpoch = 1L, grantedConsentEpoch = 1L),
        )
        assertEquals(BbcActivationConsentState.Granted, matched.currentState())

        val revoked = BbcActivationConsentHolder()
        revoked.onServiceGenerationChanged(1L)
        revoked.resolve(
            read(1L, optIn = true, consentEpoch = 1L, grantedConsentEpoch = 0L),
        )
        assertEquals(
            "a residual optIn=true with a stale granted epoch must re-ask",
            BbcActivationConsentState.NotGranted, revoked.currentState(),
        )
        assertTrue(revoked.currentState().requiresConsentFor(true))
    }

    // Stage 2 review Minor-2: the SAME holder in the SAME generation goes
    // Granted -> (later resync sees the revoked epoch) -> NotGranted, and the
    // previously captured authorization stamp must be cleared. This is the
    // design §3.3 path that fresh-holder / generation-change cases cannot pin:
    // no onServiceGenerationChanged, no different prefs instance in between.
    @Test
    fun epochMismatchSameGeneration_grantedThenResyncMismatch_clearsStamp() {
        val s1 = BbcConsentSessionIdentity(1L, Any(), Any())
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(
            BbcConsentAuthoritativeRead(
                serviceGeneration = 1L, optIn = BbcOptInValue.TRUE,
                classification = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
                migrated = null, legacyRuntimeEnabled = false, session = s1,
                consentEpoch = 1L, grantedConsentEpoch = 1L,
            ),
        )
        assertEquals(BbcActivationConsentState.Granted, holder.currentState())
        assertSame(s1, holder.captureOnAuthorization())
        assertTrue(holder.isOnAuthorizationStillValid(s1))

        // Same generation, same holder: a later resync reads a revoked epoch
        // (current advanced past the granted snapshot). Must land on
        // NotGranted and drop the stamp — not stay Granted until rebind.
        holder.resolve(
            BbcConsentAuthoritativeRead(
                serviceGeneration = 1L, optIn = BbcOptInValue.TRUE,
                classification = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
                migrated = null, legacyRuntimeEnabled = false, session = s1,
                consentEpoch = 2L, grantedConsentEpoch = 1L,
            ),
        )
        assertEquals(
            "same-generation epochMismatch resync must revoke Granted",
            BbcActivationConsentState.NotGranted, holder.currentState(),
        )
        assertNull(holder.captureOnAuthorization())
        assertFalse(
            "the revoked object's old stamp must no longer authorize an ON",
            holder.isOnAuthorizationStillValid(s1),
        )
        assertTrue(holder.currentState().requiresConsentFor(true))
    }

    @Test
    fun epochLegacyConfirmed_matchIsLegacy_mismatchIsNotGranted() {
        val matched = BbcActivationConsentHolder()
        matched.onServiceGenerationChanged(1L)
        matched.markInstallClassificationConfirmed(1L)
        matched.resolve(
            read(
                1L, optIn = false,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = true, runtime = true,
                consentEpoch = 0L, grantedConsentEpoch = 0L,
            ),
        )
        assertEquals(BbcActivationConsentState.Legacy(true), matched.currentState())

        val revoked = BbcActivationConsentHolder()
        revoked.onServiceGenerationChanged(1L)
        revoked.markInstallClassificationConfirmed(1L)
        revoked.resolve(
            read(
                1L, optIn = false,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = true, runtime = true,
                consentEpoch = 1L, grantedConsentEpoch = 0L,
            ),
        )
        assertEquals(
            "classificationConfirmed must NOT bypass epochMatch",
            BbcActivationConsentState.NotGranted, revoked.currentState(),
        )
    }

    @Test
    fun epochLegacyUnconfirmed_keepsCurrent_forBothMatchAndMismatch() {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(
            read(
                1L, optIn = false,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = true, runtime = true,
                consentEpoch = 3L, grantedConsentEpoch = 3L,
            ),
        )
        assertEquals(
            "unconfirmed legacy keeps Initializing even when epochs match",
            BbcActivationConsentState.Initializing, holder.currentState(),
        )
        holder.resolve(
            read(
                1L, optIn = false,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = true, runtime = true,
                consentEpoch = 3L, grantedConsentEpoch = 0L,
            ),
        )
        assertEquals(
            "unconfirmed legacy keeps current on mismatch too (no invented state)",
            BbcActivationConsentState.Initializing, holder.currentState(),
        )
    }

    @Test
    fun epochFalseOptIn_shortCircuits_evenWhenEpochsMatch() {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.markInstallClassificationConfirmed(1L)
        holder.resolve(
            read(
                1L, optIn = BbcOptInValue.FALSE,
                classification = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING,
                migrated = true, runtime = true,
                consentEpoch = 2L, grantedConsentEpoch = 2L,
            ),
        )
        assertEquals(
            "explicit FALSE wins over legacy and a matching epoch (Hook parity)",
            BbcActivationConsentState.NotGranted, holder.currentState(),
        )
    }

    @Test
    fun epochNewGenerationClassification_unchangedForMatchAndMismatch() {
        val matched = BbcActivationConsentHolder()
        matched.onServiceGenerationChanged(1L)
        matched.resolve(
            read(
                1L, optIn = BbcOptInValue.ABSENT,
                classification = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
                consentEpoch = 1L, grantedConsentEpoch = 1L,
            ),
        )
        assertEquals(BbcActivationConsentState.NotGranted, matched.currentState())

        val mismatched = BbcActivationConsentHolder()
        mismatched.onServiceGenerationChanged(1L)
        mismatched.resolve(
            read(
                1L, optIn = BbcOptInValue.ABSENT,
                classification = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
                consentEpoch = 1L, grantedConsentEpoch = 0L,
            ),
        )
        assertEquals(BbcActivationConsentState.NotGranted, mismatched.currentState())
    }

    @Test
    fun epochNegativeEqualValues_neverMatch() {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        holder.resolve(
            read(1L, optIn = true, consentEpoch = -1L, grantedConsentEpoch = -1L),
        )
        assertEquals(
            "equal-but-negative epochs are corrupt and must not authorize",
            BbcActivationConsentState.NotGranted, holder.currentState(),
        )
    }

    @Test
    fun epochFenceIsCurrent_overridesEpochMatch_samePrefsStaysUnknown() {
        val holder = BbcActivationConsentHolder()
        holder.onServiceGenerationChanged(1L)
        val prefs = Any()
        val session = BbcConsentSessionIdentity(1L, Any(), prefs)
        assertTrue(holder.markConsentWriteOutcome(
            BbcWriteOutcome.Unknown, holder.nextIntentSequence(), 1L, session = session,
        ))
        assertEquals(BbcActivationConsentState.Unknown, holder.currentState())

        // A polluted same-prefs read whose epochs DO match must not clear the fence.
        holder.resolve(
            BbcConsentAuthoritativeRead(
                serviceGeneration = 1L, optIn = BbcOptInValue.TRUE,
                classification = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED,
                migrated = null, legacyRuntimeEnabled = true,
                consentEpoch = 1L, grantedConsentEpoch = 1L,
                session = BbcConsentSessionIdentity(1L, Any(), prefs),
            ),
        )
        assertEquals(
            "fenceIsCurrent is evaluated before epochMatch and must win",
            BbcActivationConsentState.Unknown, holder.currentState(),
        )
        assertSame(session, holder.currentFenceSession())
    }

    /**
     * S1-5: wiring a holder and a runtime state from DIFFERENT intent domains
     * must fail loudly instead of silently making OFF and dialog intents
     * incomparable.
     */
    @Test
    fun coordinatorRejectsSplitIntentDomains() {
        val holder = BbcActivationConsentHolder(AtomicLong(0L))
        val state = BbcToggleRuntimeState(sequence = AtomicLong(0L))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            assertThrows(IllegalArgumentException::class.java) {
                BbcToggleCoordinator(
                    scope = scope,
                    state = state,
                    commit = { BbcWriteOutcome.Confirmed(it) },
                    io = Dispatchers.Unconfined,
                    consentHolder = holder,
                )
            }
        } finally {
            scope.cancel()
        }
    }
}
