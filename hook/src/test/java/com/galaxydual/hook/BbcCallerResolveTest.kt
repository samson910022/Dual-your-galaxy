// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
package com.galaxydual.hook

import java.lang.reflect.Executable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

// Locks BbcInjector.resolveCallers candidate specs (issue #10, PR4 Stage A):
// the DAAgent 3.3.00.0 static inventory (docs/HOOK.md §1.2) found a second
// direct static caller, DAUtility#getWhiteListPkgs(Z), beside
// DualAppActivity#getAvailableApps. The boolean-parameter spec must exist,
// the two DualAppActivity zero-arg specs must be retained, and unresolvable
// specs are skipped without throwing. Fake classes loaded through a fake
// ClassLoader stand in for the Samsung classes; this proves reflection
// resolution only, never ART inlining (DEVICE-UNVERIFIED).
class BbcCallerResolveTest {

    private class FakeActivity {
        @Suppress("unused")
        fun getAvailableApps(): ArrayList<String> = arrayListOf()

        @Suppress("unused")
        fun updateDualAppList() {}
    }

    private class FakeUtility {
        // Zero-arg decoy: resolution must pick the boolean overload, proving
        // the (boolean) parameter-type spec is actually used.
        @Suppress("unused")
        fun getWhiteListPkgs(): ArrayList<String> = arrayListOf()

        @Suppress("unused")
        fun getWhiteListPkgs(flag: Boolean): ArrayList<String> = arrayListOf()
    }

    private class FakeClassLoader(
        private val byName: Map<String, Class<*>>,
    ) : ClassLoader(BbcCallerResolveTest::class.java.classLoader) {
        override fun loadClass(name: String): Class<*> =
            byName[name] ?: throw ClassNotFoundException(name)
    }

    private class FakeActivityMissingUpdate {
        @Suppress("unused")
        fun getAvailableApps(): ArrayList<String> = arrayListOf()
        // updateDualAppList intentionally missing (wrong shape on existing class)
    }

    private class FakeUtilityBoxedOnly {
        // Boxed Boolean decoy: must NOT satisfy the primitive Boolean.TYPE spec.
        @Suppress("unused")
        fun getWhiteListPkgs(flag: Boolean?): ArrayList<String> = arrayListOf()
    }

    private fun fakeLoader(includeActivity: Boolean = true, includeUtility: Boolean = true): ClassLoader {
        val byName = HashMap<String, Class<*>>()
        if (includeActivity) byName[BbcInjector.DUAL_APP_ACTIVITY_CLASS] = FakeActivity::class.java
        if (includeUtility) byName[BbcInjector.DA_UTILITY_CLASS] = FakeUtility::class.java
        return FakeClassLoader(byName)
    }

    @Test
    fun callerSpecsContainDualAppActivityZeroArgAndDaUtilityBoolean() {
        assertEquals(
            listOf(
                BbcInjector.CallerSpec(
                    "com.samsung.android.da.daagent.activity.DualAppActivity",
                    "getAvailableApps",
                    emptyList(),
                ),
                BbcInjector.CallerSpec(
                    "com.samsung.android.da.daagent.activity.DualAppActivity",
                    "updateDualAppList",
                    emptyList(),
                ),
                BbcInjector.CallerSpec(
                    "com.samsung.android.da.daagent.utils.DAUtility",
                    "getWhiteListPkgs",
                    listOf(java.lang.Boolean.TYPE),
                ),
            ),
            BbcInjector.BBC_CALLER_SPECS,
        )
    }

