// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
//
// PR #74 R7b-1 (M1): JVM 資源鎖定 — 五個風險揭露字串在三語系齊備、
// 繁中預設與 b+zh+Hant 逐值相等 (RemoveConfirmMessageTest 另鎖整檔位元一致)，
// 完整揭露含強制項目、不得出現安全宣稱，且誠實揭露 Hook 可能早於首次警告生效。
// XML 解析方式 mirrors UiSemanticsP28Test.stringMap (DocumentBuilderFactory)。
package com.galaxydual.plus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class RiskDisclosureStringTest {
    private val locales = listOf("values", "values-en", "values-b+zh+Hant")
    private val newKeys = listOf(
        "risk_notice_short",
        "risk_details_entry",
        "risk_details_title",
        "risk_ack_positive",
        "risk_details_full",
    )

    private val maps: Map<String, Map<String, String>> by lazy { locales.associateWith { stringMap(it) } }

    // PR #90 Phase 4: the runtime opt-out key's ABSENCE is not an enabled
    // preference (it only means "no explicit opt-out") and not a consent proof;
    // new installs still need opt-in, and read failures fail closed. All three
    // locales must carry this honest sentence and none may carry the old false
    // "missing key is no longer treated as enabled" claim.
    private val honestAbsentKeySentence = mapOf(
        "values" to "執行期偏好鍵缺席只表示沒有明確 opt-out、不再是「預設開」的依據；新安裝仍須明確 opt-in 才會生效；runtime／同意閘鍵讀取失敗則 fail-closed（關閉），政策清單讀取失敗則最多 30 分鐘沿用 last-good。",
        "values-b+zh+Hant" to "執行期偏好鍵缺席只表示沒有明確 opt-out、不再是「預設開」的依據；新安裝仍須明確 opt-in 才會生效；runtime／同意閘鍵讀取失敗則 fail-closed（關閉），政策清單讀取失敗則最多 30 分鐘沿用 last-good。",
        "values-en" to "An absent runtime opt-out key only means there is no explicit opt-out and is no longer a basis for default on; new installs still require an explicit opt-in before the effect applies; runtime/consent gate read failures fail closed (OFF), while a failed policy-list read serves last-good for at most 30 minutes.",
    )
    private val falseAbsentKeyClaims = listOf(
        "執行期偏好鍵缺席不再視為啟用",
        "A missing runtime preference key is no longer treated as enabled",
    )

    // PR #90 R5-05: the UNKNOWN toast must not read as cancellation or as a
    // permanent "never will enable". A later authoritative fresh bind/resync
    // may complete exactly one phase-2 enable even when the grant reply was
    // Unknown; an explicit OFF (which clears the marker in the same commit)
    // is how to stop/undo it. Semantically identical in all three locales.
    private val honestAutoRecoverySentence = mapOf(
        "values" to "之後若服務重新綁定／重新同步的權威讀取確認同意與待啟用標記確實已持久化，App 可能會自動補寫一次執行期偏好，完成先前已接受的 ON。",
        "values-b+zh+Hant" to "之後若服務重新綁定／重新同步的權威讀取確認同意與待啟用標記確實已持久化，App 可能會自動補寫一次執行期偏好，完成先前已接受的 ON。",
        "values-en" to "LATER, if an authoritative fresh bind/resync verifies that the consent and the pending-enable marker were actually persisted, the App MAY automatically complete the previously accepted ON by writing the runtime preference once.",
    )
    private val honestOffEscapeSentence = mapOf(
        "values" to "若你希望保持關閉，請明確點按停用並重新核對結果（停用會在同一筆提交清除待啟用標記）。Unknown 不代表取消，也不代表永遠不會啟用。",
        "values-b+zh+Hant" to "若你希望保持關閉，請明確點按停用並重新核對結果（停用會在同一筆提交清除待啟用標記）。Unknown 不代表取消，也不代表永遠不會啟用。",
        "values-en" to "If you want it off, explicitly tap OFF and re-verify the result (OFF clears the pending marker in the same commit). UNKNOWN is not cancellation and does not mean it will never be enabled.",
    )
    // The old copy scoped "no further write" to the whole outcome, omitting
    // the later automatic recovery. The qualified form must replace it; the
    // substring "no further write was performed" itself stays (pinned in
    // BbcPreactivationConsentTest) but never as a standalone final sentence.
    private val oldOmissiveWriteClaims = listOf(
        "本次未再進行其他寫入。請重試",
        "no further write was performed. Please retry",
    )
    private val nowScopedNoWriteClaim = mapOf(
        "values" to "本次未再進行其他寫入（僅指此刻）",
        "values-b+zh+Hant" to "本次未再進行其他寫入（僅指此刻）",
        "values-en" to "no further write was performed right now",
    )

    // PR90 Phase 3: effect_unknown must not lead with restart-first. An
    // OFF-Unknown write is merely not-yet-confirmed (not guaranteed
    // unwritten); the user must re-press Disable and confirm persistence
    // BEFORE restarting the hook process to verify. If OFF was not
    // persisted and the pending-enable marker remains, reopening the App
    // may auto-complete the prior ON (pinned residual).
    private val honestOffUnknownEffectSentence = mapOf(
        "values" to "生效狀態未知——若你剛才要求停用，OFF 尚未確認，也不代表一定沒有寫入：請先按「停用」並確認寫入結果，再重啟 Hook 行程（或開機）核對；若 OFF 未落盤且待啟用標記仍在，App 重新開啟可能自動完成先前的 ON。若你剛才要求的是啟用，或尚未要求任何寫入，請重新核對寫入結果，不要假設已生效或已回滾，再重啟 Hook 行程（或開機）核對。此開關不是 Samsung 冷啟動刪除防護。",
        "values-b+zh+Hant" to "生效狀態未知——若你剛才要求停用，OFF 尚未確認，也不代表一定沒有寫入：請先按「停用」並確認寫入結果，再重啟 Hook 行程（或開機）核對；若 OFF 未落盤且待啟用標記仍在，App 重新開啟可能自動完成先前的 ON。若你剛才要求的是啟用，或尚未要求任何寫入，請重新核對寫入結果，不要假設已生效或已回滾，再重啟 Hook 行程（或開機）核對。此開關不是 Samsung 冷啟動刪除防護。",
        "values-en" to "Effect unknown — if you just requested Disable, OFF is not yet confirmed and is not guaranteed to be unwritten: tap Disable again and confirm the write result before restarting the hook process (or rebooting) to verify. If OFF was not persisted and the pending-enable marker remains, reopening the App may auto-complete the prior ON. If you just requested Enable, or have not requested any write yet, re-verify the write result instead of assuming it took effect or was rolled back, then restart the hook process (or reboot) to verify. This switch is NOT a Samsung cold-start deletion guard.",
    )
    private val honestOffUnknownRiskSentence = mapOf(
        "values" to "特別是：若 OFF 的寫入結果未知，OFF 只是尚未確認，不代表一定沒有寫入。在重啟 Hook 行程（或開機）驗證之前，請先按「停用」並確認該次寫入已落盤；若 OFF 未落盤且待啟用標記仍在，App 重新開啟後可能自動完成先前的 ON，反轉尚未落盤的 OFF。",
        "values-b+zh+Hant" to "特別是：若 OFF 的寫入結果未知，OFF 只是尚未確認，不代表一定沒有寫入。在重啟 Hook 行程（或開機）驗證之前，請先按「停用」並確認該次寫入已落盤；若 OFF 未落盤且待啟用標記仍在，App 重新開啟後可能自動完成先前的 ON，反轉尚未落盤的 OFF。",
        "values-en" to "In particular: if the outcome of an OFF write is UNKNOWN, OFF is merely not yet confirmed — it does not mean the write definitely did not happen. Before restarting the hook process (or rebooting) to verify, tap Disable first and confirm that this write persisted; if OFF was not persisted and the pending-enable marker remains, reopening the App may auto-complete the prior ON and reverse the unpersisted OFF.",
    )

    // R5-05: owner first-bind prerequisite for an existing install — the BBC
    // effect stays OFF until the owner App has been opened at least once and
    // its bind-time classification/migration commit is Confirmed.
    // G-02: pin the COMPLETE qualified first-bind sentence (not just an
    // isolated fragment), so dropping either half fails the test.
    private val honestOwnerFirstBindHint = mapOf(
        "values" to "在沒有新的明確 opt-in 之前，升級後既有安裝的 BBC 效應維持 OFF，直到 owner App 至少被開啟一次、且其 bind 時的分類／遷移提交為 Confirmed。",
        "values-b+zh+Hant" to "在沒有新的明確 opt-in 之前，升級後既有安裝的 BBC 效應維持 OFF，直到 owner App 至少被開啟一次、且其 bind 時的分類／遷移提交為 Confirmed。",
        "values-en" to "After upgrading, the BBC effect of an existing install stays OFF until the owner App has been opened at least once and its bind-time classification/migration commit is Confirmed. A new explicit opt-in can open it earlier.",
    )

    private fun resFile(locale: String): File {
        val candidates = listOf(File("src/main/res/$locale/strings.xml"), File("app/src/main/res/$locale/strings.xml"))
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("missing res file: $locale (tried ${candidates.map { it.path }})")
    }

    private fun stringMap(locale: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(resFile(locale))
        val out = linkedMapOf<String, String>()
        val nodes = doc.getElementsByTagName("string")
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            out[n.attributes.getNamedItem("name").nodeValue] = n.textContent.trim()
        }
        return out
    }

    @Test
    fun allFiveRiskKeysPresentNonEmptyAndKeySetEqualAcrossLocales() {
        val riskKeySets = mutableListOf<Set<String>>()
        for (locale in locales) {
            val m = maps.getValue(locale)
            for (k in newKeys) {
                assertTrue("$locale missing $k", m.containsKey(k))
                assertTrue("$locale empty $k", m.getValue(k).isNotBlank())
            }
            riskKeySets.add(m.keys.filter { it.startsWith("risk_") }.toSet())
        }
        assertEquals("risk_* key set en must equal default", riskKeySets[0], riskKeySets[1])
        assertEquals("risk_* key set hant must equal default", riskKeySets[0], riskKeySets[2])
        assertTrue("default must contain exactly the mandated new keys", newKeys.all { it in riskKeySets[0] })
    }

    @Test
    fun defaultAndHantRiskTextsAreIdentical() {
        val def = maps.getValue("values")
        val hant = maps.getValue("values-b+zh+Hant")
        for (k in newKeys) {
            assertEquals("Hant mismatch for $k", def.getValue(k), hant.getValue(k))
        }
    }

    @Test
    fun shortRiskStringsMatchMandatedText() {
        val expectedZh = mapOf(
            "risk_notice_short" to "⚠️ 實驗性分身功能：無法保證資料安全。Samsung 可能自動卸載分身並永久刪除分身內資料；今天正常不代表未來安全。請先備份重要資料，不要把唯一重要資料只存在分身。",
            "risk_details_entry" to "詳細風險 ›",
            "risk_details_title" to "分身資料風險（完整說明）",
            "risk_ack_positive" to "我已了解風險，繼續",
        )
        val expectedEn = mapOf(
            "risk_notice_short" to "⚠️ Experimental clone feature: data safety cannot be guaranteed. Samsung may automatically uninstall clones and permanently delete their data; working today does not mean safe tomorrow. Back up important data first; do not keep your only important data solely in a clone.",
            "risk_details_entry" to "Risk details ›",
            "risk_details_title" to "Clone data risk (full details)",
            "risk_ack_positive" to "I understand the risk, continue",
        )
        for (locale in listOf("values", "values-b+zh+Hant")) {
            for ((k, v) in expectedZh) assertEquals("$locale $k", v, maps.getValue(locale).getValue(k))
        }
        for ((k, v) in expectedEn) assertEquals("values-en $k", v, maps.getValue("values-en").getValue(k))
    }

    @Test
    fun riskDetailsFull_zhCoversMandatedDisclosure() {
        val zh = maps.getValue("values").getValue("risk_details_full")
        val required = listOf(
            "永久刪除",
            "無法還原",
            "根因仍未完全證實",
            "Root／Shizuku",
            "Shizuku／ADB shell",
            "Keystore",
            "已安裝",
            "政策已存",
            "BBC ON/OFF",
            "仍不是 Hook 生效前同意的證明",
        )
        for (token in required) assertTrue("zh full missing $token", zh.contains(token))
        assertTrue("zh full must name BBC_AVAILABLE_APPS_INJECTION", zh.contains("BBC_AVAILABLE_APPS_INJECTION"))
        assertTrue("zh must use 請特別注意 (traditional 別)", zh.contains("請特別注意"))
        assertFalse("zh must not claim pre-activation consent", zh.contains("已於生效前取得同意"))
    }

    @Test
    fun riskDetailsFull_enCoversMandatedDisclosure() {
        val en = maps.getValue("values-en").getValue("risk_details_full")
        val required = listOf(
            "permanently delete",
            "Root/Shizuku",
            "other profiles",
            "Keystore",
            "BBC ON/OFF",
            "New installs keep the Hook effect OFF",
            "not proof of hook consent before activation",
            "consent",
        )
        for (token in required) assertTrue("en full missing $token", en.contains(token))
        assertTrue("en full must state restoration is impossible", en.contains("cannot restore") || en.contains("cannot be fully restored"))
        assertTrue("en full must name BBC_AVAILABLE_APPS_INJECTION", en.contains("BBC_AVAILABLE_APPS_INJECTION"))
        assertFalse("en must not claim consent before activation", en.contains("obtained consent before activation"))
    }

    @Test
    fun riskDetailsFull_allLocalesPinHonestAbsentRuntimeKeySemantics() {
        for (locale in locales) {
            val text = maps.getValue(locale).getValue("risk_details_full")
            assertTrue(
                "$locale risk_details_full must state: absent = no explicit opt-out, " +
                    "new installs still need opt-in, read failures fail closed",
                text.contains(honestAbsentKeySentence.getValue(locale)),
            )
            for (falseClaim in falseAbsentKeyClaims) {
                assertFalse("$locale must not claim '$falseClaim'", text.contains(falseClaim))
            }
            assertTrue("$locale must keep the #75 caveat", text.contains("issue #75"))
        }
    }

    @Test
    fun consentWriteFailureCopy_allLocalesDiscloseLaterAutomaticRecovery() {
        for (locale in locales) {
            // F-01: the Toast is transient and unscrollable, so the LONG
            // disclosure now lives in the persistently readable risk details;
            // the Toast keeps only the UNKNOWN headline, the escape and a
            // pointer. The same honesty assertions are retargeted, not dropped.
            val copy = maps.getValue(locale).getValue("risk_details_full")
            assertTrue(
                "$locale risk details must disclose that a verified resync MAY " +
                    "complete the previously accepted ON with one runtime write",
                copy.contains(honestAutoRecoverySentence.getValue(locale)),
            )
            assertTrue(
                "$locale risk details must give the explicit-OFF escape and reject " +
                    "the cancellation / never-will-enable reading of UNKNOWN",
                copy.contains(honestOffEscapeSentence.getValue(locale)),
            )
            assertTrue(
                "$locale risk details must scope 'no further write' to RIGHT NOW",
                copy.contains(nowScopedNoWriteClaim.getValue(locale)),
            )
            for (oldClaim in oldOmissiveWriteClaims) {
                assertFalse("$locale must not keep the old omissive claim '$oldClaim'", copy.contains(oldClaim))
            }
            assertTrue("$locale must keep the #75 caveat", copy.contains("issue #75"))
            assertTrue(
                "$locale must keep the cold-start guard disclaimer",
                if (locale == "values-en") copy.contains("NOT a Samsung cold-start deletion guard")
                else copy.contains("不是 Samsung 冷啟動刪除防護"),
            )
            assertTrue(
                "$locale must still state the UNKNOWN outcome explicitly",
                if (locale == "values-en") copy.contains("UNKNOWN") else copy.contains("結果未知"),
            )

            val toast = maps.getValue(locale).getValue("settings_bbc_preactivation_write_failed")
            assertTrue(
                "$locale Toast must stay one short sentence (was a LENGTH_SHORT essay): $toast",
                toast.length <= 160,
            )
            assertTrue(
                "$locale Toast must point at the persistent risk details",
                toast.contains("風險詳情") || toast.contains("Risk details"),
            )
            assertTrue(
                "$locale Toast must still state the UNKNOWN outcome explicitly",
                if (locale == "values-en") toast.contains("UNKNOWN") else toast.contains("結果未知"),
            )
            // S5-03: the auto-recovery main clause must survive the shortening.
            assertTrue(
                "$locale Toast must keep the auto-recovery main clause",
                if (locale == "values-en") toast.contains("may still complete")
                else toast.contains("可能仍會自動完成"),
            )
        }
    }

    @Test
    fun riskDetailsFull_allLocalesPinOwnerFirstBindPrerequisite() {
        for (locale in locales) {
            val text = maps.getValue(locale).getValue("risk_details_full")
            assertTrue(
                "$locale risk_details_full must disclose the qualified owner first-bind prerequisite",
                text.contains(honestOwnerFirstBindHint.getValue(locale)),
            )
            assertTrue("$locale must keep the #75 caveat", text.contains("issue #75"))
        }
    }

    @Test
    fun riskDetailsFull_noUnsafeClaimsAndRequiresNegation() {
        val zh = maps.getValue("values").getValue("risk_details_full")
        val en = maps.getValue("values-en").getValue("risk_details_full")
        assertTrue("zh must state 無法保證資料安全", zh.contains("無法保證資料安全"))
        assertTrue("en must state data safety cannot be guaranteed", en.contains("data safety cannot be guaranteed"))

        // 保證資料安全 是 無法保證資料安全／不保證資料安全 的子字串；
        // 先移除這兩個強制否定句再查不安全宣稱。
        val zhWithoutRequiredNegation = zh.replace("無法保證資料安全", "").replace("不保證資料安全", "")
        for (claim in listOf("零風險", "保證可還原", "保證資料安全", "完全安全", "絕對安全", "安全無虞")) {
            assertFalse("zh must not claim $claim", zhWithoutRequiredNegation.contains(claim))
        }
        for (claim in listOf("zero risk", "guaranteed restorable", "completely safe", "absolutely safe", "data is safe")) {
            assertFalse("en must not claim $claim", en.contains(claim, ignoreCase = true))
        }
    }

    @Test
    fun riskStrings_zhContainNoSimplified须() {
        for (locale in listOf("values", "values-b+zh+Hant")) {
            val m = maps.getValue(locale)
            for (k in newKeys) {
                assertFalse("$locale $k contains simplified 须", m.getValue(k).contains("须"))
            }
        }
    }

    @Test
    fun riskStrings_apostrophesAreAaptEscaped() {
        // aapt2 rejects unescaped ' in an unquoted <string> (e.g. "App's").
        // XML textContent keeps the backslash, so we can guard it here instead
        // of relying on a full resource merge in JVM tests.
        for (locale in maps.keys) {
            for (k in newKeys) {
                val text = maps.getValue(locale).getValue(k)
                for (i in text.indices) {
                    if (text[i] == '\'' && (i == 0 || text[i - 1] != '\\')) {
                        fail("$locale $k has an unescaped apostrophe at index $i (use \\')")
                    }
                }
            }
        }
    }

    /** R5-02: the consent-free explicit-OFF control needs a label in every locale. */
    @Test
    fun explicitDisableLabel_presentAndNonEmptyInAllLocales() {
        for (locale in locales) {
            val label = maps.getValue(locale)["settings_bbc_injection_disable"]
                ?: throw AssertionError("$locale missing settings_bbc_injection_disable")
            assertTrue("$locale settings_bbc_injection_disable must be non-empty", label.isNotBlank())
        }
        assertEquals("Hant and default disable labels must match",
            maps.getValue("values").getValue("settings_bbc_injection_disable"),
            maps.getValue("values-b+zh+Hant").getValue("settings_bbc_injection_disable"),
        )
    }

    @Test
    fun effectUnknownCopy_allLocalesPinOffUnknownOrdering() {
        for (locale in locales) {
            val copy = maps.getValue(locale).getValue("settings_bbc_injection_effect_unknown")
            assertEquals(
                "$locale effect_unknown must pin the conditional OFF-Unknown ordering copy",
                honestOffUnknownEffectSentence.getValue(locale),
                copy,
            )
            if (locale == "values-en") {
                for (token in listOf(
                    "not yet confirmed",
                    "tap Disable again and confirm the write result before restarting",
                    "pending-enable marker remains",
                    "reopening the App may auto-complete the prior ON",
                    "If you just requested Enable",
                    "NOT a Samsung cold-start deletion guard",
                )) {
                    assertTrue("values-en effect_unknown missing '$token'", copy.contains(token))
                }
                assertFalse(
                    "values-en effect_unknown must not keep the old restart-first lead",
                    copy.contains("Effect unknown — restart the hook process (or reboot) and verify"),
                )
                assertFalse(
                    "values-en effect_unknown must not start with the old restart-first lead",
                    copy.startsWith("Effect unknown — restart the hook process (or reboot) and verify"),
                )
            } else {
                for (token in listOf(
                    "OFF 尚未確認",
                    "不代表一定沒有寫入",
                    "先按「停用」並確認寫入結果，再重啟",
                    "App 重新開啟可能自動完成先前的 ON",
                    "若你剛才要求的是啟用",
                )) {
                    assertTrue("$locale effect_unknown missing '$token'", copy.contains(token))
                }
                assertFalse(
                    "$locale effect_unknown must not lead with the old restart-first instruction",
                    copy.contains("生效狀態未知——請重啟 Hook 行程（或開機）後再核對"),
                )
            }
        }
        assertEquals(
            "Hant and default effect_unknown must match",
            maps.getValue("values").getValue("settings_bbc_injection_effect_unknown"),
            maps.getValue("values-b+zh+Hant").getValue("settings_bbc_injection_effect_unknown"),
        )
    }

    @Test
    fun riskDetailsFull_allLocalesPinOffUnknownSentenceAfterOffEscape() {
        for (locale in locales) {
            val text = maps.getValue(locale).getValue("risk_details_full")
            val escape = honestOffEscapeSentence.getValue(locale)
            val escapeIdx = text.indexOf(escape)
            val newIdx = text.indexOf(honestOffUnknownRiskSentence.getValue(locale))
            assertTrue("$locale risk_details_full must keep the honest OFF-escape sentence", escapeIdx >= 0)
            assertTrue(
                "$locale risk_details_full must pin the OFF-Unknown sentence",
                newIdx >= 0,
            )
            assertTrue(
                "$locale OFF-Unknown sentence must be inserted immediately after honestOffEscape",
                newIdx >= escapeIdx + escape.length &&
                    text.substring(escapeIdx + escape.length, newIdx).isBlank(),
            )
        }
    }

    @Test
    fun stringPlaceholders_matchAcrossLocales() {
        val placeholder = Regex("%(?:\\d+\\$)?[a-zA-Z%]")
        val allKeys = maps.values.flatMap { it.keys }.toSet()
        for (k in allKeys) {
            val perLocale = locales.map { locale ->
                placeholder.findAll(maps.getValue(locale)[k] ?: "").map { it.value }.sorted().toList()
            }
            assertEquals("placeholder mismatch for $k (en vs default)", perLocale[0], perLocale[1])
            assertEquals("placeholder mismatch for $k (hant vs default)", perLocale[0], perLocale[2])
        }
        assertEquals(
            "string key sets must match across locales",
            maps.getValue("values").keys,
            maps.getValue("values-en").keys,
        )
        assertEquals(
            "string key sets must match across locales",
            maps.getValue("values").keys,
            maps.getValue("values-b+zh+Hant").keys,
        )
    }
}
