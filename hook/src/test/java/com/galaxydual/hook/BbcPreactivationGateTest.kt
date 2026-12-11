// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
package com.galaxydual.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// PR5 Phase A (#80) / PR #90 Phase A (P0): pure decision table for the real,
// Hook-side pre-activation BBC opt-in. No Android / SharedPreferences / I/O.
//
// P0: the Hook is READ-ONLY and no longer infers anything from current
// packages/version. ONLY the durable App-owned classification (plus an
// explicit opt-in / opt-out and the trusted marker) can decide the effect.
class BbcPreactivationGateTest {

    private val preUpgrade = PolicySource.INSTALL_CLASSIFICATION_PRE_UPGRADE_EXISTING
    private val newGeneration = PolicySource.INSTALL_CLASSIFICATION_NEW_GENERATION_NOT_CONSENTED
    private val migratedClass = PolicySource.INSTALL_CLASSIFICATION_MIGRATED
    private val granted = PolicySource.INSTALL_CLASSIFICATION_EXPLICITLY_GRANTED

    @Test
    fun newInstallWithAbsentOptInIsClosed() {
        // No opt-in, no classification, no marker => fresh install: OFF.
        val d = bbcPreactivationGate(true, null, null, null)
        assertFalse(d.effectOpen)
    }

    @Test
    fun staleMarkerWithoutClassificationStaysClosed() {
        // HIGH-2: a marker from an old Hook (or a stale persisted value) is NOT
        // authorization. The gate is pure, so "optIn read failure" is simply
        // optIn=null here; the genuine read-failure case is pinned in the
        // reader test (optInReadFailureIsNull).
        assertFalse(bbcPreactivationGate(true, null, null, true).effectOpen)
        assertFalse(bbcPreactivationGate(true, null, newGeneration, true).effectOpen)
    }

    @Test
    fun explicitOptInOpens() {
        assertTrue(bbcPreactivationGate(true, true, null, null).effectOpen)
        assertTrue(bbcPreactivationGate(true, true, newGeneration, false).effectOpen)
    }

    @Test
    fun explicitOptOutClosesWithHighestPriority() {
        // false wins over every classification and marker combination.
        for (classification in arrayOf(null, preUpgrade, newGeneration, migratedClass, granted, "BOGUS")) {
            for (marker in arrayOf(null, false, true)) {
                assertFalse(
                    "opt-out must win for classification=$classification marker=$marker",
                    bbcPreactivationGate(true, false, classification, marker).effectOpen,
                )
            }
        }
    }

    @Test
    fun draftWithoutTrustedClassificationStaysClosed() {
        // OLD contract: packages/version alone opened the gate and requested a
        // Hook-side marker write. NEW contract: a draft is never evidence. Only
        // the App-written PRE_UPGRADE_EXISTING classification + trusted marker
        // can open; there is no write request in the decision any more.
        assertFalse(bbcPreactivationGate(true, null, null, null).effectOpen)
        assertFalse(bbcPreactivationGate(true, null, preUpgrade, null).effectOpen)
        assertFalse(bbcPreactivationGate(true, null, preUpgrade, false).effectOpen)
        assertTrue(bbcPreactivationGate(true, null, preUpgrade, true).effectOpen)
    }

    @Test
    fun newGenerationNotConsentedIsAlwaysClosed() {
        for (marker in arrayOf(null, false, true)) {
            assertFalse(bbcPreactivationGate(true, null, newGeneration, marker).effectOpen)
        }
    }

    @Test
    fun migratedAndExplicitlyGrantedClassificationsRequireTrustedMarker() {
        // SEC-F2: reserved values with no live producer must not open the gate
        // unconditionally. Same marker requirement as PRE_UPGRADE_EXISTING.
        for (classification in arrayOf(migratedClass, granted)) {
            for (marker in arrayOf(null, false)) {
                assertFalse(
                    "classification=$classification marker=$marker must fail closed",
                    bbcPreactivationGate(true, null, classification, marker).effectOpen,
                )
            }
            assertTrue(
                "classification=$classification with a trusted marker opens",
                bbcPreactivationGate(true, null, classification, true).effectOpen,
            )
            // An explicit opt-in remains the higher-priority authorization.
            assertTrue(bbcPreactivationGate(true, true, classification, null).effectOpen)
        }
    }

    @Test
    fun unknownClassificationFailsClosed() {
        assertFalse(bbcPreactivationGate(true, null, "SOMETHING_ELSE", true).effectOpen)
    }

    @Test
    fun preUpgradeWithTrustedMarkerStaysOpenForAnyOptInAbsentState() {
        assertTrue(bbcPreactivationGate(true, null, preUpgrade, true).effectOpen)
    }

    @Test
    fun compileTimeGateClosedAlwaysCloses() {
        // The compile-time constant is only a final AND emergency switch.
        for (optIn in arrayOf(null, false, true)) {
            for (classification in arrayOf(null, preUpgrade, newGeneration, migratedClass, granted)) {
                for (marker in arrayOf(null, false, true)) {
                    assertFalse(
                        bbcPreactivationGate(false, optIn, classification, marker).effectOpen,
                    )
                }
            }
        }
    }