    @Test
    fun resolveCallersResolvesAllSpecsIncludingBooleanOverload() {
        val logs = mutableListOf<String>()
        val resolved: List<Executable> = BbcInjector.resolveCallers(
            fakeLoader(),
            { logs.add(it) },
            BbcInjector.BBC_CALLER_SPECS,
        )
            .filterNotNull()
        assertEquals(3, resolved.size)
        assertEquals("getAvailableApps", resolved[0].name)
        assertEquals(FakeActivity::class.java, resolved[0].declaringClass)
        assertEquals(0, resolved[0].parameterCount)
        assertEquals("updateDualAppList", resolved[1].name)
        assertEquals(FakeActivity::class.java, resolved[1].declaringClass)
        assertEquals(0, resolved[1].parameterCount)
        assertEquals("getWhiteListPkgs", resolved[2].name)
        assertEquals(FakeUtility::class.java, resolved[2].declaringClass)
        // The boolean overload, not the zero-arg decoy.
        assertEquals(listOf(java.lang.Boolean.TYPE), resolved[2].parameterTypes.toList())
        assertTrue(logs.isEmpty())
    }

    @Test
    fun resolveCallersSkipsUnresolvableSpecsWithoutThrowing() {
        val logs = mutableListOf<String>()
        val resolved = BbcInjector.resolveCallers(
            FakeClassLoader(emptyMap()),
            { logs.add(it) },
            BbcInjector.BBC_CALLER_SPECS,
        )
        assertTrue(resolved.isEmpty())
        assertEquals(
            listOf(
                "BBC-SPIKE caller: com.samsung.android.da.daagent.activity.DualAppActivity#getAvailableApps not found; skipped",
                "BBC-SPIKE caller: com.samsung.android.da.daagent.activity.DualAppActivity#updateDualAppList not found; skipped",
                "BBC-SPIKE caller: com.samsung.android.da.daagent.utils.DAUtility#getWhiteListPkgs not found; skipped",
            ),
            logs,
        )
    }

    @Test
    fun resolveCallersContinuesPastMissingActivityClass() {
        val logs = mutableListOf<String>()
        val resolved: List<Executable> =
            BbcInjector.resolveCallers(
                fakeLoader(includeActivity = false),
                { logs.add(it) },
                BbcInjector.BBC_CALLER_SPECS,
            )
                .filterNotNull()
        // Only the DAUtility(boolean) caller survives: one missing class
        // must not block the independent specs (legacy callee-only fallback
        // is preserved by the empty/partial list, never by throwing).
        assertEquals(1, resolved.size)
        assertEquals("getWhiteListPkgs", resolved[0].name)
        assertEquals(listOf(java.lang.Boolean.TYPE), resolved[0].parameterTypes.toList())
        assertEquals(2, logs.size)
    }

    @Test
    fun productionDeoptSpecsContainOnlyLegacyActivityCandidates() {
        assertEquals(
            listOf(
                BbcInjector.CallerSpec(
                    "com.samsung.android.da.daagent.activity.DualAppActivity",
                    "getAvailableApps",
                    emptyList(),
                ),
                BbcInjector.CallerSpec(
                    "com.samsung.android.da.daagent.activity.DualAppActivity",
                    "updateDualAppList",
                    emptyList(),
                ),
            ),
            BbcInjector.BBC_PRODUCTION_DEOPT_SPECS,
        )
    }

    @Test
    fun resolveCallersContinuesPastMissingUtilityClass() {
        val logs = mutableListOf<String>()
        val resolved: List<Executable?> = BbcInjector.resolveCallers(
            fakeLoader(includeActivity = true, includeUtility = false),
            { logs.add(it) },
            BbcInjector.BBC_CALLER_SPECS,
        )
        val present = resolved.filterNotNull()
        assertEquals(2, present.size)
        assertEquals("getAvailableApps", present[0].name)
        assertEquals(FakeActivity::class.java, present[0].declaringClass)
        assertEquals(0, present[0].parameterCount)
        assertEquals("updateDualAppList", present[1].name)
        assertEquals(FakeActivity::class.java, present[1].declaringClass)
        assertEquals(0, present[1].parameterCount)
        assertEquals(
            listOf(
                "BBC-SPIKE caller: com.samsung.android.da.daagent.utils.DAUtility#getWhiteListPkgs not found; skipped",
            ),
            logs,
        )
    }

