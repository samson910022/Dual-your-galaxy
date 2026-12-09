// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
package com.galaxydual.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

// SEC-F6: every segment of one bounded read must be charged to the SAME
// end-to-end deadline basis. These tests use a fake clock (AtomicLong + the
// production DeadlineBudget arithmetic) and a deliberately time-consuming
// capability probe: if the read segment ever sampled a FRESH clock (the
// pre-fix shape), its timeout would be the full 50ms instead of the outer
// call's remaining time.
class BbcSharedDeadlineTest {

    private val t0 = 1_000_000_000L

    private fun clockAt(): Pair<AtomicLong, () -> Long> {
        val now = AtomicLong(t0)
        return Pair(now) { DeadlineBudget.remainingMs(t0, now.get()) }
    }

    @Test
    fun readSegmentUsesOuterRemainingBudgetNotAFreshOne() {
        val (now, remaining) = clockAt()
        now.set(t0 + 40_000_000L) // 40ms already spent => 10ms left
        val probeTimeout = AtomicLong(-1L)
        val readTimeout = AtomicLong(-1L)

        val result = readWithinSharedBudget(
            remainingBudget = remaining,
            probeCapability = { timeout ->
                probeTimeout.set(timeout)
                now.addAndGet(5_000_000L) // probe itself burns 5ms
                true
            },
            read = { timeout ->
                readTimeout.set(timeout)
                "A"
            },
        )

        assertEquals("A", result)
        assertEquals("capability probe is clamped to min(50, remaining)", 10L, probeTimeout.get())
        assertEquals(
            "the read must see the SAME basis's remaining time (5ms), " +
                "never a fresh 50ms budget",
            5L,
            readTimeout.get(),
        )
    }

    @Test
    fun probeExhaustingTheBudgetSkipsTheReadAndCountsOnce() {
        val (now, remaining) = clockAt()
        now.set(t0 + 10_000_000L) // 40ms left
        var exhausted = 0
        var readCalls = 0

        val result = readWithinSharedBudget(
            remainingBudget = remaining,
            probeCapability = {
                now.set(t0 + 50_000_000L) // probe consumes the whole budget
                true
            },
            read = { readCalls++; "A" },
            onDeadlineExhausted = { exhausted++ },
        )

        assertNull(result)
        assertEquals("no read after the budget is spent", 0, readCalls)
        assertEquals("exactly one skip-arm account", 1, exhausted)
    }

    @Test
    fun zeroBudgetAtEntryNeverProbes() {
        val (now, remaining) = clockAt()
        now.set(t0 + 50_000_000L)
        var probes = 0
        var exhausted = 0

        val result = readWithinSharedBudget(
            remainingBudget = remaining,
            probeCapability = { probes++; true },
            read = { "A" },
            onDeadlineExhausted = { exhausted++ },
        )

        assertNull(result)
        assertEquals(0, probes)
        assertEquals(1, exhausted)
    }

    @Test
    fun throwingBudgetFailsClosedWithoutProbing() {
        var probes = 0
        val result = readWithinSharedBudget<String>(
            remainingBudget = { throw RuntimeException("clock dead") },
            probeCapability = { probes++; true },
            read = { "A" },
        )
        assertNull(result)
        assertEquals(0, probes)
    }

    // T-03 / R4 (a): a probe that reports false or null is a definitive
    // failure of the whole read. The read segment must not run and the
    // deadline-exhaustion counter must NOT be charged (it is reserved for an
    // actually exhausted budget, not for a capability answer).
    @Test
    fun probeFalseOrNullSkipsReadAndDoesNotCountExhaustion() {
        for (probeResult in listOf<Boolean?>(false, null)) {
            var reads = 0
            var exhausted = 0
            val result = readWithinSharedBudget<String>(
                remainingBudget = { 40L },
                probeCapability = { probeResult },
                read = { reads++; "A" },
                onDeadlineExhausted = { exhausted++ },
            )
            assertNull("probe=$probeResult must fail the read", result)
            assertEquals("probe=$probeResult must not run the read", 0, reads)
            assertEquals("probe=$probeResult is not deadline exhaustion", 0, exhausted)
        }
    }

    // T-03 / R4 (b) + INFO-4: with an outer budget larger than the documented
    // stall budget, BOTH segments are clamped to DEFAULT_STALL_BUDGET_MS.
    @Test
    fun bothSegmentsAreClampedToTheStallBudget() {
        var probeTimeout = -1L
        var readTimeout = -1L
        val result = readWithinSharedBudget(
            remainingBudget = { 60L },
            probeCapability = { timeout ->
                probeTimeout = timeout
                true
            },
            read = { timeout ->
                readTimeout = timeout
                "A"
            },
        )
        assertEquals("A", result)
        assertEquals("probe must be clamped to the 50ms stall budget", 50L, probeTimeout)
        assertEquals("read must be clamped to the 50ms stall budget", 50L, readTimeout)
    }
}
