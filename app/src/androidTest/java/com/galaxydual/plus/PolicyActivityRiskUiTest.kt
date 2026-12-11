// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
//
// PR2 / C F-1：PolicyActivity 風險揭露 instrumentation——與 MainActivity 版
// RiskDisclosureUiTest 對稱、架構相同（ActivityScenario + reflection field() +
// FakeHarnessGateway + PolicyActivity.testViewModel，全程零真實寫入）。
// 鎖定：風險詳情可重開、ack gate 取消零寫入（含 ack write-id 不動）、
// 已 ack 快取路徑不再彈 gate、finish/destroy 後 slot handle 已釋放、
// empty-guide 對話框的生命週期（重開 + destroy 釋放）。
// 本檔只是編譯驗證（assembleDebugAndroidTest）；裝置執行見 PR2 階段報告 NOT RUN 說明。
package com.galaxydual.plus

import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PolicyActivityRiskUiTest {

    private fun field(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun setBooleanField(target: Any, name: String, value: Boolean) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }
            .setBoolean(target, value)
    }

    private fun findByTag(root: View, tag: String): View? {
        if (root.tag == tag) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findByTag(root.getChildAt(i), tag)?.let { return it }
            }
        }
        return null
    }

    private fun riskPrefs() = InstrumentationRegistry.getInstrumentation().targetContext
        .getSharedPreferences(RISK_ACK_PREFS_NAME, Context.MODE_PRIVATE)

    private fun clearAck() {
        riskPrefs().edit().clear().commit()
        // prefs 只是 durable seed；行程級 owner 的 latch 必須同步重設（同 Main 版）。
        ProcessRiskAckState.reseedForTests(false)
    }

    private fun markAcked() {
        riskPrefs().edit().putBoolean(RISK_ACK_KEY, true).commit()
        ProcessRiskAckState.reseedForTests(true)
    }

    private fun isAcked(): Boolean = try {
        riskPrefs().getBoolean(RISK_ACK_KEY, false)
    } catch (_: Throwable) {
        false
    }

    // PolicyActivity 的兩個 DialogSlot（risk + empty-guide）field 名稱。
    private fun slotDialogOn(activity: PolicyActivity, slotField: String): AlertDialog? =
        (field(activity, slotField) as? DialogSlot<*>)?.current as? AlertDialog

    private fun awaitSlotShowing(
        scenario: ActivityScenario<PolicyActivity>,
        slotField: String,
        showing: Boolean,
    ) {
        HarnessPoll.await(10_000) {
            var ok = false
            scenario.onActivity { activity ->
                val d = slotDialogOn(activity, slotField)
                ok = if (showing) d?.isShowing == true else (d == null || !d.isShowing)
            }
            ok
        }
    }

    private fun prepare(vm: DualViewModel) {
        awaitHarnessReady(vm)
        vm.refresh()
        // F-B1-1: 等 VM quiescence（既有 awaitHarnessDrained：viewModelScope 子
        // coroutine 全部完成才回傳），避免 refresh 的後續 state emission 在測試
        // 中途經 applyStatus 覆寫 statusView，與測試 3 的 status poll 競態。
        awaitHarnessDrained(vm)
    }

    private fun tapDetails(scenario: ActivityScenario<PolicyActivity>) {
        scenario.onActivity { activity ->
            val entry = findByTag(activity.window.decorView, "risk_details_entry")
            assertNotNull("risk_details_entry must exist", entry)
            entry!!.performClick()
        }
    }

    // writeBarBtn 沒有 R.id 且 enabled 取決於 policyDraftKnown（harness VM 下恆
    // false）；View.performClick() 不檢查 enabled 直接派發 listener，與既有測試
    // 對 reflection handle 的用法一致（見 RiskDisclosureUiTest 的 writePolicyBtn）。
    private fun tapWrite(scenario: ActivityScenario<PolicyActivity>) {
        scenario.onActivity { activity ->
            (field(activity, "writeBarBtn") as Button).performClick()
        }
    }

    @Test
    fun detailsReopenable_editor() {
        clearAck()
        val gw = FakeHarnessGateway(dualId = 95)
        val vm = newHarnessViewModel(gw)
        try {
            prepare(vm)
            PolicyActivity.testViewModel = vm
            ActivityScenario.launch(PolicyActivity::class.java).use { scenario ->
                // 第一次：詳細對話框可開。
                tapDetails(scenario)
                awaitSlotShowing(scenario, RISK_SLOT, showing = true)
                scenario.onActivity { activity ->
                    slotDialogOn(activity, RISK_SLOT)
                        ?.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
                }
                awaitSlotShowing(scenario, RISK_SLOT, showing = false)
                // 第二次：可再次開啟（無狀態、不消耗 acknowledgement）。
                tapDetails(scenario)
                awaitSlotShowing(scenario, RISK_SLOT, showing = true)
                assertFalse("details dialog must never acknowledge", isAcked())
                scenario.onActivity { activity ->
                    slotDialogOn(activity, RISK_SLOT)
                        ?.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
                }
                awaitSlotShowing(scenario, RISK_SLOT, showing = false)
                assertEquals("details must not write", 0, gw.installCalls)
                assertEquals("details must not write", 0, gw.writeCalls)
            }
        } finally {
            PolicyActivity.testViewModel = null
            clearAck()
            vm.dispose()
        }
    }

    @Test
    fun ackGateCancel_zeroWrite_editor() {
        clearAck()
        val gw = FakeHarnessGateway(dualId = 95)
        val vm = newHarnessViewModel(gw)
        try {
            prepare(vm)
            PolicyActivity.testViewModel = vm
            ActivityScenario.launch(PolicyActivity::class.java).use { scenario ->
                // gate 出現 → 取消 → 零寫入、不標記、ack write-id 不動。
                tapWrite(scenario)
                awaitSlotShowing(scenario, RISK_SLOT, showing = true)
                assertFalse("gate before acceptance must leave ack false", isAcked())
                assertEquals("no ack write may start before acceptance",
                    0L, ProcessRiskAckState.currentWriteIdForTests())
                scenario.onActivity { activity ->
                    slotDialogOn(activity, RISK_SLOT)!!
                        .getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
                }
                awaitSlotShowing(scenario, RISK_SLOT, showing = false)
                assertFalse("gate cancel must not acknowledge", isAcked())
                assertEquals("gate cancel must not start an ack write",
                    0L, ProcessRiskAckState.currentWriteIdForTests())
                assertEquals("gate cancel must not write", 0, gw.installCalls)
                assertEquals("gate cancel must not write", 0, gw.writeCalls)
                assertNull("gate cancel must not queue a policy write",
                    vm.state.value.pendingPolicyWrite)
                assertEquals("gate cancel must leave the write phase idle",
                    PolicyWritePhase.IDLE, vm.state.value.policyWritePhase)
                var emptyGuide: AlertDialog? = null
                scenario.onActivity { activity ->
                    emptyGuide = slotDialogOn(activity, EMPTY_GUIDE_SLOT)
                }
                assertNull("gate cancel must not show the empty guide", emptyGuide)
            }
        } finally {
            PolicyActivity.testViewModel = null
            clearAck()
            vm.dispose()
        }
    }

    // F-2 有限範圍：已 ack（快取）路徑不再彈 gate——點擊直接進入 proceed，
    // 在 harness VM（無 hookPolicyStore、draft 恆 Unknown）落到 UNKNOWN_REFRESH
    // 的 statusView 指引，以該文字變化證明流程已越過 gate。
    @Test
    fun ackedGateSkipped_proceedsWithoutGate_editor() {
        clearAck()
        markAcked()
        val gw = FakeHarnessGateway(dualId = 95)
        val vm = newHarnessViewModel(gw)
        try {
            prepare(vm)
            PolicyActivity.testViewModel = vm
            ActivityScenario.launch(PolicyActivity::class.java).use { scenario ->
                // F-R2-2: prepare() 的 drain 發生在 launch 前，排不掉 Activity
                // 啟動後 collector 的首筆 emission（repeatOnLifecycle STARTED
                // 重播 StateFlow 當前值，經 applyStatus 寫 statusView）；若它在
                // tap 後才落地會覆寫 proceed 的 UNKNOWN_REFRESH 文字。可靠的
                // 落地標記：collector 唯一寫入點（PolicyActivity:667）把
                // lastSyncedDraft 由 null 設為非 null 的 policyDraft，applyStatus
                // 在同一 collect 區塊更早一行（:663）已執行；prepare 已排空 VM、
                // onResume 只做本地 render，故此後不會再有 VM emission 覆寫。
                // （awaitHarnessDrained 只看 viewModelScope、排不到 lifecycleScope
                // 的 collector，不採用；statusView 文字與 vm.msg 同為空字串時
                // 相等斷言會空轉假綠，也不採用。）
                HarnessPoll.await(10_000) {
                    var landed = false
                    scenario.onActivity { activity ->
                        landed = field(activity, "lastSyncedDraft") != null
                    }
                    landed
                }
                tapWrite(scenario)
                HarnessPoll.await(10_000) {
                    var guided = false
                    scenario.onActivity { activity ->
                        val status = field(activity, "statusView") as TextView
                        guided = status.text.toString() ==
                            activity.getString(R.string.policy_unknown_refresh)
                    }
                    guided
                }
                var riskDialog: AlertDialog? = null
                scenario.onActivity { activity ->
                    riskDialog = slotDialogOn(activity, RISK_SLOT)
                }
                assertNull("acked path must not show the gate", riskDialog)
                assertTrue("ack must survive the cached path", isAcked())
                assertEquals("cached path here must not write", 0, gw.writeCalls)
                assertEquals("cached path here must not install", 0, gw.installCalls)
            }
        } finally {
            PolicyActivity.testViewModel = null
            clearAck()
            vm.dispose()
        }
    }

    @Test
    fun destroyReleasesRiskSlot_editor() {
        clearAck()
        val gw = FakeHarnessGateway(dualId = 95)
        val vm = newHarnessViewModel(gw)
        // F-R2-3: prepare/launch 納入 try（比照前三測試），失敗時 finally 的
        // 清理（testViewModel=null、clearAck、vm.dispose）必執行；scenario 以
        // nullable var 持有，launch 前失敗時 finally 不 close 未初始化 handle。
        var scenario: ActivityScenario<PolicyActivity>? = null
        try {
            prepare(vm)
            PolicyActivity.testViewModel = vm
            val sc = ActivityScenario.launch(PolicyActivity::class.java)
                .also { scenario = it }
            tapDetails(sc)
            awaitSlotShowing(sc, RISK_SLOT, showing = true)
            var captured: PolicyActivity? = null
            var dialog: AlertDialog? = null
            sc.onActivity { activity ->
                captured = activity
                dialog = slotDialogOn(activity, RISK_SLOT)
            }
            assertNotNull("details dialog must be tracked before destroy", dialog)
            // finish() → onDestroy → slot.clear 先清空再 dismiss。
            // F-B1-1: slot 已空與 dialog 不再 showing 必須在同一 poll 條件內同時
            // 成立，避免 clear 清空後、dismiss 前的 ns 級窗口被分離斷言讀到。
            sc.onActivity { activity -> activity.finish() }
            HarnessPoll.await(10_000) {
                val activity = captured ?: return@await false
                slotDialogOn(activity, RISK_SLOT) == null && !dialog!!.isShowing
            }
            assertNull("risk slot must be released after destroy",
                captured!!.let { slotDialogOn(it, RISK_SLOT) })
        } finally {
            scenario?.close()
            PolicyActivity.testViewModel = null
            clearAck()
            vm.dispose()
        }
    }

    // empty-guide 自然路徑需要 ack 已確認 + draft Known + 空 ticks；harness VM
    // 無 hookPolicyStore 使 policyDraftKnown 恆 false，故在同一個 onActivity
    // 主執行緒區塊內先以 reflection 置位再點按鈕（collector 無法在區塊內插入），
    // 仍然走完 onWritePolicyClicked → proceed → showEditorEmptyGuide 的真實接線。
    @Test
    fun emptyGuideLifecycle_reopenAndDestroyReleases_editor() {
        clearAck()
        markAcked()
        val gw = FakeHarnessGateway(dualId = 95)
        val vm = newHarnessViewModel(gw)
        // F-R2-3: prepare/launch 納入 try（比照前三測試），失敗時 finally 的
        // 清理必執行；scenario 以 nullable var 持有，launch 前失敗時不 close。
        var scenario: ActivityScenario<PolicyActivity>? = null
        try {
            prepare(vm)
            PolicyActivity.testViewModel = vm
            val sc = ActivityScenario.launch(PolicyActivity::class.java)
                .also { scenario = it }
            fun tapWriteWithKnownEmptyDraft() {
                sc.onActivity { activity ->
                    setBooleanField(activity, "policyDraftKnown", true)
                    setBooleanField(activity, "phaseIsIdle", true)
                    (field(activity, "writeBarBtn") as Button).performClick()
                }
            }
            // 第一次：空集導引 dialog 出現（且不經 risk gate）。
            tapWriteWithKnownEmptyDraft()
            awaitSlotShowing(sc, EMPTY_GUIDE_SLOT, showing = true)
            var riskDialog: AlertDialog? = null
            sc.onActivity { activity ->
                riskDialog = slotDialogOn(activity, RISK_SLOT)
            }
            assertNull("acked empty path must not show the risk gate", riskDialog)
            sc.onActivity { activity ->
                slotDialogOn(activity, EMPTY_GUIDE_SLOT)
                    ?.getButton(AlertDialog.BUTTON_NEGATIVE)?.performClick()
            }
            awaitSlotShowing(sc, EMPTY_GUIDE_SLOT, showing = false)

            // 第二次：可再次開啟。
            tapWriteWithKnownEmptyDraft()
            awaitSlotShowing(sc, EMPTY_GUIDE_SLOT, showing = true)
            assertEquals("empty guide must not write", 0, gw.writeCalls)
            assertEquals("empty guide must not install", 0, gw.installCalls)
            assertNull("empty guide must not queue a policy write",
                vm.state.value.pendingPolicyWrite)

            // destroy：empty-guide slot 必須釋放。
            var captured: PolicyActivity? = null
            sc.onActivity { activity ->
                captured = activity
                activity.finish()
            }
            HarnessPoll.await(10_000) {
                val activity = captured ?: return@await false
                slotDialogOn(activity, EMPTY_GUIDE_SLOT) == null &&
                    slotDialogOn(activity, RISK_SLOT) == null
            }
        } finally {
            scenario?.close()
            PolicyActivity.testViewModel = null
            clearAck()
            vm.dispose()
        }
    }

    private companion object {
        const val RISK_SLOT = "riskDialogSlot"
        const val EMPTY_GUIDE_SLOT = "editorEmptyGuideDialogSlot"
    }
}