    @Test
    fun resolveCallersSkipsMissingMethodOnExistingClass() {
        val loader = FakeClassLoader(
            mapOf(
                BbcInjector.DUAL_APP_ACTIVITY_CLASS to FakeActivityMissingUpdate::class.java,
                BbcInjector.DA_UTILITY_CLASS to FakeUtility::class.java,
            ),
        )
        val logs = mutableListOf<String>()
        val resolved: List<Executable> = BbcInjector.resolveCallers(
            loader,
            { logs.add(it) },
            BbcInjector.BBC_CALLER_SPECS,
        )
            .filterNotNull()
        // getAvailableApps and DAUtility(boolean) survive; updateDualAppList is
        // missing on the existing Activity class and must be skipped without throw.
        assertEquals(2, resolved.size)
        assertEquals("getAvailableApps", resolved[0].name)
        assertEquals(FakeActivityMissingUpdate::class.java, resolved[0].declaringClass)
        assertEquals("getWhiteListPkgs", resolved[1].name)
        assertEquals(listOf(java.lang.Boolean.TYPE), resolved[1].parameterTypes.toList())
        assertEquals(
            listOf(
                "BBC-SPIKE caller: com.samsung.android.da.daagent.activity.DualAppActivity#updateDualAppList not found; skipped",
            ),
            logs,
        )
    }

    @Test
    fun resolveCallersRejectsBoxedBooleanWhenSpecRequiresPrimitive() {
        val loader = FakeClassLoader(
            mapOf(
                BbcInjector.DUAL_APP_ACTIVITY_CLASS to FakeActivity::class.java,
                BbcInjector.DA_UTILITY_CLASS to FakeUtilityBoxedOnly::class.java,
            ),
        )
        val logs = mutableListOf<String>()
        val resolved: List<Executable> = BbcInjector.resolveCallers(
            loader,
            { logs.add(it) },
            BbcInjector.BBC_CALLER_SPECS,
        )
            .filterNotNull()
        // The boxed-Boolean decoy must NOT satisfy the primitive Boolean.TYPE spec.
        assertEquals(2, resolved.size)
        assertEquals("getAvailableApps", resolved[0].name)
        assertEquals("updateDualAppList", resolved[1].name)
        assertTrue(resolved.none { it.declaringClass == FakeUtilityBoxedOnly::class.java })
        assertEquals(
            listOf(
                "BBC-SPIKE caller: com.samsung.android.da.daagent.utils.DAUtility#getWhiteListPkgs not found; skipped",
            ),
            logs,
        )
    }

    @Test
    fun resolveCallersLoggerThrowingOnSkipDoesNotEscapeAndAttemptsAllSpecs() {
        val logs = mutableListOf<String>()
        val resolved = BbcInjector.resolveCallers(
            FakeClassLoader(emptyMap()),
            { msg ->
                logs.add(msg)
                throw RuntimeException("logger boom")
            },
            BbcInjector.BBC_CALLER_SPECS,
        )
        // Never throws; every spec was attempted despite the throwing logger.
        assertTrue(resolved.isEmpty())
        assertEquals(
            listOf(
                "BBC-SPIKE caller: com.samsung.android.da.daagent.activity.DualAppActivity#getAvailableApps not found; skipped",
                "BBC-SPIKE caller: com.samsung.android.da.daagent.activity.DualAppActivity#updateDualAppList not found; skipped",
                "BBC-SPIKE caller: com.samsung.android.da.daagent.utils.DAUtility#getWhiteListPkgs not found; skipped",
            ),
            logs,
        )
    }