    // ---- PR3 consent-epoch revocation (design §2.2, pure equality) ----

    @Test
    fun epochFreshGrantMatchOpens() {
        // 0/0 (pre-rollout / first grant) and N/N (re-grant after revocation).
        assertTrue(
            bbcPreactivationGate(
                true, true, null, null,
                consentEpoch = 0L, grantedConsentEpoch = 0L,
            ).effectOpen,
        )
        assertTrue(
            bbcPreactivationGate(
                true, true, null, null,
                consentEpoch = 7L, grantedConsentEpoch = 7L,
            ).effectOpen,
        )
    }

    @Test
    fun epochLegacyMatchOpens() {
        assertTrue(
            bbcPreactivationGate(
                true, null, preUpgrade, true,
                consentEpoch = 0L, grantedConsentEpoch = 0L,
            ).effectOpen,
        )
    }

    @Test
    fun epochRevokeAfterOldOptInCloses() {
        // Residual optIn=true must not resurrect a revoked consent.
        assertFalse(
            bbcPreactivationGate(
                true, true, null, null,
                consentEpoch = 1L, grantedConsentEpoch = 0L,
            ).effectOpen,
        )
    }

    @Test
    fun epochRevokeAfterOldLegacyCloses() {
        // Residual classification + marker must not resurrect via legacy path.
        assertFalse(
            bbcPreactivationGate(
                true, null, preUpgrade, true,
                consentEpoch = 1L, grantedConsentEpoch = 0L,
            ).effectOpen,
        )
    }

    @Test
    fun epochRegrantOpens() {
        assertTrue(
            bbcPreactivationGate(
                true, true, null, null,
                consentEpoch = 1L, grantedConsentEpoch = 1L,
            ).effectOpen,
        )
    }

    @Test
    fun epochMatchDoesNotOverrideOptOutOrCompileGate() {
        assertFalse(
            "optIn=false wins over a matching epoch",
            bbcPreactivationGate(
                true, false, null, null,
                consentEpoch = 3L, grantedConsentEpoch = 3L,
            ).effectOpen,
        )
        assertFalse(
            "compile=false wins over a matching epoch",
            bbcPreactivationGate(
                false, true, preUpgrade, true,
                consentEpoch = 3L, grantedConsentEpoch = 3L,
            ).effectOpen,
        )
    }

    @Test
    fun epochAnyNegativeCloses() {
        // Either side negative is defensive OFF, even if both are equal.
        for ((current, grantedEpoch) in listOf(-1L to 0L, 0L to -1L, -1L to -1L)) {
            assertFalse(
                "optIn=true with current=$current granted=$grantedEpoch",
                bbcPreactivationGate(
                    true, true, null, null,
                    consentEpoch = current, grantedConsentEpoch = grantedEpoch,
                ).effectOpen,
            )
            assertFalse(
                "legacy with current=$current granted=$grantedEpoch",
                bbcPreactivationGate(
                    true, null, preUpgrade, true,
                    consentEpoch = current, grantedConsentEpoch = grantedEpoch,
                ).effectOpen,
            )
        }
    }

    @Test
    fun epochMaxBoundaryIsPureEquality() {
        // Saturation is writer-side; the gate only compares. MAX/MAX opens,
        // MAX-1 (granted) vs MAX (current) closes.
        assertTrue(
            bbcPreactivationGate(
                true, true, null, null,
                consentEpoch = Long.MAX_VALUE, grantedConsentEpoch = Long.MAX_VALUE,
            ).effectOpen,
        )
        assertFalse(
            bbcPreactivationGate(
                true, true, null, null,
                consentEpoch = Long.MAX_VALUE,
                grantedConsentEpoch = Long.MAX_VALUE - 1L,
            ).effectOpen,
        )
    }

    @Test
    fun migrationSafetyKeyLiteralsArePinned() {
        // MIGRATION-SAFETY PIN (not a behavior test): renaming any of these
        // strings abandons persisted consent / classification state.
        assertEquals("bbc_preactivation_optin", PolicySource.POLICY_KEY_BBC_PREACTIVATION_OPTIN)
        assertEquals("bbc_legacy_migrated", PolicySource.POLICY_KEY_BBC_LEGACY_MIGRATED)
        assertEquals("bbc_consent_epoch", PolicySource.POLICY_KEY_BBC_CONSENT_EPOCH)
        assertEquals(
            "bbc_consent_granted_epoch",
            PolicySource.POLICY_KEY_BBC_CONSENT_GRANTED_EPOCH,
        )
        assertEquals("install_classification", PolicySource.POLICY_KEY_INSTALL_CLASSIFICATION)
        assertEquals("PRE_UPGRADE_EXISTING", preUpgrade)
        assertEquals("NEW_GENERATION_NOT_CONSENTED", newGeneration)
        assertEquals("MIGRATED", migratedClass)
        assertEquals("EXPLICITLY_GRANTED", granted)
        assertTrue(PolicySource.INSTALL_CLASSIFICATION_VALUES.containsAll(
            listOf(preUpgrade, newGeneration, migratedClass, granted),
        ))
    }
}
