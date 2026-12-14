// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
package com.galaxydual.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

// T4: deterministic regression tests for the handoff-retry busy-worker /
// budget-exhausted case (H1 busy-worker accounting, H2 retry fail-fast, H3
// get-timeout floor).
//
// A permanently busy (or interrupt-ignoring) single worker must surface as
// PolicyRefreshBusyWorkerException — a PolicyRefreshContentionException
// subtype the cache layer already maps to seed-only — while the stuck-worker
// breaker accounts the streak via onTimeout() and opens after
// MAX_CONSECUTIVE_TIMEOUTS consecutive busy/timeout failures, instead of the
// old behavior (streak pinned < MAX, breaker never opens, every query pays
// ~50ms). None of these tests sleep.
class PolicyRefreshGateBusyWorkerTest {

    // T-F10: AlwaysRejectingExecutor comes from TestExecutors.kt (shared
    // with PolicyRefreshGatePhase3Test).

    // H5 (trip edge, busy-worker arm): with MAX=1 the very first busy-worker
    // rejection trips the breaker. The busy-worker arm pre-increments the
    // drop count and calls onTimeout with accountDrop = false, so the
    // trip-edge arm of onTimeout must NOT increment droppedRefreshCount
    // again — pin exactly-one drop at the edge (deleting the trip-arm
    // `if (accountDrop)` guard turns this red with dropsBefore + 2).
    @Test
    fun busyWorkerTripEdgeExactlyOneDrop() {
        val executor = AlwaysRejectingExecutor()
        try {
            val gate = PolicyRefreshGate(executor = executor, maxConsecutiveTimeouts = 1)
            val dropsBefore = gate.droppedRefreshCount.get()
            assertThrows(PolicyRefreshBusyWorkerException::class.java) {
                gate.readBoundedOrThrow({ setOf("x") }, timeoutMs = 50)
            }
            assertEquals(1L, gate.consecutiveTimeouts.get())
            assertTrue("breaker must open on the first busy-worker rejection at MAX=1", gate.isStuck())
            assertEquals(dropsBefore + 1, gate.droppedRefreshCount.get())
        } finally {
            executor.shutdownNow()
        }
    }

    // T-F11: the H2 fail-fast is now a real-time TIME FLOOR (>=2ms of
    // continuous rejections since the first rejection in the call, effective
    // floor capped at timeoutMs), so busy calls are bounded by the budget
    // rather than by a rejection count. Busy calls below are pinned by the
    // exception type + elapsed bound, not by counting submit attempts.
    // Append (deterministic floor pins): the stepping-clock counting tests
    // at the end of this file DO pin the floor by submit count, injecting
    // handoffFloorNowNanos so floor-clock elapsed is exact while the real
    // deadline backstop stays untouched.