    @Test
    fun productionResolvedCallersAreOnlyDeoptTargets() {
        val loader = fakeLoader()
        val resolved = BbcInjector.resolveCallers(loader, { }, BbcInjector.BBC_PRODUCTION_DEOPT_SPECS)
            .filterNotNull()
        assertEquals(2, resolved.size)
        assertEquals("getAvailableApps", resolved[0].name)
        assertEquals("updateDualAppList", resolved[1].name)
        assertTrue(resolved.none { it.declaringClass == FakeUtility::class.java })

        val callee = String::class.java.getMethod("length")
        val deoptTargets = mutableListOf<Executable>()
        val hookCalls = mutableListOf<Pair<java.lang.reflect.Method, String>>()
        val hookLogs = mutableListOf<String>()

        val installed = HookInstaller.installWithCallers(
            callee,
            BbcInjector.BBC_HOOK_ID,
            resolved,
            { target -> deoptTargets.add(target); true },
            { method, hookId -> hookCalls.add(method to hookId) },
            { hookLogs.add(it) },
        )

        assertTrue(installed)
        // Only the 2 production Activity callers are deoptimized, then the callee.
        assertEquals(3, deoptTargets.size)
        assertSame(resolved[0], deoptTargets[0])
        assertSame(resolved[1], deoptTargets[1])
        assertSame(callee, deoptTargets[2])
        // Hook installed once for the callee with the BBC hook id.
        assertEquals(1, hookCalls.size)
        assertSame(callee, hookCalls[0].first)
        assertEquals(BbcInjector.BBC_HOOK_ID, hookCalls[0].second)
    }

    private class FakeActivityWrongSignature {
        @Suppress("unused")
        fun getAvailableApps(): ArrayList<String> = arrayListOf()

        // Same name as spec but wrong parameter type: must NOT resolve.
        @Suppress("unused")
        fun updateDualAppList(ignored: String) {}
    }

    @Test
    fun resolveCallersSkipsWrongSignatureOnExistingClass() {
        val loader = FakeClassLoader(
            mapOf(
                BbcInjector.DUAL_APP_ACTIVITY_CLASS to FakeActivityWrongSignature::class.java,
                BbcInjector.DA_UTILITY_CLASS to FakeUtility::class.java,
            ),
        )
        val logs = mutableListOf<String>()
        val resolved: List<Executable> = BbcInjector.resolveCallers(
            loader,
            { logs.add(it) },
            BbcInjector.BBC_CALLER_SPECS,
        ).filterNotNull()
        // Wrong-signature updateDualAppList is skipped; others still resolve.
        assertEquals(2, resolved.size)
        assertEquals("getAvailableApps", resolved[0].name)
        assertEquals(FakeActivityWrongSignature::class.java, resolved[0].declaringClass)
        assertEquals("getWhiteListPkgs", resolved[1].name)
        assertEquals(listOf(java.lang.Boolean.TYPE), resolved[1].parameterTypes.toList())
        assertEquals(
            listOf(
                "BBC-SPIKE caller: com.samsung.android.da.daagent.activity.DualAppActivity#updateDualAppList not found; skipped",
            ),
            logs,
        )
    }

    @Test
    fun resolveCallersBadSpecsIteratorDoesNotThrow() {
        val badSpecs = object : List<BbcInjector.CallerSpec> {
            override val size: Int = 1
            override fun contains(element: BbcInjector.CallerSpec): Boolean = false
            override fun containsAll(elements: Collection<BbcInjector.CallerSpec>): Boolean = false
            override fun get(index: Int): BbcInjector.CallerSpec = throw AssertionError("unexpected get")
            override fun indexOf(element: BbcInjector.CallerSpec): Int = -1
            override fun isEmpty(): Boolean = false
            override fun iterator(): Iterator<BbcInjector.CallerSpec> = throw RuntimeException("iterator boom")
            override fun lastIndexOf(element: BbcInjector.CallerSpec): Int = -1
            override fun listIterator(): ListIterator<BbcInjector.CallerSpec> = throw RuntimeException("listIterator boom")
            override fun listIterator(index: Int): ListIterator<BbcInjector.CallerSpec> = throw RuntimeException("listIterator boom")
            override fun subList(fromIndex: Int, toIndex: Int): List<BbcInjector.CallerSpec> = emptyList()
        }
        val logs = mutableListOf<String>()
        val resolved = BbcInjector.resolveCallers(fakeLoader(), { logs.add(it) }, badSpecs)
        assertTrue(resolved.isEmpty())
        assertTrue(logs.isEmpty())
    }
}
