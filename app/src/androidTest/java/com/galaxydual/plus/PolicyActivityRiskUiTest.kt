// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
//
// PR2 / C F-1：PolicyActivity 風險揭露 instrumentation——與 MainActivity 版
// RiskDisclosureUiTest 對稱、架構相同（ActivityScenario + reflection field() +
// FakeHarnessGateway + PolicyActivity.testViewModel，全程零真實寫入）。
// 鎖定：風險詳情可重開、ack gate 取消零寫入（含 ack write-id 不動）、
// ack gate 接受後 proceeds 至 empty-guide、已 ack 快取路徑不再彈 gate、
// finish/destroy 後 slot handle 已釋放、empty-guide 對話框的生命週期
// （重開 + destroy 釋放）。
// 本檔以記憶體 spy HookPolicyStore 驅動 Known-empty 草稿（零真實 policy 寫入），
// 而非 harness 預設的 Unknown（policyDraftKnown=false、writeBarBtn disabled）。
// 執行證據：CI locale-instrumentation（emulator 全套）＋實體 SM-T870
// （API 33）本類 6/6 通過（2026-12-15）；其餘實機矩陣仍 NOT RUN。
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PolicyActivityRiskUiTest {

    // Known-empty 的 in-memory spy store：backend 恆為空集合（Known），
    // save/clear 只計數並改記憶體，絕不碰 remote prefs 或真實裝置。
    private class SpyPolicyStore {
        val backend = AtomicReference<Set<String>?>(emptySet())
        val saveCalls = AtomicInteger(0)
        val clearCalls = AtomicInteger(0)
        val store: HookPolicyStore = HookPolicyStore(
            loadRaw = { backend.get() },
            saveRaw = { v ->
                if (v == null) {
                    clearCalls.incrementAndGet()
                    backend.set(emptySet())
                    true
                } else {
                    saveCalls.incrementAndGet()
                    backend.set(v)
                    true
                }
            },
        )
    }

    private fun field(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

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
        assertTrue("clearing risk ack prefs must commit",
            riskPrefs().edit().clear().commit())
        // prefs 只是 durable seed；行程級 owner 的 latch 必須同步重設（同 Main 版）。
        ProcessRiskAckState.reseedForTests(false)
    }

    private fun markAcked() {
        assertTrue("marking risk ack prefs must commit",
            riskPrefs().edit().putBoolean(RISK_ACK_KEY, true).commit())
        ProcessRiskAckState.reseedForTests(true)
    }

    private fun isAcked(): Boolean = try {
        riskPrefs().getBoolean(RISK_ACK_KEY, false)
    } catch (e: Throwable) {
        // Fail fast：prefs 讀不到是 fixture 壞掉，不得靜默當成「未 ack」假綠。
        throw AssertionError("risk ack prefs unreadable", e)
    }

    // (prefs durable ack, 行程級 write-id)：取消路徑 write-id 必須原地不動；
    // 接受路徑 beginWrite 同步遞增（見 gateAccept 測試說明）。
    private fun ackSnapshot(): Pair<Boolean, Long> =
        isAcked() to ProcessRiskAckState.currentWriteIdForTests()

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

    // 按鈕 dismissal 後 slot 必須被 DialogSlot identity-guard 清空（== null），
    // 不只是「不再 showing」——後者對 onDismissed 清空被刪的 mutation 無感。
    private fun awaitSlotGone(scenario: ActivityScenario<PolicyActivity>, slotField: String) {
        HarnessPoll.await(10_000) {
            var gone = false
            scenario.onActivity { activity ->
                gone = slotDialogOn(activity, slotField) == null
            }
            gone
        }
    }

    private fun awaitWriteEnabled(scenario: ActivityScenario<PolicyActivity>) {
        HarnessPoll.await(10_000) {
            var enabled = false
            scenario.onActivity { activity ->
                enabled = (field(activity, "writeBarBtn") as Button).isEnabled
            }
            enabled
        }
    }

    // Known 的落地路徑：VM init 載入（DualViewModel init 以 onIo 讀 store，
    // 無 coordinator 時 hasAuthInit=false、rev fence 跳過）即可 Known，
    // 不需要 PolicyTxCoordinator；refresh() 後 poll Known+IDLE 再排空。
    private fun prepareKnown(vm: DualViewModel) {
        awaitHarnessReady(vm)
        vm.refresh()
        HarnessPoll.await(10_000) {
            vm.state.value.policyDraftKnown &&
                vm.state.value.policyWritePhase == PolicyWritePhase.IDLE
        }
        awaitHarnessDrained(vm)
    }

    private fun tapDetails(scenario: ActivityScenario<PolicyActivity>) {
        scenario.onActivity { activity ->
            val entry = findByTag(activity.window.decorView, "risk_details_entry")
            assertNotNull("risk_details_entry must exist", entry)
            entry!!.performClick()
        }
    }

    // Known 配置下 writeBarBtn 應 enabled（updateCounter: phaseIsIdle &&
    // policyDraftKnown && !pendingClearConfirm）。先等 enabled，再在同一個
    // onActivity snapshot 內 assert isEnabled 後 performClick——不再靠
    // performClick 繞過 disabled（那會讓測試在 Unknown 下也假綠）。
    private fun tapWrite(scenario: ActivityScenario<PolicyActivity>) {
        awaitWriteEnabled(scenario)
        scenario.onActivity { activity ->
            val btn = field(activity, "writeBarBtn") as Button
            assertTrue("writeBarBtn must be enabled in Known configuration", btn.isEnabled)
            btn.performClick()
        }
    }

    private fun clickSlotButton(
        scenario: ActivityScenario<PolicyActivity>,
        slotField: String,
        which: Int,
    ) {
        scenario.onActivity { activity ->
            val dialog = slotDialogOn(activity, slotField)!!
            val button = dialog.getButton(which)
            assertNotNull("dialog button $which must exist", button)
            button!!.performClick()
        }
    }

    @Test
    fun detailsReopenable_editor() {
        var vm: DualViewModel? = null
        var scenario: ActivityScenario<PolicyActivity>? = null
        try {
            clearAck()
            val gw = FakeHarnessGateway(dualId = 95)
            val spy = SpyPolicyStore()
            val created = newHarnessViewModel(
                gw, hookPolicyStore = spy.store, currentUserId = { 0 },
            ).also { vm = it }
            prepareKnown(created)
            val pre = ackSnapshot()
            assertFalse("details flow must start unacknowledged", pre.first)
            assertEquals("details flow must start with no ack write", 0L, pre.second)
            PolicyActivity.testViewModel = created
            val sc = ActivityScenario.launch(PolicyActivity::class.java)
                .also { scenario = it }
            // 第一次：詳細對話框可開。
            tapDetails(sc)
            awaitSlotShowing(sc, RISK_SLOT, showing = true)
            clickSlotButton(sc, RISK_SLOT, AlertDialog.BUTTON_POSITIVE)
            awaitSlotGone(sc, RISK_SLOT)
            // 第二次：可再次開啟（無狀態、不消耗 acknowledgement）。
            tapDetails(sc)
            awaitSlotShowing(sc, RISK_SLOT, showing = true)
            assertFalse("details dialog must never acknowledge", isAcked())
            clickSlotButton(sc, RISK_SLOT, AlertDialog.BUTTON_POSITIVE)
            awaitSlotGone(sc, RISK_SLOT)
            val post = ackSnapshot()
            assertFalse("details must never acknowledge", post.first)
            assertEquals("details must not start an ack write", 0L, post.second)
            assertFalse("details must not latch acknowledgement",
                ProcessRiskAckState.isAcknowledged())
            assertEquals("details must not save policy", 0, spy.saveCalls.get())
            assertEquals("details must not clear policy", 0, spy.clearCalls.get())
            assertEquals("details must not write", 0, gw.installCalls)
            assertEquals("details must not write", 0, gw.writeCalls)
        } finally {
            try { scenario?.close() } catch (_: Throwable) { }
            try { PolicyActivity.testViewModel = null } catch (_: Throwable) { }
            try { clearAck() } catch (_: Throwable) { }
            try { vm?.dispose() } catch (_: Throwable) { }
        }
    }

    // DISCRIMINATING：Known-empty 下 proceed() 不會在 !policyDraftKnown
    // 早退，而是直接 showEditorEmptyGuide。若 NEGATIVE 被誤改成呼叫
    // proceed()，empty-guide slot 會非 null、statusView 也會被改寫，
    // 本測試必紅——舊 Unknown 配置兩者都看不到，故無法區分。
    @Test
    fun ackGateCancel_zeroWrite_editor() {
        var vm: DualViewModel? = null
        var scenario: ActivityScenario<PolicyActivity>? = null
        try {
            clearAck()
            val gw = FakeHarnessGateway(dualId = 95)
            val spy = SpyPolicyStore()
            val created = newHarnessViewModel(
                gw, hookPolicyStore = spy.store, currentUserId = { 0 },
            ).also { vm = it }
            prepareKnown(created)
            PolicyActivity.testViewModel = created
            val sc = ActivityScenario.launch(PolicyActivity::class.java)
                .also { scenario = it }
            // enabled 已證明 collector 落地（policyDraftKnown 同步進 UI）；
            // 此後 gate cancel 不發 VM emission，statusView 應原樣不動。
            awaitWriteEnabled(sc)
            var preTapStatus: String? = null
            sc.onActivity { activity ->
                preTapStatus = (field(activity, "statusView") as TextView).text.toString()
            }
            assertNotNull("pre-tap status must be captured", preTapStatus)
            // gate 出現 → 取消 → 零寫入、不標記、ack write-id 不動。
            tapWrite(sc)
            awaitSlotShowing(sc, RISK_SLOT, showing = true)
            assertFalse("gate before acceptance must leave ack false", isAcked())
            assertEquals("no ack write may start before acceptance",
                0L, ProcessRiskAckState.currentWriteIdForTests())
            clickSlotButton(sc, RISK_SLOT, AlertDialog.BUTTON_NEGATIVE)
            awaitSlotGone(sc, RISK_SLOT)
            assertFalse("gate cancel must not acknowledge", isAcked())
            assertEquals("gate cancel must not start an ack write",
                0L, ProcessRiskAckState.currentWriteIdForTests())
            var emptyGuide: AlertDialog? = null
            var postTapStatus: String? = null
            var unknownRefresh: String? = null
            sc.onActivity { activity ->
                emptyGuide = slotDialogOn(activity, EMPTY_GUIDE_SLOT)
                postTapStatus = (field(activity, "statusView") as TextView).text.toString()
                unknownRefresh = activity.getString(R.string.policy_unknown_refresh)
            }
            assertNull("gate cancel must not show the empty guide", emptyGuide)
            // 雙斷言：!= UNKNOWN_REFRESH 且 == tap 前文字。collector 已在
            // enabled 前落地、cancel 不發 emission，故等值應穩定成立；
            // 任一被 proceed mutation 觸發的路徑（空集導引或 Unknown 指引）
            // 都會讓至少一項失敗。
            assertFalse("gate cancel must not show unknown-refresh guidance",
                postTapStatus == unknownRefresh)
            assertEquals("gate cancel must leave status unchanged",
                preTapStatus, postTapStatus)
            assertEquals("gate cancel must not save policy", 0, spy.saveCalls.get())
            assertEquals("gate cancel must not clear policy", 0, spy.clearCalls.get())
            assertEquals("gate cancel must not write", 0, gw.installCalls)
            assertEquals("gate cancel must not write", 0, gw.writeCalls)
            assertNull("gate cancel must not queue a policy write",
                created.state.value.pendingPolicyWrite)
            assertEquals("gate cancel must leave the write phase idle",
                PolicyWritePhase.IDLE, created.state.value.policyWritePhase)
        } finally {
            try { scenario?.close() } catch (_: Throwable) { }
            try { PolicyActivity.testViewModel = null } catch (_: Throwable) { }
            try { clearAck() } catch (_: Throwable) { }
            try { vm?.dispose() } catch (_: Throwable) { }
        }
    }

    // gate 接受路徑：POSITIVE -> markAcknowledgedAsync（beginWrite 同步
    // 遞增 write-id 並進入 PENDING，之後才在 IO 執行緒 commit+confirm）
    // -> onContinue -> proceed() -> Known-empty 的 empty guide。
    // 故 write-id 在 click 後確定為 1；latch/prefs 則是 async，須 poll。
    @Test
    fun gateAccept_proceedsToEmptyGuide_editor() {
        var vm: DualViewModel? = null
        var scenario: ActivityScenario<PolicyActivity>? = null
        try {
            clearAck()
            val gw = FakeHarnessGateway(dualId = 95)
            val spy = SpyPolicyStore()
            val created = newHarnessViewModel(
                gw, hookPolicyStore = spy.store, currentUserId = { 0 },
            ).also { vm = it }
            prepareKnown(created)
            val pre = ackSnapshot()
            assertFalse("gate accept flow must start unacknowledged", pre.first)
            assertEquals("gate accept flow must start with no ack write", 0L, pre.second)
            PolicyActivity.testViewModel = created
            val sc = ActivityScenario.launch(PolicyActivity::class.java)
                .also { scenario = it }
            tapWrite(sc)
            awaitSlotShowing(sc, RISK_SLOT, showing = true)
            assertFalse("gate before acceptance must leave ack false", isAcked())
            clickSlotButton(sc, RISK_SLOT, AlertDialog.BUTTON_POSITIVE)
            // 單一 snapshot：empty-guide 正在顯示且 risk slot 已清空。
            HarnessPoll.await(10_000) {
                var ok = false
                sc.onActivity { activity ->
                    val emptyGuide = slotDialogOn(activity, EMPTY_GUIDE_SLOT)
                    val risk = slotDialogOn(activity, RISK_SLOT)
                    ok = emptyGuide != null && emptyGuide.isShowing && risk == null
                }
                ok
            }
            awaitSlotGone(sc, RISK_SLOT)
            // async commit：latch CONFIRMED 後 prefs commit 已回 true。
            HarnessPoll.await(10_000) { ProcessRiskAckState.isAcknowledged() }
            assertTrue("acceptance must acknowledge in prefs", isAcked())
            assertEquals("acceptance must start exactly one ack write",
                1L, ProcessRiskAckState.currentWriteIdForTests())
            assertEquals("empty guide must not save policy", 0, spy.saveCalls.get())
            assertEquals("empty guide must not clear policy", 0, spy.clearCalls.get())
            assertEquals("empty guide must not install", 0, gw.installCalls)
            assertEquals("empty guide must not write", 0, gw.writeCalls)
            assertNull("empty guide must not queue a policy write",
                created.state.value.pendingPolicyWrite)
        } finally {
            try { scenario?.close() } catch (_: Throwable) { }
            try { PolicyActivity.testViewModel = null } catch (_: Throwable) { }
            try { clearAck() } catch (_: Throwable) { }
            try { vm?.dispose() } catch (_: Throwable) { }
        }
    }

    // 已 ack（快取）路徑不再彈 gate——點擊直接進入 proceed。Known-empty
    // 下 proceed 直接 showEditorEmptyGuide，故以 empty-guide 的出現
    // （與 risk slot 為 null 在同一 onActivity snapshot）證明越過 gate，
    // 不再 poll statusView 文字或「最後同步草稿」fence（那些會與
    // onResume 後 collector replay 的 emission 競態）。
    @Test
    fun ackedGateSkipped_proceedsWithoutGate_editor() {
        var vm: DualViewModel? = null
        var scenario: ActivityScenario<PolicyActivity>? = null
        try {
            markAcked()
            val gw = FakeHarnessGateway(dualId = 95)
            val spy = SpyPolicyStore()
            val created = newHarnessViewModel(
                gw, hookPolicyStore = spy.store, currentUserId = { 0 },
            ).also { vm = it }
            prepareKnown(created)
            val pre = ackSnapshot()
            assertTrue("acked path must start acknowledged", pre.first)
            PolicyActivity.testViewModel = created
            val sc = ActivityScenario.launch(PolicyActivity::class.java)
                .also { scenario = it }
            tapWrite(sc)
            HarnessPoll.await(10_000) {
                var ok = false
                sc.onActivity { activity ->
                    val emptyGuide = slotDialogOn(activity, EMPTY_GUIDE_SLOT)
                    val risk = slotDialogOn(activity, RISK_SLOT)
                    ok = emptyGuide?.isShowing == true && risk == null
                }
                ok
            }
            var riskDialog: AlertDialog? = null
            sc.onActivity { activity ->
                riskDialog = slotDialogOn(activity, RISK_SLOT)
            }
            assertNull("acked path must not show the gate", riskDialog)
            val post = ackSnapshot()
            assertTrue("ack must survive the cached path", post.first)
            assertEquals("cached path must not start a new ack write",
                pre.second, post.second)
            assertEquals("cached path must not save policy", 0, spy.saveCalls.get())
            assertEquals("cached path must not clear policy", 0, spy.clearCalls.get())
            assertEquals("cached path here must not write", 0, gw.writeCalls)
            assertEquals("cached path here must not install", 0, gw.installCalls)
            assertNull("cached path must not queue a policy write",
                created.state.value.pendingPolicyWrite)
        } finally {
            try { scenario?.close() } catch (_: Throwable) { }
            try { PolicyActivity.testViewModel = null } catch (_: Throwable) { }
            try { clearAck() } catch (_: Throwable) { }
            try { vm?.dispose() } catch (_: Throwable) { }
        }
    }

    @Test
    fun destroyReleasesRiskSlot_editor() {
        var vm: DualViewModel? = null
        var scenario: ActivityScenario<PolicyActivity>? = null
        try {
            clearAck()
            val gw = FakeHarnessGateway(dualId = 95)
            val spy = SpyPolicyStore()
            val created = newHarnessViewModel(
                gw, hookPolicyStore = spy.store, currentUserId = { 0 },
            ).also { vm = it }
            prepareKnown(created)
            PolicyActivity.testViewModel = created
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
            assertEquals("details must not save policy before destroy",
                0, spy.saveCalls.get())
            assertEquals("details must not clear policy before destroy",
                0, spy.clearCalls.get())
            // finish() → onDestroy → slot.clear 先清空再 dismiss。
            // slot 已空與 dialog 不再 showing 必須在同一 poll 條件內同時
            // 成立，避免 clear 清空後、dismiss 前的 ns 級窗口被分離斷言讀到；
            // empty-guide slot 為 null 亦在同一 captured-activity snapshot 內。
            sc.onActivity { activity -> activity.finish() }
            HarnessPoll.await(10_000) {
                val activity = captured ?: return@await false
                val d = dialog ?: return@await false
                slotDialogOn(activity, RISK_SLOT) == null &&
                    slotDialogOn(activity, EMPTY_GUIDE_SLOT) == null &&
                    !d.isShowing
            }
            assertNull("risk slot must be released after destroy",
                captured!!.let { slotDialogOn(it, RISK_SLOT) })
            assertNull("empty-guide slot must stay empty after destroy",
                captured!!.let { slotDialogOn(it, EMPTY_GUIDE_SLOT) })
        } finally {
            try { scenario?.close() } catch (_: Throwable) { }
            try { PolicyActivity.testViewModel = null } catch (_: Throwable) { }
            try { clearAck() } catch (_: Throwable) { }
            try { vm?.dispose() } catch (_: Throwable) { }
        }
    }

    // empty-guide 自然路徑：ack 已確認 + Known-empty 草稿（spy store），
    // 直接走 onWritePolicyClicked → proceed → showEditorEmptyGuide
    // 的真實接線，不再以 reflection 置位 policyDraftKnown/phaseIsIdle。
    @Test
    fun emptyGuideLifecycle_reopenAndDestroyReleases_editor() {
        var vm: DualViewModel? = null
        var scenario: ActivityScenario<PolicyActivity>? = null
        try {
            markAcked()
            val gw = FakeHarnessGateway(dualId = 95)
            val spy = SpyPolicyStore()
            val created = newHarnessViewModel(
                gw, hookPolicyStore = spy.store, currentUserId = { 0 },
            ).also { vm = it }
            prepareKnown(created)
            val pre = ackSnapshot()
            PolicyActivity.testViewModel = created
            val sc = ActivityScenario.launch(PolicyActivity::class.java)
                .also { scenario = it }
            // 第一次：空集導引 dialog 出現（且不經 risk gate）——
            // empty showing 與 risk slot 為 null 在同一 snapshot 內讀。
            tapWrite(sc)
            HarnessPoll.await(10_000) {
                var ok = false
                sc.onActivity { activity ->
                    val emptyGuide = slotDialogOn(activity, EMPTY_GUIDE_SLOT)
                    val risk = slotDialogOn(activity, RISK_SLOT)
                    ok = emptyGuide?.isShowing == true && risk == null
                }
                ok
            }
            clickSlotButton(sc, EMPTY_GUIDE_SLOT, AlertDialog.BUTTON_NEGATIVE)
            awaitSlotGone(sc, EMPTY_GUIDE_SLOT)

            // 第二次：可再次開啟。
            tapWrite(sc)
            awaitSlotShowing(sc, EMPTY_GUIDE_SLOT, showing = true)
            assertEquals("empty guide must not save policy", 0, spy.saveCalls.get())
            assertEquals("empty guide must not clear policy", 0, spy.clearCalls.get())
            assertEquals("empty guide must not write", 0, gw.writeCalls)
            assertEquals("empty guide must not install", 0, gw.installCalls)
            assertNull("empty guide must not queue a policy write",
                created.state.value.pendingPolicyWrite)
            val post = ackSnapshot()
            assertTrue("empty guide must not clear ack", post.first)
            assertEquals("empty guide must not start an ack write",
                pre.second, post.second)

            // destroy：empty-guide slot 必須釋放。此處 risk slot 為 null
            // 只是 release 狀態（本路徑從未安裝 risk dialog），不主張
            // 兩者曾同時被佔用。
            var captured: PolicyActivity? = null
            var capturedDialog: AlertDialog? = null
            sc.onActivity { activity ->
                captured = activity
                capturedDialog = slotDialogOn(activity, EMPTY_GUIDE_SLOT)
                activity.finish()
            }
            assertNotNull("empty-guide dialog must be tracked before destroy",
                capturedDialog)
            HarnessPoll.await(10_000) {
                val activity = captured ?: return@await false
                val d = capturedDialog ?: return@await false
                slotDialogOn(activity, EMPTY_GUIDE_SLOT) == null &&
                    slotDialogOn(activity, RISK_SLOT) == null &&
                    !d.isShowing
            }
        } finally {
            try { scenario?.close() } catch (_: Throwable) { }
            try { PolicyActivity.testViewModel = null } catch (_: Throwable) { }
            try { clearAck() } catch (_: Throwable) { }
            try { vm?.dispose() } catch (_: Throwable) { }
        }
    }

    private companion object {
        const val RISK_SLOT = "riskDialogSlot"
        const val EMPTY_GUIDE_SLOT = "editorEmptyGuideDialogSlot"
    }
}