    @Test
    fun zeroSubmitSuccessSurfacesBusyWorkerAndTripsBreaker() {
        val executor = AlwaysRejectingExecutor()
        try {
            // T-F12: pin the trip threshold explicitly — do not depend on
            // the production default.
            val gate = PolicyRefreshGate(executor = executor, maxConsecutiveTimeouts = 3)
            val dropsBefore = gate.droppedRefreshCount.get()
            val t0 = System.nanoTime()
            val e = assertThrows(PolicyRefreshBusyWorkerException::class.java) {
                gate.readBoundedOrThrow({ setOf("x") }, timeoutMs = 50)
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            // Busy-worker subtype, hence also plain contention for the cache.
            assertTrue(e is PolicyRefreshContentionException)
            // Budget respected (time-floor fail-fast, far under budget + slack).
            assertTrue(
                "elapsed must stay <= budget + generous slack, elapsed=$elapsedMs",
                elapsedMs <= 50 + 1_000,
            )
            // One drop accounted, zero queue, no worker occupied.
            assertEquals(dropsBefore + 1, gate.droppedRefreshCount.get())
            assertEquals(0, gate.queueDepth())
            assertEquals(0, gate.activeCount())
            assertEquals(1, gate.outstandingPermitsAvailable())
            // H1: the streak is accounted as a timeout for the breaker.
            assertEquals(1L, gate.consecutiveTimeouts.get())
            assertFalse(gate.isStuck())
            // Two more zero-success calls trip the breaker (MAX=3).
            assertThrows(PolicyRefreshBusyWorkerException::class.java) {
                gate.readBoundedOrThrow({ setOf("x") }, timeoutMs = 50)
            }
            assertThrows(PolicyRefreshBusyWorkerException::class.java) {
                gate.readBoundedOrThrow({ setOf("x") }, timeoutMs = 50)
            }
            assertEquals(3L, gate.consecutiveTimeouts.get())
            assertTrue("breaker must open after 3 busy-worker rejections", gate.isStuck())
            // Guard is back to available after every call.
            assertEquals(1, gate.outstandingPermitsAvailable())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun busyWorkerFailsFastNoStalledCallsAndRecoversDeterministically() {
        // Latch-held, interrupt-ignoring reader occupying the single worker
        // (models an uninterruptible Binder read).
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        // T-F11/O7: the H2 fail-fast is a real-time time floor now, not a
        // rejection count, so busy calls are pinned by exception type +
        // elapsed bound instead of a submit-attempt count.
        val executor = PolicyRefreshBudget.newPolicyRefreshExecutor("t4-busy-worker")
        try {
            // T-F12: pin the trip threshold explicitly (match the sibling
            // test) — do not depend on the production default.
            val gate = PolicyRefreshGate(executor = executor, maxConsecutiveTimeouts = 3)
            val stuckReader: () -> Set<String>? = {
                started.countDown()
                // Interrupt-ignoring park: swallow InterruptedException, poll
                // the release latch. cancel(true) never frees the worker.
                while (!try {
                        release.await(100, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        false
                    }
                ) {
                    // Keep waiting (interrupts ignored).
                }
                setOf("stuck")
            }
            // Call #1: submit succeeds (worker free at entry), get() times
            // out at the 50ms budget — the reader-timeout arm.
            assertNull(gate.readBoundedOrThrow(stuckReader, timeoutMs = 50))
            assertTrue("worker must be occupied before follow-up calls", started.await(5, TimeUnit.SECONDS))
            assertEquals(1L, gate.consecutiveTimeouts.get())
            // Calls #2/#3: worker still busy -> every handoff attempt
            // rejects -> H2 time-floor fail-fast (>=2ms of continuous
            // rejections, capped at the 50ms budget). Pinned by the busy-
            // worker exception type + elapsed bound, not a rejection count.
            for (iteration in 2..3) {
                val iterStart = System.nanoTime()
                try {
                    gate.readBoundedOrThrow({ setOf("never") }, timeoutMs = 50)
                    fail("expected PolicyRefreshBusyWorkerException on iteration $iteration")
                } catch (e: PolicyRefreshBusyWorkerException) {
                    assertTrue(e is PolicyRefreshContentionException)
                    val iterElapsedMs = (System.nanoTime() - iterStart) / 1_000_000L
                    assertTrue(
                        "busy call must stay within budget + slack, elapsed=$iterElapsedMs",
                        iterElapsedMs <= 50 + 1_000,
                    )
                }
            }
            assertEquals(3L, gate.consecutiveTimeouts.get())
            assertTrue("breaker must be open after timeout + 2 busy-worker rejections", gate.isStuck())
            // While open: short-circuit throws plain Contention (not the
            // busy-worker subtype) without touching the executor, and fast.
            try {
                gate.readBoundedOrThrow({ setOf("short-circuit") }, timeoutMs = 50)
                fail("expected stuck short-circuit")
            } catch (e: PolicyRefreshContentionException) {
                assertFalse(
                    "stuck short-circuit is not a busy-worker rejection",
                    e is PolicyRefreshBusyWorkerException,
                )
            }
            // Recovery: invalidate() resets the breaker; the stuck worker is
            // released and drains; back-to-back submissions succeed
            // immediately (fresh worker, no handoff-race drops).
            gate.invalidate()
            assertFalse(gate.isStuck())
            release.countDown()
            val drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (gate.activeCount() != 0 && System.nanoTime() < drainDeadline) {
                Thread.yield()
            }
            assertEquals(0, gate.activeCount())
            assertEquals(0L, gate.consecutiveTimeouts.get())
            assertEquals(setOf("ok-1"), gate.readBoundedOrThrow({ setOf("ok-1") }, timeoutMs = 2_000))
            assertEquals(setOf("ok-2"), gate.readBoundedOrThrow({ setOf("ok-2") }, timeoutMs = 2_000))
            assertFalse(gate.isStuck())
            assertEquals(0, gate.queueDepth())
        } finally {
            // Safety release for any assertion failure path.
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun thinGetTimeoutCountsAsContentionNotReaderTimeout() {
        // H3: a future.get() that waited below the floor (handoff ate the
        // budget) is busy-contention, never a reader-timeout for the breaker.
        // With a 1ms budget every outcome is thin by definition: the call
        // must throw plain Contention (or the budget-exhausted contention),
        // must NOT throw the busy-worker subtype, and consecutiveTimeouts
        // must stay untouched. No sleeps: the 1ms get times out immediately.
        val executor = PolicyRefreshBudget.newPolicyRefreshExecutor("t4-thin-get")
        try {
            val gate = PolicyRefreshGate(executor = executor)
            val before = gate.consecutiveTimeouts.get()
            var thrown: PolicyRefreshContentionException? = null
            try {
                val sleeping = {
                    try {
                        Thread.sleep(30)
                    } catch (_: InterruptedException) {
                        // Best effort.
                    }
                    setOf("slow") as Set<String>?
                }
                gate.readBoundedOrThrow(sleeping, timeoutMs = 1)
            } catch (e: PolicyRefreshContentionException) {
                thrown = e
            }
            assertNotNull("thin budget must surface as contention", thrown)
            assertFalse(
                "thin-get is not a busy-worker rejection",
                thrown is PolicyRefreshBusyWorkerException,
            )
            assertEquals("thin-get must not count as a reader timeout", before, gate.consecutiveTimeouts.get())
            assertFalse(gate.isStuck())
        } finally {
            executor.shutdownNow()
        }
    }

    // Deterministic floor pin: with a stepping floor clock (+20us per sample,
    // one sample per rejection) and a budget (2000ms) far above the 2ms
    // floor, the floor must fire on exactly the 101st rejection (samples
    // 0, 20us, ..., 2_000_000ns) — not the real deadline, and not earlier.
    // Removing the floor check sends submits to the 2000ms deadline (~10^4);
    // enlarging the floor to 20ms sends them to 1001.
    @Test(timeout = 10_000)
    fun rejectingExecutorFailsFastAtSteppingFloor101() {
        val executor = CountingRejectingExecutor()
        try {
            val clock = AtomicLong(0L)
            val gate = PolicyRefreshGate(
                executor = executor,
                handoffFloorNowNanos = { clock.getAndAdd(20_000L) },
                maxConsecutiveTimeouts = 3,
            )
            val dropsBefore = gate.droppedRefreshCount.get()
            val t0 = System.nanoTime()
            assertThrows(PolicyRefreshBusyWorkerException::class.java) {
                gate.readBoundedOrThrow({ setOf("x") }, timeoutMs = 2_000)
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertEquals(101L, executor.submits.get())
            assertEquals(101L * 20_000L, clock.get())
            assertEquals(dropsBefore + 1, gate.droppedRefreshCount.get())
            assertEquals(1L, gate.consecutiveTimeouts.get())
            assertEquals(1, gate.outstandingPermitsAvailable())
            assertTrue(
                "floor must fire under the 2000ms budget (submit-count pin above is primary), elapsed=$elapsedMs",
                elapsedMs < 1_900L,
            )
        } finally {
            executor.shutdownNow()
        }
    }

    // Frozen floor clock backstop: diff is identically 0, so only the real
    // deadline can end the loop. Portable pin: external elapsed >= 180ms
    // (deadline is start+200ms; t0 is sampled before the gate call, ~20ms
    // margin) — termination at >=180ms can only be the deadline backstop;
    // removing it hangs and the @Test timeout fails. A submits>101 pin would
    // false-fail where park granularity is coarse, so the submit assert is
    // dropped in favor of the elapsed lower bound.
    @Test(timeout = 5_000)
    fun frozenFloorClockBoundedByRealDeadline() {
        val executor = CountingRejectingExecutor()
        try {
            val gate = PolicyRefreshGate(
                executor = executor,
                handoffFloorNowNanos = { 0L },
                maxConsecutiveTimeouts = 3,
            )
            val dropsBefore = gate.droppedRefreshCount.get()
            val t0 = System.nanoTime()
            assertThrows(PolicyRefreshBusyWorkerException::class.java) {
                gate.readBoundedOrThrow({ setOf("x") }, timeoutMs = 200)
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue(
                "elapsed must stay <= budget + slack, elapsed=$elapsedMs",
                elapsedMs <= 200 + 1_000,
            )
            assertTrue(
                "frozen floor must terminate via the real deadline (>=180ms of the 200ms budget), elapsed=$elapsedMs",
                elapsedMs >= 180L,
            )
            assertEquals(dropsBefore + 1, gate.droppedRefreshCount.get())
            assertEquals(1, gate.outstandingPermitsAvailable())
        } finally {
            executor.shutdownNow()
        }
    }

    // Negative-start stepping clock: System.nanoTime() may be negative
    // (arbitrary origin) and the injected-clock contract is monotonic, not
    // non-negative. The first sample (-5ms) must stick as the floor origin;
    // a <0 sentinel re-arms every rejection while negative and fires at the
    // 351st rejection instead of the 101st.
    @Test(timeout = 10_000)
    fun negativeStartSteppingClockFailsFastAtFloor101() {
        val executor = CountingRejectingExecutor()
        try {
            val clock = AtomicLong(-5_000_000L)
            val gate = PolicyRefreshGate(
                executor = executor,
                handoffFloorNowNanos = { clock.getAndAdd(20_000L) },
                maxConsecutiveTimeouts = 3,
            )
            assertThrows(PolicyRefreshBusyWorkerException::class.java) {
                gate.readBoundedOrThrow({ setOf("x") }, timeoutMs = 2_000)
            }
            assertEquals(101L, executor.submits.get())
            assertEquals(1, gate.outstandingPermitsAvailable())
        } finally {
            executor.shutdownNow()
        }
    }

    // Boundary: first sample is exactly -1 (the old sentinel value). Samples
    // run -1, 19999, ... and the diff reaches 2_000_000 at the 101st
    // rejection only if the first sample sticks as the origin.
    @Test(timeout = 10_000)
    fun negativeOneBoundaryStartFailsFastAtFloor101() {
        val executor = CountingRejectingExecutor()
        try {
            val clock = AtomicLong(-1L)
            val gate = PolicyRefreshGate(
                executor = executor,
                handoffFloorNowNanos = { clock.getAndAdd(20_000L) },
                maxConsecutiveTimeouts = 3,
            )
            assertThrows(PolicyRefreshBusyWorkerException::class.java) {
                gate.readBoundedOrThrow({ setOf("x") }, timeoutMs = 2_000)
            }
            assertEquals(101L, executor.submits.get())
            assertEquals(1, gate.outstandingPermitsAvailable())
        } finally {
            executor.shutdownNow()
        }
    }
}
