// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
//
// PR5 Phase B2 (#80): App 端 pre-activation opt-in 寫入 API 的 JVM 綁定測試。
// - 缺席/讀取失敗 -> false（未 opt-in，fail-closed）。
// - 單鍵 commit -> Confirmed(true)；commit(false)/throw -> Unknown（不謊稱成功）。
// - 寫入只碰 POLICY_KEY_BBC_PREACTIVATION_OPTIN，絕不碰 packages/version/migration marker。
// - 同步 commit、不是 apply()；與既有 BBC opt-out 同一 dual_policy group/鎖。
// 以太坊後端為 in-memory SharedPreferences fake（JVM 無 Robolectric）；跨行程可見性
// 仍需 on-device 證明（DEVICE-UNVERIFIED，見 HookPolicyStore 檔頭）。
package com.galaxydual.plus

import android.content.SharedPreferences
import com.galaxydual.hook.BbcPreactivationHookReader
import com.galaxydual.hook.PolicySource
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HookPolicyStorePreactivationTest {

    private companion object {
        const val OPTIN_KEY = "bbc_preactivation_optin"
        val EPOCH_KEY = PolicySource.POLICY_KEY_BBC_CONSENT_EPOCH
        val GRANTED_EPOCH_KEY = PolicySource.POLICY_KEY_BBC_CONSENT_GRANTED_EPOCH
    }

    // 與 HookPolicyRemoteStoreTest.RecordingPrefs 同類型的精簡 fake：
    // commit() 先 flush 樂觀 mMap 再回 success/throw（模擬 RemotePreferences），
    // 並記錄所有 put*/remove/clear，用來證明 opt-in 寫入是真正的單鍵寫入。
    private class OptinPrefs : SharedPreferences {
        val data = linkedMapOf<String, Any?>()
        var commitCalls = 0
            private set
        var applyCalls = 0
            private set
        var commitSucceeds = true
        var commitThrows = false
        /**
         * A daemon may persist and then lose the reply (pinned by
         * persistedThenReplyThrows_isUnknownEvenThoughKeyIsVisible). false models
         * the opposite case: a commit the daemon REFUSED, so no key is durable.
         */
        var flushOnFailedCommit = true
        var booleanReadThrows = false
        /** Copy-obtain failure: getAll() throws, so NO single prefs copy exists. */
        var allThrows = false
        // Throwing-prefs mode for the PR3 epoch getLong (mirrors booleanReadThrows).
        var longReadThrows = false
        var longReadThrowsCancellation = false
        val writtenKeys = mutableListOf<String>()
        val removedKeys = mutableListOf<String>()
        var clearCalls = 0
            private set

        override fun getAll(): MutableMap<String, *> {
            if (allThrows) throw RuntimeException("getAll copy failed")
            return LinkedHashMap(data)
        }
        override fun getString(key: String?, defValue: String?): String? =
            if (data[key] is String) data[key] as String else defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return data[key] as? MutableSet<String> ?: defValues
        }
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long {
            if (longReadThrowsCancellation) throw CancellationException("long read cancelled")
            if (longReadThrows) throw RuntimeException("long read failed")
            return (data[key] as? Long) ?: defValue
        }
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean {
            if (booleanReadThrows) throw RuntimeException("boolean read failed")
            return (data[key] as? Boolean) ?: defValue
        }
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private val removed = mutableSetOf<String>()
            private var clearAll = false

            private fun put(key: String?, value: Any?): SharedPreferences.Editor {
                writtenKeys.add(key!!)
                pending[key] = value
                removed.remove(key)
                return this
            }

            override fun putString(key: String?, value: String?) = put(key, value)
            override fun putStringSet(key: String?, values: MutableSet<String>?) = put(key, values?.toSet())
            override fun putInt(key: String?, value: Int) = put(key, value)
            override fun putLong(key: String?, value: Long) = put(key, value)
            override fun putFloat(key: String?, value: Float) = put(key, value)
            override fun putBoolean(key: String?, value: Boolean) = put(key, value)
            override fun remove(key: String?): SharedPreferences.Editor {
                removedKeys.add(key!!)
                pending.remove(key)
                removed.add(key)
                return this
            }
            override fun clear(): SharedPreferences.Editor {
                clearCalls++
                clearAll = true
                pending.clear()
                return this
            }
            override fun commit(): Boolean {
                if (commitSucceeds || flushOnFailedCommit) flush()
                commitCalls++
                if (commitThrows) throw RuntimeException("commit binder dead")
                return commitSucceeds
            }
            override fun apply() {
                flush()
                applyCalls++
            }

            private fun flush() {
                if (clearAll) data.clear()
                for (k in removed) data.remove(k)
                for ((k, v) in pending) data[k] = v
                pending.clear()
                removed.clear()
                clearAll = false
            }
        }
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    @Test
    fun optinKeyLiteralIsStable() {
        assertEquals("dual_policy", PolicySource.POLICY_PREFS_NAME)
        assertEquals(OPTIN_KEY, PolicySource.POLICY_KEY_BBC_PREACTIVATION_OPTIN)
        // PR3 Stage 1 frozen literals (app side pins the same strings it writes).
        assertEquals("bbc_consent_epoch", EPOCH_KEY)
        assertEquals("bbc_consent_granted_epoch", GRANTED_EPOCH_KEY)
    }

    @Test
    fun absentOptinReadsFalseWithoutAnyWrite() {
        val prefs = OptinPrefs()
        val store = remoteHookPolicyStore { prefs }
        assertFalse("absent opt-in key must mean NOT opted in", store.isBbcPreactivationOptIn())
        assertEquals(0, prefs.commitCalls)
        assertTrue(prefs.writtenKeys.isEmpty())
    }

    @Test
    fun confirmedOptinWriteIsSingleCommitAndVisibleToNewStore() {
        val prefs = OptinPrefs()
        val store = remoteHookPolicyStore { prefs }
        val outcome = store.setBbcPreactivationOptInDetailed(true)
        assertEquals(BbcWriteOutcome.Confirmed(true), outcome)
        assertTrue("legacy Boolean wrapper must agree with Confirmed", store.setBbcPreactivationOptIn(true))
        assertEquals(2, prefs.commitCalls)
        assertEquals("must use synchronous commit, never apply", 0, prefs.applyCalls)
        assertEquals(listOf(OPTIN_KEY, OPTIN_KEY), prefs.writtenKeys)
        assertTrue(store.isBbcPreactivationOptIn())
        assertTrue("a fresh store over the same group must see the opt-in",
            remoteHookPolicyStore { prefs }.isBbcPreactivationOptIn())
    }

    // --- Phase 2 marker invariant: BEHAVIOUR, not source text ----------------

    @Test
    fun consentGrantWritesOptinAndMarkerInOneCommit() {
        val prefs = OptinPrefs()
        prefs.data[EPOCH_KEY] = 7L // preset current epoch: granted must stamp THIS value
        val store = remoteHookPolicyStore { prefs }

        assertEquals(BbcWriteOutcome.Confirmed(true), store.setBbcConsentGrantDetailed())

        assertEquals("one edit, one synchronous commit", 1, prefs.commitCalls)
        assertEquals("never apply(): the grant must be durable before its callback",
            0, prefs.applyCalls)
        assertEquals(
            "opt-in, app-only marker AND BOTH epoch keys in the SAME commit",
            listOf(OPTIN_KEY, BBC_ENABLE_PENDING_PREF_KEY, EPOCH_KEY, GRANTED_EPOCH_KEY),
            prefs.writtenKeys,
        )
        assertEquals(true, prefs.data[OPTIN_KEY])
        assertEquals(true, prefs.data[BBC_ENABLE_PENDING_PREF_KEY])
        assertEquals("granted must snapshot the preset current epoch",
            7L, prefs.data[GRANTED_EPOCH_KEY])
        assertEquals("grant must not move the current epoch", 7L, prefs.data[EPOCH_KEY])
    }

    @Test
    fun runtimeWriteClearsMarkerInOneCommit() {
        val prefs = OptinPrefs()
        prefs.data[OPTIN_KEY] = true
        prefs.data[BBC_ENABLE_PENDING_PREF_KEY] = true // enable still owed after grant
        prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED] = true
        prefs.data[EPOCH_KEY] = 4L
        prefs.data[GRANTED_EPOCH_KEY] = 4L
        val store = remoteHookPolicyStore { prefs }

        assertEquals(
            BbcWriteOutcome.Confirmed(false),
            store.setBbcRuntimeAndEnablePendingDetailed(false),
        )

        assertEquals(1, prefs.commitCalls)
        assertEquals(0, prefs.applyCalls)
        assertEquals(
            "runtime OFF, marker clear AND BOTH epoch keys in the SAME commit",
            listOf(
                PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED,
                BBC_ENABLE_PENDING_PREF_KEY,
                EPOCH_KEY,
                GRANTED_EPOCH_KEY,
            ),
            prefs.writtenKeys,
        )
        assertEquals(false, prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED])
        assertEquals(false, prefs.data[BBC_ENABLE_PENDING_PREF_KEY])
        assertEquals("the opt-in grant is untouched by a runtime OFF", true, prefs.data[OPTIN_KEY])
        assertEquals("OFF must saturated-increment current in the same commit",
            5L, prefs.data[EPOCH_KEY])
        assertEquals("OFF pins granted to nextEpoch-1 (=4 here; optIn kept)",
            4L, prefs.data[GRANTED_EPOCH_KEY])
    }

    @Test
    fun refusedConsentGrantCommitLeavesNeitherKeyDurable() {
        val prefs = OptinPrefs()
        prefs.data[EPOCH_KEY] = 3L
        prefs.commitSucceeds = false
        prefs.flushOnFailedCommit = false // the daemon refused the write entirely
        val store = remoteHookPolicyStore { prefs }

        assertTrue(store.setBbcConsentGrantDetailed() is BbcWriteOutcome.Unknown)
        assertEquals(1, prefs.commitCalls)
        assertFalse("no opt-in may be durable after a refused commit", prefs.data.containsKey(OPTIN_KEY))
        assertFalse("no enable marker may be durable after a refused commit",
            prefs.data.containsKey(BBC_ENABLE_PENDING_PREF_KEY))
        assertFalse("no granted-epoch stamp may be durable after a refused commit",
            prefs.data.containsKey(GRANTED_EPOCH_KEY))
        assertEquals("the preset current epoch must be untouched", 3L, prefs.data[EPOCH_KEY])
    }

    @Test
    fun refusedRuntimeCommitDoesNotClearTheMarker() {
        val prefs = OptinPrefs()
        prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED] = true
        prefs.data[BBC_ENABLE_PENDING_PREF_KEY] = true
        prefs.commitSucceeds = false
        prefs.flushOnFailedCommit = false
        val store = remoteHookPolicyStore { prefs }

        assertTrue(store.setBbcRuntimeAndEnablePendingDetailed(false) is BbcWriteOutcome.Unknown)
        assertEquals(1, prefs.commitCalls)
        assertEquals(true, prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED])
        assertEquals("the still-owed enable must survive a refused runtime write",
            true, prefs.data[BBC_ENABLE_PENDING_PREF_KEY])
        assertFalse("no epoch increment may be durable after a refused OFF commit",
            prefs.data.containsKey(EPOCH_KEY))
        assertFalse("no granted overwrite may be durable after a refused OFF commit",
            prefs.data.containsKey(GRANTED_EPOCH_KEY))
    }

    @Test
    fun runtimeEnableTrue_neverIncrementsEpochNorWritesGranted() {
        val prefs = OptinPrefs()
        prefs.data[EPOCH_KEY] = 4L
        prefs.data[GRANTED_EPOCH_KEY] = 4L
        prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED] = false
        val store = remoteHookPolicyStore { prefs }

        assertEquals(
            BbcWriteOutcome.Confirmed(true),
            store.setBbcRuntimeAndEnablePendingDetailed(true),
        )

        assertEquals(1, prefs.commitCalls)
        assertEquals(
            "an enable writes only runtime+pending — no epoch key at all",
            listOf(PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED, BBC_ENABLE_PENDING_PREF_KEY),
            prefs.writtenKeys,
        )
        assertEquals(4L, prefs.data[EPOCH_KEY])
        assertEquals(4L, prefs.data[GRANTED_EPOCH_KEY])
    }

    // Stage 2 review Minor-3: pin the enabled==true short-circuit itself, not
    // just its "writes nothing" outcome. The fake throws on ANY getLong, so
    // this only succeeds if the runtime writer never reads the epoch at all
    // when enabling (consumer enable / resync refill must not be blocked by a
    // corrupt epoch read, and must never increment it).
    @Test
    fun runtimeEnableTrue_epochReadThrows_stillSucceedsAndNeverTouchesEpoch() {
        val prefs = OptinPrefs()
        prefs.data[EPOCH_KEY] = 4L
        prefs.data[GRANTED_EPOCH_KEY] = 4L
        prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED] = false
        prefs.longReadThrows = true
        val store = remoteHookPolicyStore { prefs }

        assertEquals(
            BbcWriteOutcome.Confirmed(true),
            store.setBbcRuntimeAndEnablePendingDetailed(true),
        )

        assertEquals(1, prefs.commitCalls)
        assertEquals(
            "an enable writes only runtime+pending — no epoch key at all",
            listOf(PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED, BBC_ENABLE_PENDING_PREF_KEY),
            prefs.writtenKeys,
        )
        assertFalse("enabled=true must not write the current epoch", EPOCH_KEY in prefs.writtenKeys)
        assertFalse("enabled=true must not write the granted epoch", GRANTED_EPOCH_KEY in prefs.writtenKeys)
        assertEquals(4L, prefs.data[EPOCH_KEY])
        assertEquals(4L, prefs.data[GRANTED_EPOCH_KEY])
    }

    @Test
    fun runtimeOffAtSaturation_keepsMaxCurrentAndForcesGrantedToMaxMinusOne() {
        val prefs = OptinPrefs()
        prefs.data[OPTIN_KEY] = true
        prefs.data[EPOCH_KEY] = Long.MAX_VALUE
        prefs.data[GRANTED_EPOCH_KEY] = Long.MAX_VALUE
        val store = remoteHookPolicyStore { prefs }

        assertEquals(
            BbcWriteOutcome.Confirmed(false),
            store.setBbcRuntimeAndEnablePendingDetailed(false),
        )

        assertEquals(1, prefs.commitCalls)
        assertEquals(
            listOf(
                PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED,
                BBC_ENABLE_PENDING_PREF_KEY,
                EPOCH_KEY,
                GRANTED_EPOCH_KEY,
            ),
            prefs.writtenKeys,
        )
        assertEquals("current saturates at MAX (no wrap)", Long.MAX_VALUE, prefs.data[EPOCH_KEY])
        assertEquals("granted is forced to MAX-1 so revoked state holds",
            Long.MAX_VALUE - 1L, prefs.data[GRANTED_EPOCH_KEY])
    }

    // --- PR #96 P2-1: negative / inconsistent epoch pairs must fail closed ---

    @Test
    fun grantWithNegativeCurrent_abortsUnknownAndWritesNothing() {
        // Optin ABSENT variant: a negative current must abort BEFORE any editor.
        val absent = OptinPrefs()
        absent.data[EPOCH_KEY] = -1L
        absent.data[GRANTED_EPOCH_KEY] = 3L
        absent.data[BBC_ENABLE_PENDING_PREF_KEY] = false
        assertTrue(
            remoteHookPolicyStore { absent }.setBbcConsentGrantDetailed() is BbcWriteOutcome.Unknown,
        )
        assertEquals("no commit may be entered for a negative current epoch", 0, absent.commitCalls)
        assertTrue("no key may be put for a negative current epoch", absent.writtenKeys.isEmpty())
        assertFalse("optin must stay absent", absent.data.containsKey(OPTIN_KEY))
        assertEquals(false, absent.data[BBC_ENABLE_PENDING_PREF_KEY])
        assertEquals(3L, absent.data[GRANTED_EPOCH_KEY])
        assertEquals(-1L, absent.data[EPOCH_KEY])

        // Optin TRUE variant: pre-existing values likewise stay untouched.
        val granted = OptinPrefs()
        granted.data[OPTIN_KEY] = true
        granted.data[EPOCH_KEY] = -1L
        granted.data[BBC_ENABLE_PENDING_PREF_KEY] = false
        assertTrue(
            remoteHookPolicyStore { granted }.setBbcConsentGrantDetailed() is BbcWriteOutcome.Unknown,
        )
        assertEquals(0, granted.commitCalls)
        assertTrue(granted.writtenKeys.isEmpty())
        assertEquals(true, granted.data[OPTIN_KEY])
        assertEquals(false, granted.data[BBC_ENABLE_PENDING_PREF_KEY])
        assertFalse("granted must stay absent", granted.data.containsKey(GRANTED_EPOCH_KEY))
        assertEquals(-1L, granted.data[EPOCH_KEY])
    }

    @Test
    fun grantWritesBothEpochKeysSameCommit() {
        // Preset current=5: the grant certifies BOTH epoch keys in one commit.
        val prefs = OptinPrefs()
        prefs.data[EPOCH_KEY] = 5L
        prefs.data[GRANTED_EPOCH_KEY] = 2L
        val store = remoteHookPolicyStore { prefs }

        assertEquals(BbcWriteOutcome.Confirmed(true), store.setBbcConsentGrantDetailed())
        assertEquals(1, prefs.commitCalls)
        assertEquals(
            listOf(OPTIN_KEY, BBC_ENABLE_PENDING_PREF_KEY, EPOCH_KEY, GRANTED_EPOCH_KEY),
            prefs.writtenKeys,
        )
        assertEquals(5L, prefs.data[EPOCH_KEY])
        assertEquals(5L, prefs.data[GRANTED_EPOCH_KEY])
        val snap = remoteHookPolicyStore { prefs }.readBbcConsentAuthoritative()
        assertTrue(snap.coherent)
        assertEquals(BbcOptInValue.TRUE, snap.optIn)
        assertEquals(5L, snap.consentEpoch)
        assertEquals(5L, snap.grantedConsentEpoch)
        assertTrue(BbcPreactivationHookReader.effectOpen(true, prefs))

        // Absent current normalizes to 0 and is now durably written as 0 too.
        val fresh = OptinPrefs()
        assertEquals(
            BbcWriteOutcome.Confirmed(true),
            remoteHookPolicyStore { fresh }.setBbcConsentGrantDetailed(),
        )
        assertEquals(1, fresh.commitCalls)
        assertEquals(
            listOf(OPTIN_KEY, BBC_ENABLE_PENDING_PREF_KEY, EPOCH_KEY, GRANTED_EPOCH_KEY),
            fresh.writtenKeys,
        )
        assertEquals(0L, fresh.data[EPOCH_KEY])
        assertEquals(0L, fresh.data[GRANTED_EPOCH_KEY])
    }

    @Test
    fun grantHealsNegativeGranted() {
        val prefs = OptinPrefs()
        prefs.data[OPTIN_KEY] = true
        prefs.data[EPOCH_KEY] = 5L
        prefs.data[GRANTED_EPOCH_KEY] = -3L
        prefs.data[BBC_ENABLE_PENDING_PREF_KEY] = false
        // Pre-grant the corrupt granted epoch masks the whole snapshot.
        assertFalse(remoteHookPolicyStore { prefs }.readBbcConsentAuthoritative().coherent)

        assertEquals(
            BbcWriteOutcome.Confirmed(true),
            remoteHookPolicyStore { prefs }.setBbcConsentGrantDetailed(),
        )
        assertEquals(
            listOf(OPTIN_KEY, BBC_ENABLE_PENDING_PREF_KEY, EPOCH_KEY, GRANTED_EPOCH_KEY),
            prefs.writtenKeys,
        )
        assertEquals(5L, prefs.data[EPOCH_KEY])
        assertEquals("grant overwrites a negative granted epoch", 5L, prefs.data[GRANTED_EPOCH_KEY])
        val snap = remoteHookPolicyStore { prefs }.readBbcConsentAuthoritative()
        assertTrue(snap.coherent)
        assertEquals(5L, snap.consentEpoch)
        assertEquals(5L, snap.grantedConsentEpoch)
        assertTrue(BbcPreactivationHookReader.effectOpen(true, prefs))
    }

    @Test
    fun offWithNegativeCurrent_neverRestoresMatchingPair() {
        // Loop -1 and -3 (granted ABSENT, optin=true): -1 alone cannot tell a
        // reset-to-0 from the old +1 climb (both yield current=0, granted=-1);
        // -3 distinguishes them (reset -> (0,-1); +1 climb -> (-2,-3)).
        for (startCurrent in listOf(-1L, -3L)) {
            val prefs = OptinPrefs()
            prefs.data[OPTIN_KEY] = true
            prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED] = true
            prefs.data[BBC_ENABLE_PENDING_PREF_KEY] = true
            prefs.data[EPOCH_KEY] = startCurrent
            // granted ABSENT (reader default 0): the old OFF wrote 0/0 and resurrected.
            val store = remoteHookPolicyStore { prefs }

            assertEquals(
                BbcWriteOutcome.Confirmed(false),
                store.setBbcRuntimeAndEnablePendingDetailed(false),
            )
            // Pair/gate asserts BEFORE writtenKeys: a wrong pair is the primary
            // diagnostic (the key list is identical for reset and +1-climb mutants).
            assertEquals("negative current $startCurrent revokes to 0, not a +1 climb to ${startCurrent + 1L}",
                0L, prefs.data[EPOCH_KEY])
            assertEquals("granted is pinned to next-1 = -1, masking the snapshot (startCurrent=$startCurrent)",
                -1L, prefs.data[GRANTED_EPOCH_KEY])
            val afterOff = remoteHookPolicyStore { prefs }.readBbcConsentAuthoritative()
            assertFalse("fresh app reader must fail closed on (0,-1) (startCurrent=$startCurrent)",
                afterOff.coherent)
            assertEquals(BbcOptInValue.UNAVAILABLE, afterOff.optIn)
            assertFalse("hook gate must fail closed on (0,-1) (startCurrent=$startCurrent)",
                BbcPreactivationHookReader.effectOpen(true, prefs))
            assertEquals(
                listOf(
                    PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED,
                    BBC_ENABLE_PENDING_PREF_KEY,
                    EPOCH_KEY,
                    GRANTED_EPOCH_KEY,
                ),
                prefs.writtenKeys,
            )

            // A runtime=true write never touches the epochs: still not authorized.
            assertEquals(
                BbcWriteOutcome.Confirmed(true),
                store.setBbcRuntimeAndEnablePendingDetailed(true),
            )
            assertEquals(0L, prefs.data[EPOCH_KEY])
            assertEquals(-1L, prefs.data[GRANTED_EPOCH_KEY])
            assertFalse(remoteHookPolicyStore { prefs }.readBbcConsentAuthoritative().coherent)
            assertFalse(BbcPreactivationHookReader.effectOpen(true, prefs))

            // Two-step recovery: the explicit grant now reads a valid current=0.
            assertEquals(BbcWriteOutcome.Confirmed(true), store.setBbcConsentGrantDetailed())
            assertEquals(0L, prefs.data[EPOCH_KEY])
            assertEquals(0L, prefs.data[GRANTED_EPOCH_KEY])
            val afterGrant = remoteHookPolicyStore { prefs }.readBbcConsentAuthoritative()
            assertTrue(afterGrant.coherent)
            assertEquals(BbcOptInValue.TRUE, afterGrant.optIn)
            assertEquals(0L, afterGrant.consentEpoch)
            assertEquals(0L, afterGrant.grantedConsentEpoch)
            assertTrue(BbcPreactivationHookReader.effectOpen(true, prefs))
        }

        // Legacy mirror: residual PRE_UPGRADE + marker, negative current, granted absent.
        // The legacy OFF seam routes through the same writer and must not revive it.
        val legacy = OptinPrefs()
        legacy.data[PolicySource.POLICY_KEY_INSTALL_CLASSIFICATION] =
            PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING
        legacy.data[PolicySource.POLICY_KEY_BBC_LEGACY_MIGRATED] = true
        legacy.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED] = true
        legacy.data[EPOCH_KEY] = -1L
        val legacyStore = remoteHookPolicyStore { legacy }

        assertEquals(
            BbcWriteOutcome.Confirmed(false),
            legacyStore.setBbcInjectionEnabledDetailed(false),
        )
        assertEquals(0L, legacy.data[EPOCH_KEY])
        assertEquals(-1L, legacy.data[GRANTED_EPOCH_KEY])
        assertFalse(remoteHookPolicyStore { legacy }.readBbcConsentAuthoritative().coherent)
        assertFalse("legacy residual must not resurrect via (0,absent)",
            BbcPreactivationHookReader.effectOpen(true, legacy))

        assertEquals(
            BbcWriteOutcome.Confirmed(true),
            legacyStore.setBbcInjectionEnabledDetailed(true),
        )
        assertEquals(0L, legacy.data[EPOCH_KEY])
        assertEquals(-1L, legacy.data[GRANTED_EPOCH_KEY])
        assertFalse(BbcPreactivationHookReader.effectOpen(true, legacy))

        assertEquals(BbcWriteOutcome.Confirmed(true), legacyStore.setBbcConsentGrantDetailed())
        assertEquals(0L, legacy.data[EPOCH_KEY])
        assertEquals(0L, legacy.data[GRANTED_EPOCH_KEY])
        assertTrue(remoteHookPolicyStore { legacy }.readBbcConsentAuthoritative().coherent)
        assertTrue(BbcPreactivationHookReader.effectOpen(true, legacy))
    }

    @Test
    fun offWithAbsentEpochKeys_legacyInstall_revokesTo1_0_neverResurrects() {
        // Legacy install with NO epoch keys durably written: a reader defaults
        // both to 0 (matching), so the legacy classification opens the gate.
        // OFF must still write BOTH epoch keys (absent current normalizes to 0,
        // next=1, granted=0 -> (1,0)); skipping the epoch writes when current
        // is absent would leave absent/absent == (0,0) and resurrect the gate.
        val prefs = OptinPrefs()
        prefs.data[PolicySource.POLICY_KEY_INSTALL_CLASSIFICATION] =
            PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING
        prefs.data[PolicySource.POLICY_KEY_BBC_LEGACY_MIGRATED] = true
        prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED] = true
        // optin ABSENT and NO epoch keys.
        assertFalse(prefs.data.containsKey(OPTIN_KEY))
        assertFalse(prefs.data.containsKey(EPOCH_KEY))
        assertFalse(prefs.data.containsKey(GRANTED_EPOCH_KEY))
        // Positive control: the legacy gate is open BEFORE the OFF.
        assertTrue("positive control: legacy gate must be open before OFF",
            BbcPreactivationHookReader.effectOpen(true, prefs))
        val store = remoteHookPolicyStore { prefs }

        assertEquals(
            BbcWriteOutcome.Confirmed(false),
            store.setBbcInjectionEnabledDetailed(false),
        )
        // Pair/gate asserts BEFORE writtenKeys (primary diagnostic first).
        assertEquals("absent current normalizes to 0, so OFF advances to 1",
            1L, prefs.data[EPOCH_KEY])
        assertEquals("granted is pinned to next-1 = 0", 0L, prefs.data[GRANTED_EPOCH_KEY])
        assertFalse("hook gate must be closed on (1,0) after OFF",
            BbcPreactivationHookReader.effectOpen(true, prefs))
        assertEquals(
            listOf(
                PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED,
                BBC_ENABLE_PENDING_PREF_KEY,
                EPOCH_KEY,
                GRANTED_EPOCH_KEY,
            ),
            prefs.writtenKeys,
        )

        // An enabled=true write never touches the epochs: pair unchanged, still closed.
        assertEquals(
            BbcWriteOutcome.Confirmed(true),
            store.setBbcInjectionEnabledDetailed(true),
        )
        assertEquals(1L, prefs.data[EPOCH_KEY])
        assertEquals(0L, prefs.data[GRANTED_EPOCH_KEY])
        assertFalse("enabled=true must not resurrect the revoked legacy gate",
            BbcPreactivationHookReader.effectOpen(true, prefs))

        // Explicit grant certifies the current epoch: (1,1), gate opens.
        assertEquals(BbcWriteOutcome.Confirmed(true), store.setBbcConsentGrantDetailed())
        assertEquals(1L, prefs.data[EPOCH_KEY])
        assertEquals(1L, prefs.data[GRANTED_EPOCH_KEY])
        assertTrue("grant must heal (1,0) to (1,1) and open the gate",
            BbcPreactivationHookReader.effectOpen(true, prefs))
    }

    @Test
    fun offWithInconsistentPositivePair_neverResurrects() {
        // (0,1) resurrected to (1,1) and (0,2) to (2,2) under the old writer.
        // The fixed writer pins granted=next-1: (1,0) -> (2,1) -> (3,2).
        for (startGranted in listOf(1L, 2L)) {
            val prefs = OptinPrefs()
            prefs.data[OPTIN_KEY] = true
            prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED] = true
            prefs.data[BBC_ENABLE_PENDING_PREF_KEY] = true
            prefs.data[EPOCH_KEY] = 0L
            prefs.data[GRANTED_EPOCH_KEY] = startGranted
            val store = remoteHookPolicyStore { prefs }

            val expectedPairs = listOf(1L to 0L, 2L to 1L, 3L to 2L)
            for ((expectedCurrent, expectedGranted) in expectedPairs) {
                prefs.writtenKeys.clear()
                assertEquals(
                    BbcWriteOutcome.Confirmed(false),
                    store.setBbcRuntimeAndEnablePendingDetailed(false),
                )
                // Pair/gate asserts BEFORE writtenKeys (primary diagnostic first).
                assertEquals(expectedCurrent, prefs.data[EPOCH_KEY])
                assertEquals(expectedGranted, prefs.data[GRANTED_EPOCH_KEY])
                assertTrue(
                    "repeated OFFs must never reach equality (startGranted=$startGranted)",
                    prefs.data[EPOCH_KEY] != prefs.data[GRANTED_EPOCH_KEY],
                )
                assertFalse(BbcPreactivationHookReader.effectOpen(true, prefs))
                assertEquals(
                    listOf(
                        PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED,
                        BBC_ENABLE_PENDING_PREF_KEY,
                        EPOCH_KEY,
                        GRANTED_EPOCH_KEY,
                    ),
                    prefs.writtenKeys,
                )
            }
        }
    }

    @Test
    fun offAtMaxMinusOne_thenGrantAtMax_thenOff_cycle() {
        val prefs = OptinPrefs()
        prefs.data[OPTIN_KEY] = true
        prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED] = true
        prefs.data[EPOCH_KEY] = Long.MAX_VALUE - 1L
        prefs.data[GRANTED_EPOCH_KEY] = Long.MAX_VALUE - 1L
        val store = remoteHookPolicyStore { prefs }

        // OFF@MAX-1 -> (MAX, MAX-1), revoked by mismatch.
        prefs.writtenKeys.clear()
        assertEquals(
            BbcWriteOutcome.Confirmed(false),
            store.setBbcRuntimeAndEnablePendingDetailed(false),
        )
        assertEquals(
            listOf(
                PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED,
                BBC_ENABLE_PENDING_PREF_KEY,
                EPOCH_KEY,
                GRANTED_EPOCH_KEY,
            ),
            prefs.writtenKeys,
        )
        assertEquals(Long.MAX_VALUE, prefs.data[EPOCH_KEY])
        assertEquals(Long.MAX_VALUE - 1L, prefs.data[GRANTED_EPOCH_KEY])
        assertFalse(BbcPreactivationHookReader.effectOpen(true, prefs))

        // Grant at MAX -> (MAX, MAX), certifying BOTH keys.
        prefs.writtenKeys.clear()
        assertEquals(BbcWriteOutcome.Confirmed(true), store.setBbcConsentGrantDetailed())
        assertEquals(
            listOf(OPTIN_KEY, BBC_ENABLE_PENDING_PREF_KEY, EPOCH_KEY, GRANTED_EPOCH_KEY),
            prefs.writtenKeys,
        )
        assertEquals(Long.MAX_VALUE, prefs.data[EPOCH_KEY])
        assertEquals(Long.MAX_VALUE, prefs.data[GRANTED_EPOCH_KEY])
        assertTrue(BbcPreactivationHookReader.effectOpen(true, prefs))

        // OFF at saturation -> (MAX, MAX-1) again, revoked.
        prefs.writtenKeys.clear()
        assertEquals(
            BbcWriteOutcome.Confirmed(false),
            store.setBbcRuntimeAndEnablePendingDetailed(false),
        )
        assertEquals(
            listOf(
                PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED,
                BBC_ENABLE_PENDING_PREF_KEY,
                EPOCH_KEY,
                GRANTED_EPOCH_KEY,
            ),
            prefs.writtenKeys,
        )
        assertEquals(Long.MAX_VALUE, prefs.data[EPOCH_KEY])
        assertEquals(Long.MAX_VALUE - 1L, prefs.data[GRANTED_EPOCH_KEY])
        assertFalse(BbcPreactivationHookReader.effectOpen(true, prefs))
        val snap = remoteHookPolicyStore { prefs }.readBbcConsentAuthoritative()
        assertTrue(snap.coherent)
        assertEquals(Long.MAX_VALUE, snap.consentEpoch)
        assertEquals(Long.MAX_VALUE - 1L, snap.grantedConsentEpoch)
    }

    @Test
    fun runtimeOffEpochReadThrows_abortsWholeCommitAsUnknown() {
        val prefs = OptinPrefs()
        prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED] = true
        prefs.data[BBC_ENABLE_PENDING_PREF_KEY] = true
        prefs.data[EPOCH_KEY] = 2L // contains() guard passes, then getLong throws
        prefs.data[GRANTED_EPOCH_KEY] = 2L
        prefs.longReadThrows = true
        val store = remoteHookPolicyStore { prefs }

        assertTrue(store.setBbcRuntimeAndEnablePendingDetailed(false) is BbcWriteOutcome.Unknown)

        assertEquals("no commit may be entered when the epoch read fails", 0, prefs.commitCalls)
        assertTrue(prefs.writtenKeys.isEmpty())
        assertEquals(true, prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED])
        assertEquals(true, prefs.data[BBC_ENABLE_PENDING_PREF_KEY])
        assertEquals(2L, prefs.data[EPOCH_KEY])
        assertEquals(2L, prefs.data[GRANTED_EPOCH_KEY])
    }

    @Test
    fun consentGrantEpochReadThrows_abortsWholeCommitAsUnknown() {
        val prefs = OptinPrefs()
        prefs.data[EPOCH_KEY] = 5L
        prefs.longReadThrows = true
        val store = remoteHookPolicyStore { prefs }

        assertTrue(store.setBbcConsentGrantDetailed() is BbcWriteOutcome.Unknown)

        assertEquals(0, prefs.commitCalls)
        assertTrue(prefs.writtenKeys.isEmpty())
        assertFalse(prefs.data.containsKey(OPTIN_KEY))
        assertFalse(prefs.data.containsKey(GRANTED_EPOCH_KEY))
        assertEquals(5L, prefs.data[EPOCH_KEY])
    }

    @Test(expected = CancellationException::class)
    fun runtimeOffEpochReadCancellation_propagatesAndWritesNothing() {
        val prefs = OptinPrefs()
        prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED] = true
        prefs.data[BBC_ENABLE_PENDING_PREF_KEY] = true
        prefs.data[EPOCH_KEY] = 1L
        prefs.longReadThrowsCancellation = true
        try {
            remoteHookPolicyStore { prefs }.setBbcRuntimeAndEnablePendingDetailed(false)
        } finally {
            assertEquals(0, prefs.commitCalls)
            assertEquals(true, prefs.data[PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED])
            assertEquals(true, prefs.data[BBC_ENABLE_PENDING_PREF_KEY])
            assertEquals(1L, prefs.data[EPOCH_KEY])
        }
    }

    // Final-review Minor-4: the grant-side twin of the runtime CE pin above.
    // The grant lambda reads the current epoch (to stamp granted) BEFORE
    // building its editor, so a CancellationException from that read must
    // propagate untouched (never collapsed to Unknown) with zero writes:
    // optin, pending marker and granted epoch all stay at their pre-call
    // values and no commit is entered.
    @Test(expected = CancellationException::class)
    fun consentGrantEpochReadCancellation_propagatesAndWritesNothing() {
        val prefs = OptinPrefs()
        prefs.data[EPOCH_KEY] = 5L // contains() guard passes, then getLong throws CE
        prefs.data[GRANTED_EPOCH_KEY] = 3L
        prefs.longReadThrowsCancellation = true
        try {
            remoteHookPolicyStore { prefs }.setBbcConsentGrantDetailed()
        } finally {
            assertEquals("no commit may be entered when the epoch read is cancelled",
                0, prefs.commitCalls)
            assertTrue(prefs.writtenKeys.isEmpty())
            assertFalse("optin must not be written on a cancelled grant read",
                prefs.data.containsKey(OPTIN_KEY))
            assertFalse("pending marker must not be written on a cancelled grant read",
                prefs.data.containsKey(BBC_ENABLE_PENDING_PREF_KEY))
            assertEquals("granted epoch must keep its pre-call value",
                3L, prefs.data[GRANTED_EPOCH_KEY])
            assertEquals(5L, prefs.data[EPOCH_KEY])
        }
    }

    @Test
    fun deprecatedPreactivationOptInSeam_neverStampsGrantedEpoch() {
        // U6 pin: the deprecated test-only seam keeps its old single-key
        // behavior and must NOT be usable as a production grant path.
        val prefs = OptinPrefs()
        prefs.data[EPOCH_KEY] = 9L
        val store = remoteHookPolicyStore { prefs }

        assertEquals(
            BbcWriteOutcome.Confirmed(true),
            store.setBbcPreactivationOptInDetailed(true),
        )

        assertEquals(listOf(OPTIN_KEY), prefs.writtenKeys)
        assertFalse("deprecated seam must not stamp granted",
            prefs.data.containsKey(GRANTED_EPOCH_KEY))
        assertEquals("deprecated seam must not move current", 9L, prefs.data[EPOCH_KEY])
    }

    @Test
    fun durableReadEpochs_presentLongsReadCoherently_absentDefaultsZero() {
        val prefs = OptinPrefs()
        prefs.data[OPTIN_KEY] = true
        var snapshot = remoteHookPolicyStore { prefs }.readBbcConsentAuthoritative()
        assertTrue(snapshot.coherent)
        assertEquals(0L, snapshot.consentEpoch)
        assertEquals(0L, snapshot.grantedConsentEpoch)

        prefs.data[EPOCH_KEY] = 5L
        prefs.data[GRANTED_EPOCH_KEY] = 2L
        snapshot = remoteHookPolicyStore { prefs }.readBbcConsentAuthoritative()
        assertTrue(snapshot.coherent)
        assertEquals(5L, snapshot.consentEpoch)
        assertEquals(2L, snapshot.grantedConsentEpoch)
        assertEquals(BbcOptInValue.TRUE, snapshot.optIn)
        assertFalse("a coherent snapshot carries no corruption evidence",
            snapshot.definiteCorruption)
    }

    @Test
    fun durableReadEpochWrongType_masksWholeSnapshot() {
        // Unlike enablePending (downgrade-only), a corrupt epoch is an
        // authorization input and must fail the WHOLE snapshot closed.
        val prefs = OptinPrefs()
        prefs.data[OPTIN_KEY] = true
        prefs.data[EPOCH_KEY] = "not-a-long"
        val snapshot = remoteHookPolicyStore { prefs }.readBbcConsentAuthoritative()
        assertFalse(snapshot.coherent)
        assertEquals(BbcOptInValue.UNAVAILABLE, snapshot.optIn)
        assertEquals(0L, snapshot.consentEpoch)
        assertEquals(0L, snapshot.grantedConsentEpoch)
        assertTrue("a wrong-type current epoch from an obtained copy is definite corruption",
            snapshot.definiteCorruption)
    }

    @Test
    fun durableReadEpochNegativeOrPresentNull_masksWholeSnapshot() {
        val negative = OptinPrefs()
        negative.data[OPTIN_KEY] = true
        negative.data[EPOCH_KEY] = -1L
        negative.data[GRANTED_EPOCH_KEY] = -1L
        val negSnap = remoteHookPolicyStore { negative }.readBbcConsentAuthoritative()
        assertFalse("a negative epoch is corrupt, never a gate input", negSnap.coherent)
        assertEquals(BbcOptInValue.UNAVAILABLE, negSnap.optIn)
        assertTrue("a negative epoch from an obtained copy is definite corruption",
            negSnap.definiteCorruption)

        val presentNull = OptinPrefs()
        presentNull.data[OPTIN_KEY] = true
        presentNull.data[GRANTED_EPOCH_KEY] = null
        val nullSnap = remoteHookPolicyStore { presentNull }.readBbcConsentAuthoritative()
        assertFalse("a present-null epoch is corrupt, never absent", nullSnap.coherent)
        assertEquals(BbcOptInValue.UNAVAILABLE, nullSnap.optIn)
        assertTrue("a present-null epoch from an obtained copy is definite corruption",
            nullSnap.definiteCorruption)
    }

    @Test
    fun durableReadGrantedEpochWrongTypeAlone_definiteCorruption() {
        // Current epoch valid (3), granted epoch alone wrong-typed: the copy
        // WAS obtained, so this is definite corruption, not a transient failure.
        val prefs = OptinPrefs()
        prefs.data[OPTIN_KEY] = true
        prefs.data[EPOCH_KEY] = 3L
        prefs.data[GRANTED_EPOCH_KEY] = "x"
        val snapshot = remoteHookPolicyStore { prefs }.readBbcConsentAuthoritative()
        assertFalse(snapshot.coherent)
        assertEquals(BbcOptInValue.UNAVAILABLE, snapshot.optIn)
        assertEquals(BbcRuntimePrefValue.UNAVAILABLE, snapshot.runtime)
        assertTrue("granted wrong-type alone is definite corruption",
            snapshot.definiteCorruption)
    }

    @Test
    fun durableReadGrantedEpochNegativeAlone_definiteCorruption() {
        val prefs = OptinPrefs()
        prefs.data[OPTIN_KEY] = true
        prefs.data[EPOCH_KEY] = 3L
        prefs.data[GRANTED_EPOCH_KEY] = -2L
        val snapshot = remoteHookPolicyStore { prefs }.readBbcConsentAuthoritative()
        assertFalse(snapshot.coherent)
        assertEquals(BbcOptInValue.UNAVAILABLE, snapshot.optIn)
        assertTrue("granted negative alone is definite corruption",
            snapshot.definiteCorruption)
    }

    @Test
    fun durableReadCopyFailure_notDefiniteCorruption() {
        // No single prefs copy was obtained (getAll throws / prefs null), so
        // there is no evidence of corruption: a transient transport failure.
        val throwing = OptinPrefs()
        throwing.data[OPTIN_KEY] = true
        throwing.allThrows = true
        val copySnap = remoteHookPolicyStore { throwing }.readBbcConsentAuthoritative()
        assertFalse(copySnap.coherent)
        assertEquals(BbcOptInValue.UNAVAILABLE, copySnap.optIn)
        assertFalse("a copy-obtain failure must not claim definite corruption",
            copySnap.definiteCorruption)

        val nullSnap = remoteHookPolicyStore { null }.readBbcConsentAuthoritative()
        assertFalse(nullSnap.coherent)
        assertEquals(BbcOptInValue.UNAVAILABLE, nullSnap.optIn)
        assertFalse("an absent prefs instance must not claim definite corruption",
            nullSnap.definiteCorruption)
    }

    @Test
    fun durableReadWrongTypeOptInObtainedCopy_notDefiniteCorruption() {
        // P2: copy WAS obtained but the failure is a non-epoch key (wrong-typed
        // optIn; epochs valid) — transient masking, NOT definite corruption.
        val prefs = OptinPrefs()
        prefs.data[OPTIN_KEY] = "not-a-boolean"
        prefs.data[EPOCH_KEY] = 3L
        prefs.data[GRANTED_EPOCH_KEY] = 3L
        val snapshot = remoteHookPolicyStore { prefs }.readBbcConsentAuthoritative()
        assertFalse(snapshot.coherent)
        assertEquals(BbcOptInValue.UNAVAILABLE, snapshot.optIn)
        assertEquals(BbcRuntimePrefValue.UNAVAILABLE, snapshot.runtime)
        assertFalse("a non-epoch failure in an obtained copy must not claim definite corruption",
            snapshot.definiteCorruption)
    }

    @Test
    fun failedOptinCommitReturnsUnknownNeverConfirmed() {
        val prefs = OptinPrefs()
        prefs.commitSucceeds = false
        val store = remoteHookPolicyStore { prefs }
        val outcome = store.setBbcPreactivationOptInDetailed(true)
        assertTrue("commit(false) must be Unknown", outcome is BbcWriteOutcome.Unknown)
        assertFalse("Unknown must never be reported as Confirmed", outcome is BbcWriteOutcome.Confirmed)
        assertFalse("Boolean wrapper must not lie about a failed write",
            store.setBbcPreactivationOptIn(true))
    }

    @Test
    fun throwingOptinCommitReturnsUnknownNeverPropagates() {
        val prefs = OptinPrefs()
        prefs.commitThrows = true
        val store = remoteHookPolicyStore { prefs }
        val outcome = store.setBbcPreactivationOptInDetailed(true)
        assertTrue("throwing commit must map to Unknown without propagating",
            outcome is BbcWriteOutcome.Unknown)
        assertFalse(store.setBbcPreactivationOptIn(true))
    }

    @Test
    fun readFailuresFailClosedToNotOptedIn() {
        val throwingRead = OptinPrefs()
        throwingRead.booleanReadThrows = true
        assertFalse(remoteHookPolicyStore { throwingRead }.isBbcPreactivationOptIn())
        assertFalse("provider absent must mean NOT opted in",
            remoteHookPolicyStore { null }.isBbcPreactivationOptIn())
        assertFalse("provider throwing must mean NOT opted in",
            remoteHookPolicyStore { throw RuntimeException("service dead") }.isBbcPreactivationOptIn())
    }

    @Test
    fun optinWriteNeverTouchesPackagesVersionOrMigrationMarker() {
        val prefs = OptinPrefs()
        val draft = setOf("com.example.keep")
        prefs.data[PolicySource.POLICY_KEY_EXTRA_PACKAGES] = draft
        prefs.data[PolicySource.POLICY_KEY_EXTRA_VERSION] = 7L
        prefs.data[PolicySource.POLICY_KEY_BBC_LEGACY_MIGRATED] = true
        val store = remoteHookPolicyStore { prefs }

        assertTrue(store.setBbcPreactivationOptIn(true))
        assertTrue(store.setBbcPreactivationOptInDetailed(true) is BbcWriteOutcome.Confirmed)

        assertEquals("only the opt-in key may be written", setOf(OPTIN_KEY), prefs.writtenKeys.toSet())
        assertTrue("no key may be removed", prefs.removedKeys.isEmpty())
        assertEquals(0, prefs.clearCalls)
        assertEquals(draft, prefs.data[PolicySource.POLICY_KEY_EXTRA_PACKAGES])
        assertEquals(7L, prefs.data[PolicySource.POLICY_KEY_EXTRA_VERSION])
        assertEquals(true, prefs.data[PolicySource.POLICY_KEY_BBC_LEGACY_MIGRATED])
    }

    @Test(expected = CancellationException::class)
    fun optinReadPropagatesCancellationLikeTheExistingBbcReader() {
        remoteHookPolicyStore { throw CancellationException("cancelled") }.isBbcPreactivationOptIn()
    }

    @Test
    fun persistedThenReplyThrows_isUnknownEvenThoughKeyIsVisible() {
        // The fake flushes the optimistic map BEFORE the reply throws: a real
        // daemon may have persisted the key while the binder reply was lost.
        // The commit outcome must stay honest (Unknown / ambiguous), and a
        // follow-up read is NOT an acknowledgement.
        val prefs = OptinPrefs()
        prefs.commitThrows = true
        val store = remoteHookPolicyStore { prefs }
        val outcome = store.setBbcPreactivationOptInDetailed(true)
        assertTrue("a lost reply must be Unknown, never Confirmed", outcome is BbcWriteOutcome.Unknown)
        assertTrue("the optimistic map may already show the key", prefs.data[OPTIN_KEY] == true)
        assertTrue("a read of the optimistic map is not confirmation", store.isBbcPreactivationOptIn())
        assertEquals(true, store.readBbcPreactivationOptInAuthoritative())
        assertEquals("ambiguous commit: still only Unknown", BbcWriteOutcome.Unknown, outcome)
        assertFalse("the Boolean wrapper must not lie either", store.setBbcPreactivationOptIn(true))
    }

    @Test
    fun migrationMarkerAuthoritativeRead_usesContainsAndFailsClosed() {
        val prefs = OptinPrefs()
        val store = remoteHookPolicyStore { prefs }
        assertEquals(false, store.readBbcLegacyMigratedAuthoritative()) // definite absent
        prefs.data[PolicySource.POLICY_KEY_BBC_LEGACY_MIGRATED] = true
        assertEquals(true, store.readBbcLegacyMigratedAuthoritative())
        prefs.data[PolicySource.POLICY_KEY_BBC_LEGACY_MIGRATED] = false
        assertEquals(false, store.readBbcLegacyMigratedAuthoritative())
        prefs.booleanReadThrows = true
        assertNull("a failed marker read must be null, never a grant",
            store.readBbcLegacyMigratedAuthoritative())
        assertNull("no service instance means unreadable",
            remoteHookPolicyStore { null }.readBbcLegacyMigratedAuthoritative())
    }
}
