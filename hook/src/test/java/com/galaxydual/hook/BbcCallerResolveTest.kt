// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
package com.galaxydual.hook

import java.lang.reflect.Executable
import org.junit.Assert.assertEquals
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
        val resolved: List<Executable> = BbcInjector.resolveCallers(fakeLoader()) { logs.add(it) }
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
        val resolved = BbcInjector.resolveCallers(FakeClassLoader(emptyMap())) { logs.add(it) }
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
            BbcInjector.resolveCallers(fakeLoader(includeActivity = false)) { logs.add(it) }
                .filterNotNull()
        // Only the DAUtility(boolean) caller survives: one missing class
        // must not block the independent specs (legacy callee-only fallback
        // is preserved by the empty/partial list, never by throwing).
        assertEquals(1, resolved.size)
        assertEquals("getWhiteListPkgs", resolved[0].name)
        assertEquals(listOf(java.lang.Boolean.TYPE), resolved[0].parameterTypes.toList())
        assertEquals(2, logs.size)
    }
}
