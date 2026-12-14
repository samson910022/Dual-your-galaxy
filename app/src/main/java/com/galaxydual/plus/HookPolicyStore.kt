// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
//
// Stage2 (hook-policy-source P1, 階段 2):白名單政策草稿 store (原子單鍵)。
//
// 契約:
// - 保存內容:使用者勾選要放寬的包名集合 (plain package names,非 AppKey,
//   與 SelectionStore 的 "serial:package" 身分鍵分離；政策只關心包名)。
// - 預設空,不自動寫入:任何勾選變更 (toggle/selectVisible/clear) 永不觸碰
//   本 store；只有明確的寫入政策確認 (confirmPolicyWrite) 才存，且與
//   cloneSelected 的裝置寫入分離 (勾選≠安裝，寫草稿≠安裝)。
// - 寫入原子性:單一 string-set key 一次 commit (同步落盤,同行程/重啟後
//   皆可讀；集合僅數十包名，VM 側經 onIo 切 IO 線程，見 DualViewModel)。
// - 取消保存 (clear)/取消確認 (cancel):只刪持久化條目或什麼都不做，永不觸及
//   裝置寫入路徑 (≠卸載≠安裝)。
// - 損壞恢復:無法解析 (條目型別錯亂/ClassCastException 等) -> 視為 Unknown
//   (不拋出、不自清；Stage J3：永不 auto-delete，保留舊快照待顯式重讀)。
//
// 資料流 (Stage2 接線):
// - 本 store 由 remoteHookPolicyStore 綁定 LSPosed remote preferences (非
//   app-private SharedPreferences):app 經 GalaxyApp 取得 XposedService,呼叫
//   getRemotePreferences(group) 寫入/清除草稿;hook 側 DualHook 以
//   getRemotePreferences(同一 group/key) 讀取。
// - owner-user 需求:hook 讀 user 0;政策草稿必須由 owner user 寫入
//   (非 owner 用戶的寫入不會被 hook 讀到)。
// - 服務缺席 (未啟用 LSPosed/尚未取得 binder) 時 provider 回 null,load 回空、
//   save/clear 回 false,統一 fail-closed。
// - DEVICE-UNVERIFIED:JVM 測不到跨行程 LSPosed service 通道,app 寫入後 hook
//   是否真讀到,需 on-device 端到端證明;若讀不到,後續工作為確認 group/user
//   語意,而非改生效點 (WhitelistPatch/PolicySource 本階段不動)。
//
// JVM 可測:序列化/過濾皆為純函數；HookPolicyStore 只依賴注入的
// loadRaw/saveRaw lambdas (測試用 HashMap 後端,生產用
// remoteHookPolicyStore 綁定 LSPosed remote preferences)。
package com.galaxydual.plus

import android.annotation.SuppressLint
import android.content.SharedPreferences
import com.galaxydual.hook.PolicySource
import com.galaxydual.hook.VersionPrefsView
import com.galaxydual.hook.VersionProbeResult
import com.galaxydual.hook.probeVersion
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException

// Phase2 hardening bounds (fail-closed, bounded memory).
// - 備份單一固定鍵覆寫，不無界增長；備份值 ≤4KB（超限/非 Set 型錯亂一律
//   BackupOutcome.Failed，不偽裝成功）；遷移批量刪上限
//   BACKUP_MIGRATION_MAX_KEYS/次（殘留下次再清）。
// - 毒/證據全域 cap：滿時不逐舊、只 bump gen + log + metric 並丟新（fail-closed；
//   毒另置 overflow 閂使次讀強制 Unknown）；讀寫皆 purge stale。
// - stale（GC 後）條目至多殘留至下次寫入 purge（P3a），接受殘留，不長期持有
//   prefs 強引用（WeakPrefKey 弱引）。
// - EVIDENCE_GEN_TTL：observedGen 過期即視為無證據並 best-effort 清除。
internal const val BACKUP_KEY = "dual_policy.bak"
internal const val BACKUP_LEGACY_PREFIX = "dual_policy.bak."
internal const val BACKUP_MAX_CHARS = 4096
internal const val BACKUP_MIGRATION_MAX_KEYS = 512
internal const val POISON_MAX_ENTRIES = 128
internal const val EVIDENCE_MAX_ENTRIES = 128
internal const val EVIDENCE_GEN_TTL = 32L
internal const val FALLBACK_CORRUPT_TYPE = "ClassCastException"

/**
 * PR #90 Phase 2: APP-ONLY durable "enable pending" marker. It lives in the
 * same remote-prefs group but is deliberately NOT a PolicySource key: the
 * Hook gate never reads it, so it cannot change Hook authorization semantics.
 *
 * Written in the SAME commit as optin=true on a Confirmed consent grant, and
 * cleared in the SAME commit as every runtime preference write (the consumer's
 * enable AND any user OFF). That makes cold-start convergence possible without
 * ever reversing a durable user OFF: an OFF cleared the marker on the daemon.
 */
internal const val BBC_ENABLE_PENDING_PREF_KEY = "bbc_enable_pending"

/**
 * PR #96 Phase 2 (P1-2): detailed runtime-write result. [commitEntered] is
 * true only once editor.commit() was actually INVOKED for this attempt; a
 * pre-editor failure (absent prefs, throwing epoch read) is false. The
 * consent holder uses it to decide whether an Unknown OFF outcome carries
 * local-mMap pollution evidence worth fencing.
 */
internal data class BbcRuntimeDetailedResult(
    val outcome: BbcWriteOutcome,
    val commitEntered: Boolean,
)

internal val poisonEvictCount = AtomicLong(0L)
internal val evidenceEvictCount = AtomicLong(0L)
internal val identityMismatchCount = AtomicLong(0L)
// 身份穩定自檢的唯一 identity 訊號是強引用 gate（lastRef.get() === prefs，
// 見 checkPrefsIdentityStable；per-store AtomicReference 預設 globalLastPrefsIdentity）。
// 不做 identityHashCode 追蹤——32-bit hash 有碰撞風險且 GC 引發 wrapper-churn
// 會逃逸（早期 lastPrefsHash 僅供自檢觀察，已刪除；強引用一併持有實體參照）。

internal fun logStore(msg: String) {
    try {
        System.err.println("[HookPolicyStore] $msg")
    } catch (_: Throwable) {
    }
}

// Stage L2 atomic poison fence (P2 #4 + P3a):single global AtomicReference<PoisonState>
// copy-on-write, weak keys, pre-poison seqlock.
//
// A3-8：overflow 閂（cap POISON_MAX_ENTRIES）為永久 fail-closed 狀態：此後一切讀
// 強制 Unavailable（含未來新 before 的讀），且生產中無任何自動清除路徑 —— 復原
// 僅靠「行程重啟」（remotePoison 為行程級 AtomicReference）。resetRemotePoisonForTests
// 僅供單元測試（測試隔離），生產路徑絕不呼叫；故 overflow 發生時除既有
// poisonEvictCount 指標外，另以 poisonOverflowOnceLogged 每行程 log 一行，
// 使「永久 Unavailable」可經 logcat 診斷。
//
// - 舊碼雙原子 (per-store failedPrefs + 全域強引用 set) 有發佈間隙:markFailed 先設
//   本地再加全域,兄弟 store 本地 null 可在間隙兩次 isGloballyPoisoned 皆命中前通過,
//   誤讀樂觀 mMap 為 Known。單 store barrier 測不到 distinct-store 交錯 (Factory
//   MainActivity 每 ViewModel 新建 remoteHookPolicyStore,跨 store 共享同 prefs
//   實例合理)。
// - 新碼單一全域 CAS:mark/ensure/clear 皆為一次 copy-on-write new map+gen+1,
//   無本地/全域兩步。讀者 seqlock:before=global.get();讀 mMap+快照拷貝;
//   after=global.get();若 after.gen!=before.gen 或 after 含 prefs 即 Unknown,
//   丟棄毒讀 (含併發失敗、併發成功清除、mid-getStringSet 突變)。
// - commit-vs-publish 窗:樂觀污染發生在第三方 commit.flush 內,早於舊 markFailed。
//   單 CAS 仍留「污染已發生、發佈未到」窗。故 save 採 pre-poison:resolve 後先 CAS
//   加毒 (gen+1,token=新 gen),再 commit;成功以 token 相等為條件清除 (防 lost-poison:
//   併發更新 token 更大即不清除),失敗再 ensure 加毒。重疊讀必見 gen 變化或毒而 Unknown
//   (成功併發的誤 Unknown 為 fail-closed 可接受)。
// - 弱鍵:WeakPrefKey (identity hash + WeakReference),map 強引 WeakKey、弱引 prefs;
//   GC 後條目 get()==null,永不命中活讀者 (活讀者必持強引),fresh resolve 重估。
//   每次寫入 purge stale (filterKeys get()!=null),讀者忽略 stale;stale 條目至多
//   殘留至下次寫入 purge (P3a)，不長期持有 prefs 強引用。
// - 讀失敗 (含 CCE/暫時 IPC) 即 ensure 加毒後 Unknown (relatch):同實例短路零觸碰,
//   新身份探讀失敗續閂,皆 fail-closed。成功清除僅 token 相等才刪,避免蓋掉併發新毒。
// - resolvePrefs 在圍欄外 (provider 缺席未觸 prefs 即無污染可能,不設旗)。
// - CancellationException 透傳 (取消不得吞為 Unknown/false)。
internal data class PoisonState(
    val entries: Map<WeakPrefKey, Long>,
    val gen: Long,
    // Fail-closed overflow latch: cap 滿丟新時置 true，此後一切讀強制 Unknown
    //（含未來新 before 的讀）。生產路徑無清除機制（remotePoison 為行程級
    // AtomicReference）：復原僅靠行程重啟；resetRemotePoisonForTests 僅供單元
    // 測試隔離，生產絕不呼叫。overflow 時讀路徑每行程 log 一行（見
    // logPoisonOverflowOnce），poisonEvictCount 另計。
    val overflow: Boolean = false,
)

internal class WeakPrefKey(referent: SharedPreferences) : WeakReference<SharedPreferences>(referent) {
    // Note on identityHash collisions: two distinct prefs instances may share
    // the same identityHashCode (32-bit hash, birthday collisions possible).
    // Correctness never relies on the hash alone: equals() requires a === b
    // (referential identity on live referents, GC'd entries never match), so
    // a collision only costs a hash-bucket probe, never a false poison/evidence
    // hit. hashCode is snapshotted at construction so a GC'd key stays stable.
    private val hash = System.identityHashCode(referent)
    override fun hashCode(): Int = hash
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WeakPrefKey) return false
        val a = this.get()
        val b = other.get()
        if (a == null || b == null) return false
        return a === b
    }
}

internal val remotePoison = AtomicReference(PoisonState(emptyMap(), 0))

// NEW-2 (P2): process-wide lock serializing the version
// read->increment->putLong->commit in remoteHookPolicyStore.saveRaw. Without
// it two concurrent save() calls can read the same current version and commit
// duplicate versions; a duplicate later presented as Cleared is then rejected
// by the hook's monotonic gate. Top-level (not per-store) because multiple
// store instances share the same prefs/version key in one process.
//
// SINGLE-WRITER INVARIANT (Phase 3 review F4): in-process, saveRaw is the ONLY
// writer of the version key, and it always does so under this lock — no other
// code path in this tree writes that key. Cross-process, two writers can in
// principle commit the same version, but duplicate/out-of-order versions are
// bounded on the reader side by R06's monotonic version gate (rejects 0 /
// duplicate / replay / downgrade, content-aware at equal version) plus R07's
// seqlock (version-before == version-after around the defensive package-set
// copy), so a torn or duplicate commit cannot replay a revoked package. A
// duplicate writer is therefore not reachable as a correctness bug in this
// tree; if a future writer of the version key is added, it MUST take this lock.
internal val versionCommitLock = Any()

// A3-8: overflow 閂每行程 log-once（永久 fail-closed 狀態必須可診斷；逐次讀
// log 會污染 log buffer，故 once-per-process）。resetRemotePoisonForTests 重置。
internal val poisonOverflowOnceLogged = AtomicBoolean(false)

internal fun logPoisonOverflowOnce(where: String) {
    try {
        if (poisonOverflowOnceLogged.compareAndSet(false, true)) {
            logStore(
                "poison overflow latch engaged ($where): all remote policy reads " +
                    "fail-closed permanently until process restart " +
                    "(resetRemotePoisonForTests is test-only; no production recovery path)",
            )
        }
    } catch (_: Throwable) {
    }
}

// Phase2 #3: poisonPublishHook seam 已刪除（GapCommitPrefs 已可模擬
// commit-vs-publish 窗；可注入全域 var 在 JVM 多執行緒下有 data race，
// @Volatile 亦不如刪除乾淨）。如需重演發佈間隙，一律用 GapCommitPrefs
// 阻塞 commit（見 HookPolicyRemoteStoreTest）。

internal fun resetRemotePoisonForTests() {
    remotePoison.set(PoisonState(emptyMap(), 0))
    // P0: the app-scoped retry intent is process state too; test isolation must
    // clear it alongside the poison fence (production clears on service death).
    clearPendingBbcClassification()
    try {
        poisonOverflowOnceLogged.set(false)
    } catch (_: Throwable) {
    }
    try {
        backupFailureCount.set(0L)
    } catch (_: Throwable) {
    }
    try {
        backupFailureFirstLogAtMs.set(0L)
    } catch (_: Throwable) {
    }
    try {
        remoteCorruptEvidence.set(emptyMap())
    } catch (_: Throwable) {
    }
    try {
        globalLastPrefsIdentity.set(null)
        testIdentityCheckHook = null
    } catch (_: Throwable) {
    }
    try {
        poisonEvictCount.set(0L)
    } catch (_: Throwable) {
    }
    try {
        evidenceEvictCount.set(0L)
    } catch (_: Throwable) {
    }
    try {
        identityMismatchCount.set(0L)
    } catch (_: Throwable) {
    }
}

@Volatile
internal var testIdentityCheckHook: (() -> Unit)? = null

internal val globalLastPrefsIdentity = AtomicReference<SharedPreferences?>(null)

// Phase2 #2 身份穩定自檢：provider() 連續兩次身份不同即視為不穩定
// （libxposed 承諾同一 group 永久同一實例；每次 new wrapper 即違約）。
// - 回傳 true = 穩定（或無毒可信），可繼續正常讀；false = 當次必須
//   fail-closed（回 Unavailable + log + 指標），不靜默信任。
// - 僅當毒/證據非空才 fail-closed（無毒時的合法 swap 如 service 初到
//   不擋）；當次僅 fail-closed，不新增毒（免讀風暴無界），但更新 last
//   使下一穩定讀可恢復（wrapper-churn 永不穩定故永 Unknown；合法 swap
//   首讀 Unknown、次讀穩定即 Known）。
// - 寫路徑不經此門（寫是重同步機會，必須放行以清毒），僅更新 last。
// - 使用強引用（prev === prefs）追蹤實體參照，消除 32-bit hash 碰撞風險與 GC 引發的 wrapper-churn 逃逸；
//   支援 per-store 實例隔離，避免多 store 交互干擾。
internal fun checkPrefsIdentityStable(
    prefs: SharedPreferences,
    lastRef: AtomicReference<SharedPreferences?> = globalLastPrefsIdentity,
): Boolean {
    testIdentityCheckHook?.invoke()
    val curHash = try {
        System.identityHashCode(prefs)
    } catch (_: Throwable) {
        0
    }

    val prev = try {
        lastRef.get()
    } catch (_: Throwable) {
        null
    }
    try {
        lastRef.set(prefs)
    } catch (_: Throwable) {
    }

    if (curHash == 0) {
        try {
            identityMismatchCount.incrementAndGet()
        } catch (_: Throwable) {
        }
        try {
            logStore("provider identity unverifiable (hash 0, fail-closed)")
        } catch (_: Throwable) {
        }
        val poisonedZero = try {
            val s = remotePoison.get()
            s.overflow || s.entries.isNotEmpty()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            true
        }
        val hasEvidenceZero = try {
            remoteCorruptEvidence.get().isNotEmpty()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            true
        }
        if (!poisonedZero && !hasEvidenceZero) return true
        return false
    }

    // 參照身分全等（或首讀無前值）即判定穩定
    if (prev == null || prev === prefs) return true

    try {
        identityMismatchCount.incrementAndGet()
    } catch (_: Throwable) {
    }
    try {
        val prevH = try { System.identityHashCode(prev) } catch (_: Throwable) { 0 }
        val curH = try { System.identityHashCode(prefs) } catch (_: Throwable) { 0 }
        logStore("provider identity changed prevHash=$prevH curHash=$curH (unstable wrapper?)")
    } catch (_: Throwable) {
    }
    val poisoned = try {
        val s = remotePoison.get()
        s.overflow || s.entries.isNotEmpty()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        true
    }
    val hasEvidence = try {
        remoteCorruptEvidence.get().isNotEmpty()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        true
    }
    // 無毒無證據時的不穩定為合法演進（如 service 初到），放行。
    if (!poisoned && !hasEvidence) return true
    return false
}

internal fun notePrefsIdentity(
    prefs: SharedPreferences,
    lastRef: AtomicReference<SharedPreferences?> = globalLastPrefsIdentity,
) {
    try {
        lastRef.set(prefs)
    } catch (_: Throwable) {
    }
}

// 讀路徑 best-effort purge stale（同 gen，不 bump，不影響活讀者）。
internal fun tryPurgeStalePoisonNoBump() {
    try {
        while (true) {
            val cur = try {
                remotePoison.get()
            } catch (_: Throwable) {
                return
            }
            if (cur.entries.isEmpty()) return
            val purged: Map<WeakPrefKey, Long> = try {
                cur.entries.filterKeys { it.get() != null }
            } catch (_: Throwable) {
                return
            }
            if (purged.size == cur.entries.size) return
            val next = PoisonState(purged, cur.gen, cur.overflow)
            if (remotePoison.compareAndSet(cur, next)) return
        }
    } catch (_: Throwable) {
    }
}

// Stage N1 P1: per-instance corruption evidence (trusted CCE diagnosis) stored
// alongside (not instead of) the optimistic-value poison fence.
//
// - poison fence (remotePoison) quarantines the optimistic mMap value: once set,
//   normal reads short-circuit to Unavailable without touching prefs (fail-closed,
//   zero-touch). It does NOT distinguish CCE (Corrupt) from transient IPC
//   (Unavailable) — both set the same fence.
// - evidence (remoteCorruptEvidence) records that THIS prefs instance's fence was
//   caused by a trusted ClassCastException (first CCE key/type observed). Normal
//   reads still return Unavailable for value purposes, but the repair path can
//   consult evidence via loadForRepair()'s authoritative probe (live getStringSet
//   that re-throws CCE as Corrupt, never re-trusting a poisoned Set value).
// - cleared only on verified Known (unpoisoned successful read) or successful
//   save/clear resync (clearPoison token match). Transient failures retain prior
//   evidence; CCE re-records (first-wins per instance).
internal data class CorruptEvidence(val key: String, val typeName: String, val observedGen: Long)

internal val remoteCorruptEvidence = AtomicReference<Map<WeakPrefKey, CorruptEvidence>>(emptyMap())

private fun recordCorruptEvidence(prefs: SharedPreferences, cce: ClassCastException) {
    val keyName = try {
        PolicySource.POLICY_KEY_EXTRA_PACKAGES
    } catch (_: Throwable) {
        // 硬編 fallback：PolicySource 類初始化失敗時再取常量亦拋，免重拋。
        "extra_whitelist_packages"
    }
    val typeName = try {
        cce.javaClass.name
    } catch (_: Throwable) {
        FALLBACK_CORRUPT_TYPE
    }
    while (true) {
        val cur = try {
            remoteCorruptEvidence.get()
        } catch (_: Throwable) {
            return
        }
        val purged: Map<WeakPrefKey, CorruptEvidence> = if (cur.isEmpty()) {
            cur
        } else {
            try {
                cur.filterKeys { it.get() != null }
            } catch (_: Throwable) {
                cur
            }
        }
        val probeKey = try {
            WeakPrefKey(prefs)
        } catch (_: Throwable) {
            return
        }
        // First-wins: retain the original diagnosis for this instance.
        if (purged.containsKey(probeKey)) {
            if (purged.size == cur.size) return
            val next = purged
            if (remoteCorruptEvidence.compareAndSet(cur, next)) return
        } else {
            // 全域 cap：滿時不逐舊（fail-closed，保留舊診斷 first-wins）、丟新 +
            // metric + log。stale 已在 purged 中處理；若仍滿則直接丟新（有 stale
            // 才落盤 purge 結果），新實例本次無證據（值仍經毒圍欄 Unknown）。
            val base = purged
            if (base.size >= EVIDENCE_MAX_ENTRIES) {
                try {
                    evidenceEvictCount.incrementAndGet()
                } catch (_: Throwable) {
                }
                try {
                    logStore("evidence bound drop-new (size cap $EVIDENCE_MAX_ENTRIES)")
                } catch (_: Throwable) {
                }
                if (purged.size == cur.size) return
                if (remoteCorruptEvidence.compareAndSet(cur, purged)) return
            } else {
                val poisonGen = try {
                    remotePoison.get().gen
                } catch (_: Throwable) {
                    0L
                }
                val next = try {
                    base + (WeakPrefKey(prefs) to CorruptEvidence(keyName, typeName, poisonGen))
                } catch (_: Throwable) {
                    return
                }
                if (remoteCorruptEvidence.compareAndSet(cur, next)) return
            }
        }
    }
}

private fun clearCorruptEvidence(prefs: SharedPreferences) {
    while (true) {
        val cur = try {
            remoteCorruptEvidence.get()
        } catch (_: Throwable) {
            return
        }
        if (cur.isEmpty()) return
        val probeKey = try {
            WeakPrefKey(prefs)
        } catch (_: Throwable) {
            return
        }
        val next: Map<WeakPrefKey, CorruptEvidence> = try {
            cur.filterKeys { val r = it.get(); r != null && r !== prefs }
        } catch (_: Throwable) {
            return
        }
        if (next.size == cur.size) {
            // No entry for this instance, but purge stale if any.
            return
        }
        if (remoteCorruptEvidence.compareAndSet(cur, next)) return
    }
}

internal fun hasCorruptEvidence(prefs: SharedPreferences): Boolean {
    try {
        val cur = remoteCorruptEvidence.get()
        if (cur.isEmpty()) return false
        val ev = cur[WeakPrefKey(prefs)] ?: return false
        // Phase2 #7: observedGen 過期 — gen 推進 N 後失效（免陳舊證據永毒）。
        // 過期視為無證據並 best-effort 清除。
        val genNow = try {
            remotePoison.get().gen
        } catch (_: Throwable) {
            ev.observedGen
        }
        if (genNow - ev.observedGen > EVIDENCE_GEN_TTL) {
            try {
                while (true) {
                    val c2 = remoteCorruptEvidence.get()
                    if (c2.isEmpty()) break
                    val n2 = try {
                        c2.filterKeys { val r = it.get(); r != null && r !== prefs }
                    } catch (_: Throwable) {
                        break
                    }
                    if (n2.size == c2.size) break
                    if (remoteCorruptEvidence.compareAndSet(c2, n2)) break
                }
            } catch (_: Throwable) {
            }
            return false
        }
        return true
    } catch (_: Throwable) {
        return false
    }
}

private fun isPoisoned(state: PoisonState, prefs: SharedPreferences): Boolean = try {
    state.entries.containsKey(WeakPrefKey(prefs))
} catch (_: Throwable) {
    false
}

// Pre-publish poison before commit (關 commit-vs-publish 窗)。永遠 bump gen 並以新 gen
// 為 token 覆寫 (即使已毒,亦更新為最新,保证重疊讀見 gen 變化)。回傳 ownToken 供成功清除比對。
// 全域 cap：滿時不逐舊（fail-closed，保留舊毒）、只 bump gen + log + metric 並丟新，
// 另置 overflow 閂使次讀（含未來新 before 的讀）強制 Unknown。
private fun prePoison(prefs: SharedPreferences): Long {
    while (true) {
        val cur = remotePoison.get()
        val purged = if (cur.entries.isEmpty()) {
            cur.entries
        } else {
            try {
                cur.entries.filterKeys { it.get() != null }
            } catch (_: Throwable) {
                cur.entries
            }
        }
        val cleaned = if (purged.isEmpty()) {
            purged
        } else {
            try {
                purged.filterKeys { it.get() !== prefs }
            } catch (_: Throwable) {
                purged
            }
        }
        // 全域 cap：滿時不逐舊、丟新 + overflow 閂（fail-closed，免逐出舊毒致舊
        // 實例樂觀污染被誤信）。重疊讀見 gen 變化而 Unknown；未來讀見 overflow
        // 亦 Unknown（零觸碰短路）。僅 reset 清閂（生產單實例永不滿）。
        if (cleaned.size >= POISON_MAX_ENTRIES) {
            try {
                poisonEvictCount.incrementAndGet()
            } catch (_: Throwable) {
            }
            try {
                logStore("poison bound drop-new + overflow latch (size cap $POISON_MAX_ENTRIES)")
            } catch (_: Throwable) {
            }
            val newGen = cur.gen + 1
            val next = try {
                PoisonState(cleaned, newGen, overflow = true)
            } catch (_: Throwable) {
                return cur.gen
            }
            if (remotePoison.compareAndSet(cur, next)) return newGen
        } else {
            val newGen = cur.gen + 1
            val next = try {
                PoisonState(cleaned + (WeakPrefKey(prefs) to newGen), newGen, cur.overflow)
            } catch (_: Throwable) {
                return cur.gen
            }
            if (remotePoison.compareAndSet(cur, next)) return newGen
        }
    }
}

private fun ensurePoisoned(prefs: SharedPreferences): Long = prePoison(prefs)

// 僅 token 相等才刪 (防 lost-poison:併發更新 token 更大即有更新毒,不清除)。
// 已乾淨時若僅 stale 即 purge-only 不 bump（不影響活讀者）；僅真正增刪活條目才 bump。
private fun clearPoison(prefs: SharedPreferences, ownToken: Long): Boolean {
    while (true) {
        val cur = remotePoison.get()
        val curToken: Long? = try {
            cur.entries[WeakPrefKey(prefs)]
        } catch (_: Throwable) {
            null
        }
        if (curToken == null) {
            if (cur.entries.isEmpty()) return true
            val purged: Map<WeakPrefKey, Long> = try {
                cur.entries.filterKeys { it.get() != null }
            } catch (_: Throwable) {
                return true
            }
            if (purged.size == cur.entries.size) return true
            // Phase2 #4: 僅 stale purge，不 bump gen（活讀者不受影響）；保留 overflow 閂。
            val next = PoisonState(purged, cur.gen, cur.overflow)
            if (remotePoison.compareAndSet(cur, next)) return true
        } else {
            if (curToken != ownToken) return false
            val newMap: Map<WeakPrefKey, Long> = try {
                cur.entries.filterKeys { val r = it.get(); r != null && r !== prefs }
            } catch (_: Throwable) {
                return false
            }
            val next = PoisonState(newMap, cur.gen + 1, cur.overflow)
            if (remotePoison.compareAndSet(cur, next)) return true
        }
    }
}

// Phase 2 fail-closed 旗標：同實例失敗後不再試探（第 2 層已刪除，見下）。
// （曾有 REMOTE_POLICY_RETRY_AFTER_MS 同實例超時試探，現已移除以免誤用。）

// 過濾 (純函數):null 與非法 token 皆捨去 (不連坐整筆)，永不拋出;與 hook 側
// PolicySource.sanitize 的 null-token 語意對齊 (端到端快照可能跨行程帶入 null)。
// 文法單一來源:直接用 hook 側公開的 PolicySource.isValidPackage (同一
// [a-zA-Z0-9._-]+ 文法),避免 app/hook 各自維護 regex 而漂移。
fun sanitizeHookPolicy(raw: Set<String?>): Set<String> = PolicySource.sanitize(raw)

// 原子政策草稿 store。loadRaw/saveRaw 注入:
// - 生產:LSPosed remote preferences 單鍵 commit (見底部 remoteHookPolicyStore)。
// - 測試:HashMap 後端。
// saveRaw 回傳寫入是否成功；save/clear 自身捕捉例外並回傳 false，
// load 捕捉例外回 Unknown 不刪鍵 (Unavailable/Corrupt，見各方法註解；
// Stage J3 永不 auto-delete，CCE 亦僅回 Corrupt 不自清)，故本類對呼叫端永不拋出。
// 讀取結果:區分「已確認值」(含確認空) 與「未知/無法讀取」(service 缺席、
// IPC 失敗) 與「損壞」(型別損壞 CCE)。UI/VM 不得把 Unknown/損壞當成確認空。
// Stage L4 P2#3 split: Unknown(interface) -> Unavailable(null/IPC/timeout/
// non-CCE) | Corrupt(CCE)。`is Unknown` 仍為「非 Known」總稱（保既有 fence 語義）；
// 值構造一律用 Unavailable/Corrupt（Unknown 本身不再有單例）。
sealed interface LoadResult {
    data class Known(val packages: Set<String>) : LoadResult
    sealed interface Unknown : LoadResult
    data object Unavailable : Unknown
    data object Corrupt : Unknown
}

// Stage L4 P2#3 repair primitive 結果（永不 auto-called，僅 VM 修復流程調用）。
// RepairedNoBackup（A3-1）：刪除＋post-read 驗證皆成功，但 best-effort 備份
// 失敗（commit false／拋出／讀回不一致）→ 舊損壞內容未被保留。修復本身已發生
// （與 Repaired 相同的資料結果），差別僅在誠實揭露證據遺失；呼叫端不得以
// 「已備份」語氣宣稱，亦不得因此回退為 FAILED（刪除確實發生）。
sealed interface RepairResult {
    data object Repaired : RepairResult
    data object RepairedNoBackup : RepairResult
    data object RepairFailed : RepairResult
    data object ServiceUnavailable : RepairResult
}

// A3-1: repair backup 嘗試結果（內部）。
// - Written：備份 commit 成功且讀回 BACKUP_KEY 內容與寫入一致（已驗證）。
// - Failed：備份拋出／commit 回 false／讀回缺席或數值不一致 → 證據未保留。
//   （CancellationException 永不降級為 Failed，一律透傳。）
// - Skipped：本 store 未設備份鉤子（預設 no-op；直接注入後端／單測情境）。
//   備份語意不適用，不算失敗（生產 remote 綁定一律會設鉤子，見
//   remoteHookPolicyStore setBackupHook）。
internal enum class BackupOutcome { Written, Failed, Skipped }

// A3-1: 備份失敗計數（identityMismatchCount 模式；單調）。單一計數點在
// repairCorrupt（涵蓋內建鉤子與回報 Failed 的自訂鉤子）；log 經 logStore
// 一行。resetRemotePoisonForTests 會歸零（測試隔離）。
internal val backupFailureCount = AtomicLong(0L)

class HookPolicyStore(
    private val loadRaw: () -> Set<String>?,
    private val saveRaw: (Set<String>?) -> Boolean,
    // Stage L4: service 可用性探針（remote 傳入 provider!=null；測試預設 true）。
    // repairCorrupt 藉此區分 ServiceUnavailable vs RepairFailed。
    private val isServiceAvailable: () -> Boolean = { true },
    // Stage N1 P1: repair-specific authoritative probe (remote 傳入繞毒直探；
    // 直接注入後端預設 null → loadForRepair() 即 loadResult())。VM 修復 pre/final
    // 讀一律經 loadForRepair()，正常 refresh/save/clear 仍經 loadResult()。
    private val repairProbe: (() -> LoadResult)? = null,
    // PR #74 G1: BBC injection opt-out (dual_policy/bbc_injection_enabled).
    // SEPARATE from the packages/version single-commit and the poison/seqlock
    // machinery: a boolean preference cannot corrupt the policy draft snapshot.
    // The BBC key is outside the draft poison/commit fence on purpose.
    // Direct-injected test backends default to "absent" (read => default true).
    //
    // DOC-F08: there is deliberately NO standalone saveBbcEnabledRaw seam any
    // more. Every runtime preference write goes through
    // saveBbcRuntimeAndPendingRaw below, so the app-only enable-pending marker
    // is cleared in the SAME commit on every path (legacy wrapper included).
    private val loadBbcEnabledRaw: () -> Boolean? = { null },
    // PR5 Phase B2 (#80): pre-activation consent (dual_policy/bbc_preactivation_optin).
    // Deliberately a SEPARATE single-key boolean seam from bbc_injection_enabled:
    // the hook reads it as the real "new install = OFF until consent" gate.
    // Absent/failed read => null => NOT opted in (fail-closed, unlike the legacy
    // default-true BBC opt-out). Failed write => false => BbcWriteOutcome.Unknown;
    // the optimistic local mMap may be polluted, so a re-read is not authority.
    // Direct-injected test backends default to absent / failed write.
    private val loadBbcPreactivationOptinRaw: () -> Boolean? = { null },
    private val saveBbcPreactivationOptinRaw: (Boolean) -> Boolean = { false },
    // Phase 2: the "enable pending" marker is written ATOMICALLY with optin=true
    // on a Confirmed grant. The legacy single-key seam above is left intact for
    // its existing callers/tests; production grant uses this paired seam.
    // Direct-injected test backends default to a failed commit (fail closed).
    private val saveBbcConsentGrantRaw: () -> Boolean = { false },
    // Phase 2: every runtime preference write also clears the pending marker
    // in the SAME commit, so a user OFF atomically cancels a pending enable.
    private val saveBbcRuntimeAndPendingRaw: (Boolean, Boolean) -> Boolean = { _, _ -> false },
    // PR #90 Phase C (+ final fixer): AUTHORITATIVE durable reads for the app-scoped
    // consent holder. These are `contains()`-style reads from the CURRENT service
    // generation's prefs instance, used only on bind/resync. A failed read is
    // null (never "granted"); the holder additionally fences them by generation
    // so a polluted local mMap from a failed commit can never clear Unknown.
    // The migration marker completes the opt-in/classification pair: the app
    // must not authorize Legacy on PRE_UPGRADE_EXISTING without it.
    // Direct-injected test backends default to absent / unreadable.
    private val readBbcPreactivationOptinAuthoritativeRaw: () -> Boolean? = { null },
    // Final fixer: the migration marker is a SECOND durable proof for a genuine
    // upgrade (PRE_UPGRADE_EXISTING). Like the opt-in key, read it with
    // contains() so absent is a definite false and a read failure is null.
    // Direct-injected test backends default to absent / unreadable.
    private val readBbcLegacyMigratedAuthoritativeRaw: () -> Boolean? = { null },
    // PR #90 review: ONE coherent snapshot of ALL consent-authoritative keys,
    // mirroring the Hook-side BbcCoherentPrefsSnapshot. Unlike the per-key seams
    // above (kept for their existing callers), this reads ONE prefs instance and
    // maps any failure / wrong type / mismatch to a single fail-closed result so
    // App and Hook cannot disagree about the same durable bytes. Cancellation
    // still propagates. Direct-injected test backends default to fail-closed.
    private val readBbcConsentDurableRaw: () -> BbcConsentDurableSnapshot = {
        BbcConsentDurableSnapshot.failClosed()
    },
) {

    // E07 (PR #74 R4): app-process-local, one-shot signal that a SUCCESSFUL
    // version-key commit repaired a VersionProbeResult.Invalid key
    // (Invalid -> curVer=0 -> newVer=1). Only the production saveRaw sets it
    // (both save() and clear() route through saveRaw); no prefs key, no IPC
    // and no epoch/generation are added.
    //
    // HONESTY CONTRACT: this is NOT proof of hook state. A hook already running
    // with lastBbcSeenVersion > 1 treats the repaired v1 as a decreasing replay
    // and keeps its previous sticky snapshot — a successful App commit does
    // NOT prove the repair took effect in that process. The VM consumes this
    // signal after a true save/clear result to show a hook-restart hint; no
    // claim about the hook's actual version is made (DEVICE-UNVERIFIED).
    private val invalidVersionRepaired = AtomicBoolean(false)

    // Production wiring seam only (remoteHookPolicyStore's saveRaw lambda runs
    // before the store instance exists). Never call from UI code.
    internal fun noteInvalidVersionRepaired() {
        invalidVersionRepaired.set(true)
    }

    // One-shot drain: true at most once per repaired commit, then false.
    fun consumeInvalidVersionRepair(): Boolean = invalidVersionRepaired.getAndSet(false)

    // PR #74 G1: persisted, owner-controlled BBC injection preference.
    // Default TRUE when the key is absent or the read fails (preserve shipped
    // behavior; "off" is not a safety guarantee — Samsung's cold-start deletion
    // happens before the BBC callback, issue #75). CancellationException is
    // propagated; all other throwables are swallowed (store never throws).
    //
    // PR #74 R3-1: this is only a READ of the persisted key; it cannot tell
    // whether a write was confirmed. A failed write returns false/Unknown from
    // the write seam even though this optimistic-local-process read may return
    // the NEW value. Never reconstruct write confirmation from this Boolean.
    fun isBbcInjectionEnabled(): Boolean = try {
        loadBbcEnabledRaw() ?: true
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        true
    }

    // PR #74 G1: atomic single-key commit of the BBC preference. Best-effort:
    // returns false on failure (provider absent / IPC failure), never throws
    // except CancellationException. Does NOT touch packages/version or poison.
    //
    // PR #74 R3-1: `false` means UNKNOWN — NOT "still the old value". A remote
    // prefs commit can flush the optimistic local mMap before the binder fails,
    // so this process may read the NEW value back after a failed commit. There
    // is no evidence that the previous value survived; callers needing that
    // distinction must use setBbcInjectionEnabledDetailed(). The BBC key stays
    // outside the packages/version atomic commit and the poison/commit fence.
    fun setBbcInjectionEnabled(enabled: Boolean): Boolean =
        setBbcInjectionEnabledDetailed(enabled) is BbcWriteOutcome.Confirmed

    // PR #74 R3-1: tri-state write seam. Confirmed(value) = the daemon
    // acknowledged the PERSISTED PREFERENCE (never an assertion about immediate
    // hook behavior — the hook may read a cached value). Unknown = commit(false)
    // or a throw; the local mMap may be optimistically polluted, and Unknown
    // must NEVER be treated as "restored to the old value". The BBC opt-out is
    // NOT a Samsung cold-start deletion guard (issue #75).
    //
    // DOC-F08: this legacy seam now routes through the SAME atomic commit as
    // setBbcRuntimeAndEnablePendingDetailed(enabled, pending = false), so it
    // also clears the app-only enable-pending marker. Two write paths with
    // different marker contracts would let a legacy toggle leave a stale
    // pending grant behind.
    //
    // Best-effort like the legacy wrapper: every Throwable other than
    // CancellationException maps to Unknown and is swallowed. CancellationException
    // is deliberately preserved as an interruption (not a write outcome); the
    // app-scoped BbcToggleCoordinator runs under a SupervisorJob so a cancellation
    // never surfaces as a failure toast. dispose() is UI-only (D05) and must not
    // cancel the shared actor or an in-flight commit.
    internal fun setBbcInjectionEnabledDetailed(enabled: Boolean): BbcWriteOutcome =
        setBbcRuntimeAndEnablePendingDetailed(enabled, pending = false)

    // PR5 Phase B2 (#80): persisted pre-activation consent. Unlike the legacy
    // BBC opt-out (default true), an ABSENT key and ANY read failure mean
    // "NOT opted in" — the hook's new-install effect gate stays closed. A key
    // explicitly written false is likewise not opted in. CancellationException
    // stays an interruption (same contract as isBbcInjectionEnabled).
    //
    // TEST-ONLY (no production caller): exercised by
    // HookPolicyStorePreactivationTest and a source-shape check; production
    // reads consent through the generation-stamped BbcIoSession path.
    @androidx.annotation.VisibleForTesting
    fun isBbcPreactivationOptIn(): Boolean = try {
        loadBbcPreactivationOptinRaw() ?: false
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        false
    }

    // Best-effort single-key commit of the consent preference. Boolean wrapper
    // is true ONLY for a Confirmed write; never infer confirmation from a
    // follow-up read of the optimistic local mMap.
    @Deprecated(
        "test compatibility only; use setBbcConsentGrantDetailed / consentCommitAt",
        ReplaceWith("setBbcConsentGrantDetailed()"),
    )
    fun setBbcPreactivationOptIn(enabled: Boolean): Boolean =
        setBbcPreactivationOptInDetailed(enabled) is BbcWriteOutcome.Confirmed

    // Tri-state write seam mirroring setBbcInjectionEnabledDetailed(): a
    // commit(false)/throw is Unknown, NOT "the old value survived". No hook
    // behavior is asserted: Confirmed only means the daemon persisted the key.
    // PR3 epoch: TEST-ONLY semantics are deliberately retained here — this seam
    // does NOT stamp POLICY_KEY_BBC_CONSENT_GRANTED_EPOCH. Production grants go
    // through setBbcConsentGrantDetailed(), which stamps granted=current in the
    // same commit; using this seam in production would leave an unstamped
    // opt-in that a later revocation epoch increment correctly refuses.
    @Deprecated(
        "test compatibility only; use setBbcConsentGrantDetailed / consentCommitAt",
        ReplaceWith("setBbcConsentGrantDetailed()"),
    )
    internal fun setBbcPreactivationOptInDetailed(enabled: Boolean): BbcWriteOutcome = try {
        if (saveBbcPreactivationOptinRaw(enabled)) {
            BbcWriteOutcome.Confirmed(enabled)
        } else {
            BbcWriteOutcome.Unknown
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        BbcWriteOutcome.Unknown
    }

    /**
     * Phase 2 cold-start fix: the Confirmed consent write that persists
     * optin=true ALSO persists the app-only enable-pending marker in the same
     * atomic commit. Only this seam may set the marker. CancellationException
     * remains an interruption; any other throwable is Unknown (fail closed).
     */
    internal fun setBbcConsentGrantDetailed(): BbcWriteOutcome = try {
        if (saveBbcConsentGrantRaw()) {
            BbcWriteOutcome.Confirmed(true)
        } else {
            BbcWriteOutcome.Unknown
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        BbcWriteOutcome.Unknown
    }

    /**
     * Phase 2 cold-start fix: a runtime preference commit also clears the
     * enable-pending marker in the SAME commit. This is what makes a durable
     * user OFF cancel a pending enable across process death. [pending] is
     * always false in production; the parameter documents the atomic contract.
     */
    internal fun setBbcRuntimeAndEnablePendingDetailed(
        enabled: Boolean,
        pending: Boolean = false,
    ): BbcWriteOutcome =
        setBbcRuntimeAndEnablePendingCommitEntryDetailed(enabled, pending).outcome

    /**
     * P1-2 detailed variant of [setBbcRuntimeAndEnablePendingDetailed]:
     * carries whether an editor commit was actually ENTERED. Same CE
     * propagation and Unknown-on-throw contract; a throw from the raw seam
     * reports commitEntered=false (no entry evidence beyond the seam).
     */
    internal fun setBbcRuntimeAndEnablePendingCommitEntryDetailed(
        enabled: Boolean,
        pending: Boolean = false,
    ): BbcRuntimeDetailedResult = try {
        val detailedRaw = runtimeDetailedRawOverride
        if (detailedRaw != null) {
            detailedRaw(enabled, pending)
        } else {
            // Direct-injected Boolean backends carry no entry evidence;
            // entry is only certain on a successful commit.
            val ok = saveBbcRuntimeAndPendingRaw(enabled, pending)
            BbcRuntimeDetailedResult(
                if (ok) BbcWriteOutcome.Confirmed(enabled) else BbcWriteOutcome.Unknown,
                commitEntered = ok,
            )
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        BbcRuntimeDetailedResult(BbcWriteOutcome.Unknown, commitEntered = false)
    }

    // PR #96 Phase 2 (P1-2) production wiring seam (same pattern as
    // setCorruptEvidenceProbe): remoteHookPolicyStore installs its
    // commitEntered-tracking writer here because the public constructor
    // cannot expose the internal detailed result type.
    @Volatile
    private var runtimeDetailedRawOverride:
        ((Boolean, Boolean) -> BbcRuntimeDetailedResult)? = null

    internal fun setBbcRuntimeDetailedRawOverride(
        raw: (Boolean, Boolean) -> BbcRuntimeDetailedResult,
    ) {
        runtimeDetailedRawOverride = raw
    }

    // PR #90 Phase C: authoritative opt-in read. Uses `contains()` so an absent
    // key is a definite false and a read failure is null. This is NOT used as a
    // grant source by itself: the holder only accepts it from the current
    // service generation and never lets it clear a durable Unknown fence.
    //
    // TEST-ONLY (no production caller): exercised by
    // HookPolicyStorePreactivationTest; production goes through the
    // generation-stamped BbcIoSession read.
    @androidx.annotation.VisibleForTesting
    internal fun readBbcPreactivationOptInAuthoritative(): Boolean? = try {
        readBbcPreactivationOptinAuthoritativeRaw()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        null
    }

    // Final fixer: authoritative migration-marker read, mirroring the opt-in
    // read above. `contains()` => absent is a definite false; a read failure is
    // null and never authorizes Legacy. The app consent resync reads the
    // coherent snapshot instead.
    //
    // TEST-ONLY (no production caller): exercised by
    // HookPolicyStorePreactivationTest.
    @androidx.annotation.VisibleForTesting
    internal fun readBbcLegacyMigratedAuthoritative(): Boolean? = try {
        readBbcLegacyMigratedAuthoritativeRaw()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        null
    }

    /**
     * PR #90 review: the AUTHORITATIVE durable read used for app consent
     * resolution. All keys come from ONE coherent [BbcConsentDurableSnapshot];
     * a failed/invalid/torn read masks the WHOLE snapshot (never a hybrid of
     * two generations, never an inferred default-true runtime value). The
     * generation is supplied by the caller (the app-scoped holder owns it).
     */
    internal fun readBbcConsentAuthoritative(): BbcConsentDurableSnapshot = try {
        readBbcConsentDurableRaw()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        BbcConsentDurableSnapshot.failClosed()
    }

    /**
     * R5-02: authoritative four-state persisted effect-value read used by the
     * app IO lane (never on Main). Taken from the SAME coherent snapshot as the
     * consent keys, with `contains()` semantics and NO default-true fallback:
     *  * ABSENT = no explicit opt-out (configuration permits ON for an
     *    authorized install, but not an acknowledgement);
     *  * FALSE / TRUE = definite persisted values;
     *  * UNAVAILABLE = wrong type / read failure / binder absence / torn
     *    snapshot. It must never become TRUE and never render checked.
     *
     * This is a READ, never a write acknowledgement — callers fold it in as a
     * provisional seed, not as Confirmed.
     */
    internal fun readBbcInjectionEnabledAuthoritative(): BbcRuntimePrefValue = try {
        readBbcConsentDurableRaw().let { snapshot ->
            if (snapshot.coherent) snapshot.runtime else BbcRuntimePrefValue.UNAVAILABLE
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        BbcRuntimePrefValue.UNAVAILABLE
    }

    // Stage N1 P1 repair-aware read: Corrupt evidence retained while value stays
    // fail-closed. Direct backends (repairProbe null) delegate to loadResult()
    // (no poison → already authoritative). Remote probe bypasses the poison
    // short-circuit with a live getStringSet: CCE → Corrupt (trusted), poisoned
    // Set success → Unavailable (never re-trust optimistic mMap), verified
    // Known → Known (+clears evidence). CE 透傳，其餘轉 Unavailable。
    fun loadForRepair(): LoadResult {
        val probe = repairProbe ?: return loadResult()
        try {
            return probe()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return LoadResult.Unavailable
        }
    }

    // Test/VM hook: whether THIS store's remote backend currently holds trusted
    // Corrupt evidence (poisoned by CCE). Direct backends (no probe) report
    // whether the latest load was Corrupt via a fresh loadResult() check? No —
    // to avoid extra IO, direct stores return false; callers use loadForRepair()
    // (== loadResult()) for the authoritative answer. Remote overrides via probe.
    fun hasCorruptEvidence(): Boolean {
        val probeHas: (() -> Boolean)? = corruptEvidenceProbe
        if (probeHas != null) {
            try {
                return probeHas()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                return false
            }
        }
        return false
    }

    @Volatile
    private var corruptEvidenceProbe: (() -> Boolean)? = null

    internal fun setCorruptEvidenceProbe(probe: () -> Boolean) {
        corruptEvidenceProbe = probe
    }
    // 讀草稿結果:損壞 (拋出，如條目型別錯亂的 ClassCastException) -> Corrupt，
    // 永不 auto-delete（Stage J3 P1：CCE 自清會在 untrusted type
    // confusion 下刪除有效草稿，fail-closed 要求保留舊快照、僅標 Corrupt；
    // 自癒僅經 repairCorrupt 備份＋清除，絕不直接刪主鍵）。
    // 與 remoteHookPolicyStore.loadRaw 的分工:provider() 解析失敗 (暫時性
    // IPC/service 缺席) 已在綁定層轉為 null (Unavailable、不自清,避免刪掉有效
    // 草稿);會走到 ClassCastException catch 的只剩值/型別損壞,亦不自清。
    // 其他例外 (例如 getStringSet 的暫時性 IPC 失敗) 視為 Unavailable,不清除
    // 有效草稿 (避免資料遺失)。
    // Phase 4:抓 Throwable (含 Error 如 AssertionError) 轉 Unavailable/false,
    // 但保留 CancellationException 透傳 (協程取消不得被吞為 Unavailable)。
    // 與 P1-2 對齊:store 層永不拋出 (取消除外)。
    // Stage L4: CCE（含其子類）一律 Corrupt；其餘 Throwable 一律 Unavailable。
    fun loadResult(): LoadResult = try {
        val raw = loadRaw()
        if (raw == null) LoadResult.Unavailable else LoadResult.Known(sanitizeHookPolicy(raw))
    } catch (_: ClassCastException) {
        // Stage J3:永不 auto-delete（見上）；保留舊快照，僅回 Corrupt。
        // Stage L4: CCE 即 Corrupt（非 Unavailable），觸發修復流程；
        // 所有非 Known 草稿皆 fail-closed（盲清已停用）。
        LoadResult.Corrupt
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        // 暫時性/其他非損壞錯誤 (含 Error):視為 Unavailable,不清除有效草稿。
        LoadResult.Unavailable
    }

    // 相容別名:回傳 Set (Unknown -> 空)。新程式請優先使用 loadResult()。
    // blind-overwrite 誤用防線:直接回空會把 Unknown (未確認) 偽裝成確認空，
    // 呼叫端若以此為基礎寫回即覆寫未見內容；故標 Deprecated,新程式一律用
    // loadResult() 區分 Known/Unknown。
    @Deprecated("Use loadResult()", ReplaceWith("loadResult()"))
    fun load(): Set<String> = when (val r = loadResult()) {
        is LoadResult.Known -> r.packages
        is LoadResult.Unknown -> emptySet()
    }

    // 保存 (原子單鍵 commit，全量取代 REPLACEMENT：putStringSet 整組覆寫，
    // 非合併累加；先寫 200 再寫 112 最終僅剩 112)。空集合亦寫出 (明確寫入空草稿)；非法 token
    // 在此過濾 (VM 層已按 catalog 映射，生產第二道，見 DualViewModel)。
    fun save(packages: Set<String>): Boolean = try {
        saveRaw(sanitizeHookPolicy(packages))
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        false
    }

    // 取消保存:只刪持久化條目，不碰任何裝置寫入路徑 (≠卸載≠安裝)。
    fun clear(): Boolean = try {
        saveRaw(null)
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        false
    }

    // Stage L4 P2#3 顯式修復原語（永不 auto-called，僅 VM 修復流程調用；M4 P3）：
    // best-effort 備份至 dual_policy.bak（writable 時；prefs.all 或型別錯亂值
    // 皆可能拋出，備份失敗不擋修復，但 A3-1：讀回 BACKUP_KEY 驗證，失敗即回
    // RepairedNoBackup 並 log＋backupFailureCount++，絕不靜默宣稱證據保留），
    // remove(KEY).commit()，post-read 驗證 Known(empty)。
    // - ServiceUnavailable：服務缺席（isServiceAvailable false 或 clear 回 false
    //   且當下不可寫）。
    // - Repaired：clear 成功＋post-read 為 Known(empty)＋備份 Written 或 Skipped
    //   （直接後端無備份語意；生產 remote 一律有鉤子）。
    // - RepairedNoBackup（A3-1）：clear 成功＋post-read 為 Known(empty)，但備份
    //   Failed → 刪除發生、舊內容未保留；呼叫端須誠實揭露。
    // - RepairFailed：其餘（clear 回 false/拋出、post-read 非空或仍 Unknown/Corrupt）。
    // CE 透傳（取消不得被吞為失敗；亦不得降級為 RepairedNoBackup）。
    fun repairCorrupt(): RepairResult {
        val available = try {
            isServiceAvailable()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
        if (!available) return RepairResult.ServiceUnavailable
        // Best-effort 備份（writable 時）：嘗試讀取原始物件字串化備份，prefs.all
        // 或型別錯亂值皆可能拋出；備份僅 best-effort、可能失敗、無法保證可恢復，
        // 失敗仍繼續刪除（不擋修復），但 A3-1：失敗須記數＋log＋RepairedNoBackup，
        // 絕不靜默刪除後仍報 Repaired。故損壞修復為破壞性操作，備份不能視為保證。
        // 損壞值經 loadRaw 即拋 CCE，故此處僅能備份可讀值；損壞本體無法經型別
        // 安全通道備份，仍以清除＋驗證為主，備份失敗不擋修復。
        val backupOutcome: BackupOutcome = try {
            val ts = try { System.currentTimeMillis() } catch (_: Throwable) { 0L }
            backupCorruptBestEffort(ts)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // 鉤子自身拋出（非 CE）→ 備份失敗，仍繼續（fail-honest，不 fail-silent）。
            recordRepairBackupFailure("hook threw (non-CE)")
        }
        // A3-1: 單一計數點 — 任何 Failed 結局（內建鉤子擲出/回報，或自訂鉤子
        // 直接回報 Failed）都算一次備份失敗，確保可觀測。計數永遠無條件遞增。
        if (backupOutcome == BackupOutcome.Failed) {
            try {
                backupFailureCount.incrementAndGet()
            } catch (_: Throwable) {
            }
            // SL5: throttle on EVERY backup failure; the 24h timestamp check is
            // the rate limiter (one stderr line per 24h per process).
            try {
                maybeLogFirstBackupFailure()
            } catch (_: Throwable) {
            }
        }
        val cleared: Boolean = try {
            saveRaw(null)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return RepairResult.RepairFailed
        }
        if (!cleared) {
            val stillAvailable = try {
                isServiceAvailable()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                true
            }
            return if (!stillAvailable) RepairResult.ServiceUnavailable else RepairResult.RepairFailed
        }
        val after: LoadResult = try {
            loadResult()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return RepairResult.RepairFailed
        }
        return if (after is LoadResult.Known && after.packages.isEmpty()) {
            // A3-1: 刪除已發生（post-read Known(empty)）；唯備份失敗時不得報
            // 「已備份」語氣 —— 回 RepairedNoBackup 由呼叫端誠實揭露。
            if (backupOutcome == BackupOutcome.Failed) RepairResult.RepairedNoBackup else RepairResult.Repaired
        } else {
            RepairResult.RepairFailed
        }
    }

    // Best-effort 備份鉤子（預設 no-op＝Skipped；remote 覆寫經 prefs.all 備份並
    // 讀回驗證）。鉤子拋出非 CE 例外視為 Failed（見 repairCorrupt）；CE 透傳。
    private var backupCorruptBestEffort: (Long) -> BackupOutcome = { BackupOutcome.Skipped }

    internal fun setBackupHook(hook: (Long) -> BackupOutcome) {
        backupCorruptBestEffort = hook
    }
}

// SL5 (backupFailureCount surfacing): there is NO in-app diagnostics or
// benchmark export surface for the store counters (verified — poisonEvictCount/
// identityMismatchCount are only read by tests). Until one exists, surface
// repair-backup failures with a throttled stderr line: at most ONE line per
// 24h per process, rate-limited by the in-memory AtomicLong timestamp below
// (process lifetime bounds it; nothing persisted, no package names). Called
// on EVERY recordRepairBackupFailure() and on every repairCorrupt Failed
// outcome — the timestamp check is the rate limiter, NOT the call site;
// backupFailureCount itself is incremented unconditionally at the single
// count point (repairCorrupt). tombstoneEvictions should join this same
// surface once it exists.
internal val backupFailureFirstLogAtMs = AtomicLong(0L)

internal fun maybeLogFirstBackupFailure(nowMs: Long = System.currentTimeMillis()) {
    try {
        val last = backupFailureFirstLogAtMs.get()
        if (last != 0L && nowMs - last < 86_400_000L) return
        if (!backupFailureFirstLogAtMs.compareAndSet(last, nowMs)) return
        logStore("repair backup failure observed; deleted draft evidence not preserved")
    } catch (_: Throwable) {
    }
}

// A3-1 (S3): repair backup 失敗記錄（log 一行 + return Failed），供
// remoteHookPolicyStore 備份鉤子與 repairCorrupt 的 hook-threw 降級共用。
// 絕不宣稱證據已保留。計數點在 repairCorrupt（單一 bookkeeping），
// 涵蓋內建鉤子與回報 Failed 的自訂鉤子；此處無條件呼叫一次 SL5 24h
// 節流（時間戳是限速器；每個 Failed 都踩一次，24h 內至多一行 stderr）。
internal fun recordRepairBackupFailure(whereDesc: String): BackupOutcome {
    try {
        logStore("repair backup $whereDesc; evidence NOT preserved")
    } catch (_: Throwable) {
    }
    try {
        maybeLogFirstBackupFailure()
    } catch (_: Throwable) {
    }
    return BackupOutcome.Failed
}

// 生產綁定:LSPosed remote preferences (由 GalaxyApp 提供 XposedService)。
// provider 在每次操作時解析當今 service;service 缺席 (未啟用 LSPosed/尚未
// binder) 時 load 回空、save/clear 回 false,統一 fail-closed。
// 樂觀快取 (optimistic-cache) 風險與 Stage L2 單原子圍欄 (見上):
// RemotePreferences.Editor.commit() 先更新行程內 mMap (doUpdate) 再走 binder
// doCommit;doCommit 可因 RemoteException 回 false,此時 daemon 未落盤但同行程
// mMap 已被污染——同一 prefs 實例的後續 getStringSet 會讀到未確認的樂觀值，
// 若直接回 Known 即把「失敗的 save/clear」誤報為已確認。
// 圍欄為全域單原子 (無 per-store 本地旗,消除本地/全域發佈間隙 P2 #4)。
// 成功清除僅 token 相等才刪 (防 lost-poison 蓋掉併發新毒);讀者 seqlock 丟棄
// 任何 gen 變化期間的讀 (含 mid-getStringSet 突變與 clear 反向間隙,皆 fail-closed)。
// 有意用 commit() 而非 apply():需要同步落盤語意 (寫入/清除後立即一致);
// 集合僅數十包名,且 DualViewModel 經 onIo (Dispatchers.IO) 呼叫,不阻塞主執行緒。
//
// provider() 身分快取要求 (identity-caching requirement):毒圍欄與損壞證據皆以
// SharedPreferences 實例身分為鍵 (WeakPrefKey = identity hash + ===)。provider()
// 必須對同一 group 永遠回傳同一實例 —— 生產經 GalaxyApp.remotePreferences 直通
// libxposed XposedService.getRemotePreferences,而該 API 為 computeIfAbsent 永久
// 快取,同一行程內同一 group 保證同一實例,故身分鍵有效。若 libxposed 未來改為每次
// 回傳新的 wrapper 實例,身分鍵將永遠 miss (毒圍欄漏毒、證據錯位),此時必須改以
// group 字串為鍵,而非實例身分。
@SuppressLint("ApplySharedPref")
fun remoteHookPolicyStore(
    provider: () -> SharedPreferences?,
): HookPolicyStore {
    val storeIdentityRef = AtomicReference<SharedPreferences?>(null)
    // E07: the saveRaw lambda below is constructed before the store instance
    // exists, so it reaches this one-shot signal through this holder. Wired in
    // the .also block immediately below; production callers can only invoke
    // saveRaw after the factory has returned the fully wired store.
    val invalidRepairTarget = AtomicReference<HookPolicyStore?>(null)
    fun resolvePrefs(): SharedPreferences? = try {
        provider()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        null
    }
    // PR #96 Phase 2 (P1-2): the detailed runtime writer tracks commitEntered
    // (true only once editor.commit() is invoked; a pre-editor epoch-read
    // throw or absent prefs is false). The legacy Boolean seam below derives
    // from this same implementation, so both paths share one epoch contract.
    val saveRuntimeDetailed: (Boolean, Boolean) -> BbcRuntimeDetailedResult =
        { enabled, pending ->
            val prefs = resolvePrefs()
            if (prefs == null) {
                BbcRuntimeDetailedResult(BbcWriteOutcome.Unknown, commitEntered = false)
            } else {
                var entered = false
                try {
                    synchronized(versionCommitLock) {
                        // PR3 epoch (U1/U5): ONLY a user OFF (enabled == false)
                        // revokes, in this SAME editor/commit/lock: current
                        // advances (negative -> 0, else saturated +1) and granted
                        // is ALWAYS pinned to next-1 (see below), so no stale or
                        // inconsistent pair can resurface as matching. enabled=true
                        // (consumer enable / resync) never touches either epoch
                        // key, and revocation deliberately does NOT clear optIn.
                        // The epoch read happens BEFORE any put, inside the lock:
                        // a throwing/wrong-typed getLong aborts the whole commit
                        // (catch below -> Unknown, nothing durable), never a
                        // half-written runtime+pending pair without the epoch.
                        val revokeCurrentEpoch: Long? = if (enabled) {
                            null
                        } else if (!prefs.contains(PolicySource.POLICY_KEY_BBC_CONSENT_EPOCH)) {
                            0L
                        } else {
                            prefs.getLong(PolicySource.POLICY_KEY_BBC_CONSENT_EPOCH, 0L)
                        }
                        val editor = prefs.edit()
                            .putBoolean(PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED, enabled)
                            .putBoolean(BBC_ENABLE_PENDING_PREF_KEY, pending)
                        if (revokeCurrentEpoch != null) {
                            // Never wraps; a negative current resets to 0.
                            // granted=next-1 ALWAYS: -1 masks the snapshot
                            // fail-closed (a later grant heals to 0/0), and for
                            // next>=1 granted != current by construction —
                            // including at MAX saturation (MAX / MAX-1).
                            val nextEpoch = when {
                                revokeCurrentEpoch < 0L -> 0L
                                revokeCurrentEpoch >= Long.MAX_VALUE -> Long.MAX_VALUE
                                else -> revokeCurrentEpoch + 1L
                            }
                            editor.putLong(
                                PolicySource.POLICY_KEY_BBC_CONSENT_EPOCH,
                                nextEpoch,
                            )
                            editor.putLong(
                                PolicySource.POLICY_KEY_BBC_CONSENT_GRANTED_EPOCH,
                                nextEpoch - 1L,
                            )
                        }
                        entered = true
                        val ok = editor.commit()
                        BbcRuntimeDetailedResult(
                            if (ok) {
                                BbcWriteOutcome.Confirmed(enabled)
                            } else {
                                BbcWriteOutcome.Unknown
                            },
                            commitEntered = entered,
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    BbcRuntimeDetailedResult(
                        BbcWriteOutcome.Unknown, commitEntered = entered,
                    )
                }
            }
        }
    return HookPolicyStore(
        loadRaw = {
            // resolve 在圍欄外:provider 缺席未觸 prefs 即無污染可能。
            // Phase 4:provider 拋 Throwable (含 Error) 皆視為缺席 -> null
            // (Unavailable,不設毒);CancellationException 透傳。
            val prefs = resolvePrefs()
            // null = service/IPC unavailable (LoadResult.Unavailable);非 null 即
            // 已連上 service,鍵缺席為確認空 (Known 空),由外層 sanitize 區分。
            if (prefs == null) {
                null
            } else {
                // Phase2 #2: 身份穩定自檢 — wrapper-churn 當次 fail-closed。
                try {
                    if (!checkPrefsIdentityStable(prefs, storeIdentityRef)) return@HookPolicyStore null
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    return@HookPolicyStore null // Fail closed!
                }
                // Phase2 #8: 讀路徑亦 purge stale（同 gen 不 bump）。
                try {
                    tryPurgeStalePoisonNoBump()
                } catch (_: Throwable) {
                }
                val before = remotePoison.get()
                if (before.overflow || isPoisoned(before, prefs)) {
                    // 已毒/溢出短路 Unavailable,不讀毒 mMap,不觸碰 prefs (零 getStringSet)。
                    // Stage N1 P1: value fail-closed，但 Corrupt evidence 保留供修復路徑。
                    // A3-8: overflow 閂＝永久 fail-closed；每行程 log 一次供診斷。
                    if (before.overflow) {
                        try {
                            logPoisonOverflowOnce("load")
                        } catch (_: Throwable) {
                        }
                    }
                    null
                } else {
                    try {
                        val v = prefs.getStringSet(PolicySource.POLICY_KEY_EXTRA_PACKAGES, emptySet())
                            ?: emptySet()
                        // 快照拷貝後再驗證:併發 pre/ensure/clear 任一 bump 即丟棄,
                        // 含 mid-getStringSet 突變 (拷貝期 CME 即 catch 轉 Unavailable)。
                        val snap = v.toSet()
                        val after = remotePoison.get()
                        if (after.gen != before.gen || after.overflow || isPoisoned(after, prefs)) {
                            null
                        } else {
                            // Verified Known:後端已證可信，洗白 Corrupt evidence。
                            // (Stage N1 P1: evidence cleared only on verified Known.)
                            try {
                                clearCorruptEvidence(prefs)
                            } catch (_: Throwable) {
                            }
                            snap
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (cce: ClassCastException) {
                        // Stage L4: CCE 型別損壞即 Corrupt（非 Unavailable），加毒
                        // relatch 後重拋，由外層 loadResult 映射為 Corrupt；永不
                        // 吞為 Unavailable（仍為 Unknown，清除 fail-closed、
                        // 需先權威重整），永不自清。
                        // Stage N1 P1: 同時記錄 trusted corruption evidence (first-wins)，
                        // 供修復路徑在毒短路下仍能辨識 Corrupt vs transient。
                        try {
                            ensurePoisoned(prefs)
                        } catch (_: Exception) {
                        }
                        try {
                            recordCorruptEvidence(prefs, cce)
                        } catch (_: Exception) {
                        }
                        throw cce
                    } catch (_: Throwable) {
                        // 暫時 IPC 失敗即加毒 relatch 後 Unavailable,
                        // 永不拋出觸自清 (J3 已無自清,此處統一吞為 Unavailable 並沾毒,
                        // 保證同實例短路、跨實例共毒 fail-closed)。
                        // Stage N1 P1: transient 不記錄/不清除 Corrupt evidence
                        // (保留先前 CCE 診斷；若本無 evidence 則仍無)。
                        try {
                            ensurePoisoned(prefs)
                        } catch (_: Exception) {
                        }
                        null
                    }
                }
            }
        },
        saveRaw = { raw ->
            // provider 解析失敗 = 未觸及任何 prefs 實例 → 無 mMap 污染可能，
            // 不設毒、僅回 false (暫時性缺席經 load-only 恢復)。
            // Phase 4:含 Error 皆 fail-closed;取消透傳。
            val prefs: SharedPreferences? = resolvePrefs()
            if (prefs == null) {
                false
            } else {
                // 寫是重同步機會：僅更新身份（不 fail-closed），使合法新實例
                // 的後續讀可穩定恢復。
                try {
                    notePrefsIdentity(prefs, storeIdentityRef)
                } catch (_: Throwable) {
                }
                // D02: poison is published ONLY at the commit point (see below).
                // A no-commit abort (probe Unavailable / putLong failure) skips
                // the CAS entirely: no poison latched, nothing to undo, and the
                // prefs instance stays recoverable in the same process.
                var poisonToken: Long? = null
                // E07: true only when this write's probe classified an Invalid
                // version key; combined with ok==true below it is the sole
                // condition for raising the app-local hook-restart signal.
                var repairedInvalidVersion = false
                try {
                    // NEW-2 (P2): serialize the whole version
                    // read->increment->putLong->commit under ONE process-wide
                    // lock so two concurrent save() calls can never read the
                    // same current version and commit duplicates (a duplicate
                    // later presented as Cleared would be rejected by the hook's
                    // monotonic gate). The lock includes the commit so packages
                    // + version stay in the same atomic commit. The poison CAS is
                    // intentionally performed INSIDE this lock, immediately before
                    // commit(), to keep the commit-vs-publish fence unchanged; this
                    // is deadlock-free because the poison primitives take no lock
                    // (only an AtomicReference CAS, no re-entry into this lock).
                    val ok: Boolean = synchronized(versionCommitLock) {
                        // P0 (PR #90): decide the durable install classification
                        // at the VERY START of the write, BEFORE touching any
                        // packages/version bytes. The resulting key/value (and,
                        // for a genuine upgrade, the migration marker) go into
                        // the SAME atomic editor/commit as the draft below —
                        // no window where a fresh draft exists unclassified.
                        // A pending intent from a FAILED commit (whose optimistic
                        // local mMap now reads "known") is re-added here so the
                        // retry cannot drop classification/marker. The permanent
                        // overflow latch maps to FailClosed and aborts the whole
                        // write; CE propagates (save()/clear() promise it).
                        val classificationPlan = planBbcInstallClassificationForWrite(prefs)
                        if (classificationPlan is BbcClassificationPlan.FailClosed) {
                            return@synchronized false
                        }
                        // Phase A P0 policy_version 同步寫入（與包集合同一 commit
                        // 原子落盤）：每次 save/clear 單調 +1。舊草稿遷移：版本鍵
                        // 缺席視為 0（下次寫入即 1）；非空舊草稿無版本仍被 hook
                        // 視為 Good（向後相容），空+無版本永不視為故意清除。
                        // 版本鍵型別錯亂（CCE）視為 0 並以 putLong 覆寫修復。
                        //
                        // N04/N07 fail-closed version proof: probe via the shared
                        // hook/app vocabulary (BbcVersionProbe.probeVersion). An
                        // Unavailable result — `contains` threw, or `getLong`
                        // failed for a non-CCE reason — means the probe itself
                        // failed: ABORT THE WHOLE WRITE (no editor, no commit,
                        // old store byte-identical). Absent/Invalid (CCE or
                        // value < 1) still map to curVer=0 so the legacy
                        // migration and the CCE-corrupt->v1 repair are preserved.
                        //
                        // D07 (PR#74 r3) KNOWN LIMITATION (cross-reference:
                        // hook BbcStickyPolicyTest
                        // .versionTypeCorruptRepairV1NeedsHookRestartDocumentedBbc):
                        // repairing Invalid -> v1 is NOT guaranteed to take
                        // effect in an already-running hook whose
                        // lastBbcSeenVersion > 1 — the v1 Good is a decreasing
                        // version and the hook's monotonic high-water rejects
                        // it, keeping its previous sticky snapshot. A
                        // successful App save does NOT prove BBC applied in
                        // that process; a HOOK RESTART is required for reliable
                        // application. This is a documented limitation, not a
                        // pass. Behavior below is intentionally unchanged.
                        //
                        // E03: probeVersion is a SHARED, never-throw contract — it
                        // classifies every non-CCE Throwable (including a
                        // CancellationException) as Unavailable. The hook reader
                        // depends on that. The app writer must NOT let a CE be
                        // swallowed into `probe = Unavailable -> return false`,
                        // because save()/clear() promise to rethrow CE. So the
                        // adapter below captures any CE in a slot, rethrows it
                        // (probe still returns Unavailable), then we rethrow the
                        // captured CE immediately after the probe returns — before
                        // the Unavailable branch. It exits this synchronized block
                        // with poisonToken == null (poison is published only at
                        // commit, per D02), reaching the outer CE catch: ZERO
                        // commit, NO poison, NO state mutation, CE propagated.
                        val probeCancellation = AtomicReference<CancellationException?>()
                        val probe = probeVersion(object : VersionPrefsView {
                            override fun containsVersion(): Boolean =
                                try {
                                    prefs.contains(PolicySource.POLICY_KEY_EXTRA_VERSION)
                                } catch (ce: CancellationException) {
                                    probeCancellation.set(ce)
                                    throw ce
                                }
                            override fun readVersion(defValue: Long): Long =
                                try {
                                    prefs.getLong(PolicySource.POLICY_KEY_EXTRA_VERSION, defValue)
                                } catch (ce: CancellationException) {
                                    probeCancellation.set(ce)
                                    throw ce
                                }
                        })
                        probeCancellation.get()?.let { throw it }
                        if (probe is VersionProbeResult.Unavailable) {
                            return@synchronized false
                        }
                        repairedInvalidVersion = probe is VersionProbeResult.Invalid
                        val curVer: Long = when (probe) {
                            is VersionProbeResult.Present -> probe.value
                            VersionProbeResult.Absent, VersionProbeResult.Invalid -> 0L
                            VersionProbeResult.Unavailable -> 0L // unreachable: aborted above
                        }
                        val newVer: Long = if (curVer >= Long.MAX_VALUE - 1L) 1L else curVer + 1L
                        // N04/N07: 版本寫入改為 fail-closed（不再是 best-effort）。
                        // putLong 若因非取消原因失敗，整筆寫入中止、不 commit，
                        // 避免包集合落盤但版本缺席被 hook 讀成 Unknown。取消仍透傳。
                        val ed = try {
                            if (raw == null) {
                                prefs.edit().remove(PolicySource.POLICY_KEY_EXTRA_PACKAGES)
                            } else {
                                prefs.edit().putStringSet(PolicySource.POLICY_KEY_EXTRA_PACKAGES, raw.toSet())
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Throwable) {
                            throw e
                        }
                        // P0: same transaction as packages/version. Only the
                        // classification key (+ marker for a real upgrade) is
                        // added — never remove/putStringSet/putLong the old
                        // draft from this classification write. A pending intent
                        // is expressed as a Write plan, so it is re-added even
                        // when classificationValue() reads a polluted local value.
                        if (classificationPlan is BbcClassificationPlan.Write) {
                            applyBbcClassificationPlan(ed, classificationPlan)
                        } // NoWrite: key already durably present, leave unchanged
                        try {
                            ed.putLong(PolicySource.POLICY_KEY_EXTRA_VERSION, newVer)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            // putLong 失敗（含測試 stub 的 UnsupportedOperationException）：
                            // 整筆中止、不 commit、不留部分狀態。取消仍透傳。
                            return@synchronized false
                        }
                        // D02: publish poison here, immediately before commit(), so
                        // the optimistic mMap update inside commit() is always
                        // fenced by a visible gen bump. No commit => no poison.
                        poisonToken = prePoison(prefs)
                        val committed = try {
                            ed.commit()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Throwable) {
                            throw e
                        }
                        if (committed) {
                            // Confirmed daemon persistence: the retry intent (if
                            // any) is satisfied and must not be re-added to
                            // future drafts. Inside versionCommitLock, matching
                            // the documented single-writer invariant with the
                            // planner that installed the pending intent.
                            clearPendingBbcClassification()
                        }
                        committed
                    }
                    if (ok) {
                        poisonToken?.let { token ->
                            val cleared = clearPoison(prefs, token)
                            if (cleared) {
                                // Stage N1 P1:成功重同步即洗白 evidence (verified resync)。
                                // Token 失配 (併發新毒) 則保留，不蓋掉併發診斷。
                                try {
                                    clearCorruptEvidence(prefs)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    } else if (poisonToken != null) {
                        // A real commit was attempted (it returned false): the
                        // optimistic mMap may be dirty, so keep the poison fence.
                        // A no-commit abort leaves poisonToken == null: nothing
                        // was published, so there is nothing to fence.
                        try {
                            ensurePoisoned(prefs)
                        } catch (_: Exception) {
                        }
                    }
                    // E07: only a commit that ACTUALLY succeeded and repaired an
                    // Invalid version key raises the signal. A false/aborted/
                    // throwing commit (or a normal Present/Absent monotonic
                    // write) never does. The hook may still reject v1 as a
                    // replay; see the field KDoc (no claim about hook state).
                    if (ok && repairedInvalidVersion) {
                        try {
                            invalidRepairTarget.get()?.noteInvalidVersionRepaired()
                        } catch (_: Throwable) {
                        }
                    }
                    ok
                } catch (ce: CancellationException) {
                    // D02: only re-latch if a commit was actually attempted.
                    if (poisonToken != null) {
                        try {
                            ensurePoisoned(prefs)
                        } catch (_: Exception) {
                        }
                    }
                    throw ce
                } catch (e: Throwable) {
                    // 已拿到實例後的 edit/commit 拋出 (如 binder RemoteException
                    // 或 Error):樂觀更新可能已污染 mMap，加毒後重拋由
                    // HookPolicyStore.save/clear 統一轉 false (取消除外)。
                    // D02: only re-latch if a commit was actually attempted.
                    if (poisonToken != null) {
                        try {
                            ensurePoisoned(prefs)
                        } catch (_: Exception) {
                        }
                    }
                    throw e
                }
            }
        },
        isServiceAvailable = {
            try {
                provider() != null
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                false
            }
        },
        repairProbe = {
            // Stage N1 P1 authoritative repair probe:繞過毒短路，直探後端型別。
            // - CCE → Corrupt (trusted，不回 Unavailable；record+relatch)。
            // - 成功但毒 (before/after 任一毒或 gen 變) → Unavailable (絕不重信毒 mMap)。
            // - 成功且無毒 → Known (verified，洗白 evidence)。
            // - 其他 Throwable → Unavailable (+relatch，保留既有 evidence)。
            // - null provider → Unavailable。CE 透傳。
            // Phase2 #2: 身份不穩定當次亦 Unavailable（wrapper-churn 不信）。
            // Phase2 #6: 空快照 + gen 推進但無毒時，以 prefs.all 二次確認
            // （成功 clear 的反向間隙不應誤判污染；二次仍空且無毒才 Known）。
            val prefs = try {
                provider()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (prefs == null) {
                LoadResult.Unavailable
            } else {
                val identityOk = try {
                    checkPrefsIdentityStable(prefs, storeIdentityRef)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    false // Fail closed!
                }
                if (!identityOk) {
                    LoadResult.Unavailable
                } else {
                    val before = try {
                        remotePoison.get()
                    } catch (_: Throwable) {
                        return@HookPolicyStore LoadResult.Unavailable
                    }
                    try {
                        val v = prefs.getStringSet(PolicySource.POLICY_KEY_EXTRA_PACKAGES, emptySet())
                            ?: emptySet()
                        val snap = v.toSet()
                        val after = try {
                            remotePoison.get()
                        } catch (_: Throwable) {
                            return@HookPolicyStore LoadResult.Unavailable
                        }
                        val poisonedNow = try {
                            before.overflow || after.overflow ||
                                isPoisoned(before, prefs) || isPoisoned(after, prefs)
                        } catch (_: Throwable) {
                            true
                        }
                        if (before.overflow || after.overflow) {
                            try {
                                logPoisonOverflowOnce("repairProbe")
                            } catch (_: Throwable) {
                            }
                        }
                        if (after.gen != before.gen || after.overflow || poisonedNow) {
                            // Phase2 #6: 空快照 + 無毒（含無溢出）+ 僅 gen 推進 → 可能是成功
                            // clear 的反向間隙（pre→commit→clear 兩次 bump），以
                            // prefs.all 二次確認；二次仍空且當下無毒才信為 Known，
                            // 否則維持 Unavailable（fail-closed）。
                            val genOnlyNoPoison = try {
                                !poisonedNow && !after.overflow && snap.isEmpty()
                            } catch (_: Throwable) {
                                false
                            }
                            if (genOnlyNoPoison) {
                                // String 型錯亂（cur 非 Set 非 null）不得確認為空；
                                // 僅 null（鍵缺席）或空 Set 才確認。
                                val confirmedEmpty: Boolean = try {
                                    val all = prefs.all
                                    val cur = all[PolicySource.POLICY_KEY_EXTRA_PACKAGES]
                                    when {
                                        cur == null -> true
                                        cur is Set<*> -> cur.isEmpty()
                                        else -> false
                                    }
                                } catch (_: Throwable) {
                                    false
                                }
                                // prefs.all 與 stillClean 間的併發 prePoison 只 bump
                                // gen（成功 clear 反向間隙外的真污染）亦須 Unknown。
                                val stillClean: Boolean = try {
                                    val now = remotePoison.get()
                                    !now.overflow && now.gen == after.gen && !isPoisoned(now, prefs)
                                } catch (_: Throwable) {
                                    false
                                }
                                if (confirmedEmpty && stillClean) {
                                    try {
                                        clearCorruptEvidence(prefs)
                                    } catch (_: Throwable) {
                                    }
                                    LoadResult.Known(sanitizeHookPolicy(snap))
                                } else {
                                    LoadResult.Unavailable
                                }
                            } else {
                                LoadResult.Unavailable
                            }
                        } else {
                            try {
                                clearCorruptEvidence(prefs)
                            } catch (_: Throwable) {
                            }
                            LoadResult.Known(sanitizeHookPolicy(snap))
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (cce: ClassCastException) {
                        try {
                            ensurePoisoned(prefs)
                        } catch (_: Exception) {
                        }
                        try {
                            recordCorruptEvidence(prefs, cce)
                        } catch (_: Exception) {
                        }
                        LoadResult.Corrupt
                    } catch (_: Throwable) {
                        try {
                            ensurePoisoned(prefs)
                        } catch (_: Exception) {
                        }
                        LoadResult.Unavailable
                    }
                }
            }
        },
        // PR #74 G1: BBC opt-out lives in the SAME dual_policy group but is a
        // standalone boolean key — it never enters the packages/version atomic
        // commit nor the poison/seqlock fence (those protect the draft snapshot
        // only). service absent => read default true. CE propagates.
        //
        // DOC-F08: the write side is saveBbcRuntimeAndPendingRaw below (one
        // atomic commit for the runtime value + enable-pending marker); the
        // legacy setBbcInjectionEnabledDetailed() delegates there too.
        loadBbcEnabledRaw = {
            val prefs = resolvePrefs()
            if (prefs == null) {
                null
            } else {
                try {
                    prefs.getBoolean(PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED, true)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
        },
        // PR5 Phase B2 (#80): pre-activation consent. Same dual_policy group,
        // SAME process-wide commit lock as the BBC opt-out (defense in depth
        // against a whole-map commit dropping a concurrent policy draft).
        // Absent/failed read => null => NOT opted in (fail-closed). Only this
        // single key is written: packages/version and the hook-side legacy
        // migration marker are never touched here. CE propagates; other
        // throwables => null / false => fail-closed / Unknown.
        loadBbcPreactivationOptinRaw = {
            val prefs = resolvePrefs()
            if (prefs == null) {
                null
            } else {
                try {
                    prefs.getBoolean(PolicySource.POLICY_KEY_BBC_PREACTIVATION_OPTIN, false)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
        },
        saveBbcPreactivationOptinRaw = { enabled ->
            val prefs = resolvePrefs()
            if (prefs == null) {
                false
            } else {
                try {
                    synchronized(versionCommitLock) {
                        prefs.edit()
                            .putBoolean(PolicySource.POLICY_KEY_BBC_PREACTIVATION_OPTIN, enabled)
                            .commit()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    false
                }
            }
        },
        // Phase 2: ONE atomic edit persists optin=true AND the app-only marker.
        // The Hook gate ignores the marker; it exists solely so a cold-start
        // resync can tell "consent granted but effect not yet enabled" from a
        // durable user OFF (which clears it in the runtime commit below).
        saveBbcConsentGrantRaw = {
            val prefs = resolvePrefs()
            if (prefs == null) {
                false
            } else {
                try {
                    synchronized(versionCommitLock) {
                        // PR3 epoch (U1 double key): certify BOTH epoch keys
                        // (current=current, granted=current) in the SAME
                        // editor/commit/lock as optin+pending. The current
                        // read (contains-guarded; absent = 0) is inside this
                        // critical section so a concurrent revoke cannot race a
                        // stale snapshot into granted. A negative current, or a
                        // throwing/wrong-typed getLong, aborts BEFORE any editor
                        // is built (Unknown/false, zero writes).
                        val currentEpoch =
                            if (!prefs.contains(PolicySource.POLICY_KEY_BBC_CONSENT_EPOCH)) {
                                0L
                            } else {
                                prefs.getLong(PolicySource.POLICY_KEY_BBC_CONSENT_EPOCH, 0L)
                            }
                        if (currentEpoch < 0L) {
                            false
                        } else {
                            prefs.edit()
                                .putBoolean(PolicySource.POLICY_KEY_BBC_PREACTIVATION_OPTIN, true)
                                .putBoolean(BBC_ENABLE_PENDING_PREF_KEY, true)
                                .putLong(
                                    PolicySource.POLICY_KEY_BBC_CONSENT_EPOCH,
                                    currentEpoch,
                                )
                                .putLong(
                                    PolicySource.POLICY_KEY_BBC_CONSENT_GRANTED_EPOCH,
                                    currentEpoch,
                                )
                                .commit()
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    false
                }
            }
        },
        // Phase 2: every runtime write atomically clears the marker. Used for
        // the consumer-owned enable AND for the user's OFF toggle. The
        // implementation lives in saveRuntimeDetailed above (P1-2); the
        // legacy Boolean seam derives its Confirmed-ness from the same body.
        saveBbcRuntimeAndPendingRaw = { enabled, pending ->
            saveRuntimeDetailed(enabled, pending).outcome is BbcWriteOutcome.Confirmed
        },
        readBbcPreactivationOptinAuthoritativeRaw = {
            val prefs = resolvePrefs()
            if (prefs == null) {
                null
            } else {
                try {
                    if (!prefs.contains(PolicySource.POLICY_KEY_BBC_PREACTIVATION_OPTIN)) {
                        false // definite ABSENT => definitively not granted
                    } else {
                        prefs.getBoolean(PolicySource.POLICY_KEY_BBC_PREACTIVATION_OPTIN, false)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
        },
        // Final fixer: the one-time migration marker, read with contains() from
        // the CURRENT service instance. The App writes it in the SAME commit as
        // PRE_UPGRADE_EXISTING; a failed commit can pollute the local mMap with
        // both keys, so the holder fences this read by generation as well.
        readBbcLegacyMigratedAuthoritativeRaw = {
            val prefs = resolvePrefs()
            if (prefs == null) {
                null
            } else {
                try {
                    if (!prefs.contains(PolicySource.POLICY_KEY_BBC_LEGACY_MIGRATED)) {
                        false // definite ABSENT => never migrated
                    } else {
                        prefs.getBoolean(PolicySource.POLICY_KEY_BBC_LEGACY_MIGRATED, false)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
        },
        // PR #90 review P2: ONE immutable copy of the CURRENT service
        // instance's prefs (mirrors the Hook's BbcCoherentPrefsSnapshot:
        // getAll() exactly once + copy). Every key is read from that SAME copy,
        // so no live/torn binder view can mix generations and no ~16 paired
        // contains()/typed-get trips are needed. The Hook's failure detectors
        // are mirrored exactly: a corrupt version key (wrong type / CCE /
        // value < 1) and a wrong-typed package set mask the WHOLE snapshot.
        // An ABSENT key stays a definite ABSENT/null, never default-true.
        readBbcConsentDurableRaw = {
            val prefs = resolvePrefs()
            if (prefs == null) {
                BbcConsentDurableSnapshot.failClosed()
            } else {
                val copy: Map<String, Any?>? = try {
                    LinkedHashMap<String, Any?>(prefs.all)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                if (copy == null) {
                    BbcConsentDurableSnapshot.failClosed()
                } else {
                    var failed = false
                    // Set only by longKey below: copy obtained, epoch corrupt.
                    var epochCorrupt = false

                    fun booleanKey(key: String): Boolean? {
                        if (!copy.containsKey(key)) return null // definite ABSENT
                        val value = copy[key]
                        if (value !is Boolean) {
                            failed = true // present but wrong type => fail closed
                            return null
                        }
                        return value
                    }

                    fun stringKey(key: String): String? {
                        if (!copy.containsKey(key)) return null
                        val value = copy[key]
                        if (value !is String) {
                            failed = true
                            return null
                        }
                        return value
                    }

                    // PR3 epoch keys: mirror booleanKey/stringKey, except absent
                    // normalizes to 0L (pre-rollout installs keep 0 == 0 match).
                    // Unlike enablePending below — whose wrong type only
                    // downgrades resync and must NOT mask opt-in/classification —
                    // an epoch wrong type / present-null / negative value MUST
                    // mask the WHOLE snapshot (failClosed), because the epochs
                    // are direct authorization inputs to resolve().
                    fun longKey(key: String): Long {
                        if (!copy.containsKey(key)) return 0L // definite ABSENT => 0
                        val value = copy[key]
                        if (value !is Long || value < 0L) {
                            failed = true // present corrupt epoch => fail closed
                            epochCorrupt = true // definite corruption (copy WAS obtained)
                            return 0L
                        }
                        return value
                    }

                    // Version seqlock over the SAME copy, using the same
                    // before/after probe CONTRACT as the Hook. The code is
                    // deliberately mirrored, not shared (DOC-F11): the Hook's
                    // probe types are internal to :hook (and :hook must not
                    // depend on :core, D1), while this copy must speak the
                    // App's poison/evidence snapshot. Extracting a cross-module
                    // helper would widen the Hook's public API for a P3
                    // duplication; the parity test pins the contract instead.
                    // A corrupt / unreadable version fails the
                    // whole snapshot, exactly like hook/BbcPreactivationPrefs.
                    fun probeVersionFromCopy(): VersionProbeResult = try {
                        probeVersion(object : VersionPrefsView {
                            override fun containsVersion(): Boolean =
                                copy.containsKey(PolicySource.POLICY_KEY_EXTRA_VERSION)

                            override fun readVersion(defValue: Long): Long {
                                val value = copy[PolicySource.POLICY_KEY_EXTRA_VERSION]
                                    ?: return defValue
                                if (value !is Long) {
                                    throw ClassCastException("$value is not a Long")
                                }
                                return value
                            }
                        })
                    } catch (_: Throwable) {
                        VersionProbeResult.Unavailable
                    }
                    val versionBefore = probeVersionFromCopy()

                    val optIn = booleanKey(PolicySource.POLICY_KEY_BBC_PREACTIVATION_OPTIN)
                    val migrated = booleanKey(PolicySource.POLICY_KEY_BBC_LEGACY_MIGRATED)
                    val consentEpoch = longKey(PolicySource.POLICY_KEY_BBC_CONSENT_EPOCH)
                    val grantedConsentEpoch =
                        longKey(PolicySource.POLICY_KEY_BBC_CONSENT_GRANTED_EPOCH)
                    val classification = stringKey(PolicySource.POLICY_KEY_INSTALL_CLASSIFICATION)
                        .also {
                            if (it != null && it !in PolicySource.INSTALL_CLASSIFICATION_VALUES) {
                                failed = true
                            }
                        }
                    // Authoritative runtime seed. ABSENT is a definite four-state
                    // answer ("no explicit opt-out"), NOT a fabricated default-true;
                    // wrong type masks the snapshot and reports UNAVAILABLE.
                    fun runtimeKey(): BbcRuntimePrefValue {
                        val key = PolicySource.POLICY_KEY_BBC_INJECTION_ENABLED
                        if (!copy.containsKey(key)) return BbcRuntimePrefValue.ABSENT
                        val value = copy[key]
                        if (value !is Boolean) {
                            failed = true
                            return BbcRuntimePrefValue.UNAVAILABLE
                        }
                        return if (value) BbcRuntimePrefValue.TRUE else BbcRuntimePrefValue.FALSE
                    }
                    val runtime = runtimeKey()
                    // APP-ONLY marker, from the SAME copy. It is NOT authorization
                    // evidence: a wrong-typed value only disables the resync
                    // enable, it must not mask the durable opt-in/classification.
                    val enablePending = copy[BBC_ENABLE_PENDING_PREF_KEY] as? Boolean

                    // Failure detector ONLY (never legacy evidence): a hostile
                    // package-set value must mask the whole snapshot, matching
                    // the Hook reader's packagesReadable check.
                    val packagesKey = PolicySource.POLICY_KEY_EXTRA_PACKAGES
                    if (copy.containsKey(packagesKey) && copy[packagesKey] !is Set<*>) {
                        failed = true
                    }

                    val versionAfter = probeVersionFromCopy()
                    if (versionBefore is VersionProbeResult.Invalid ||
                        versionBefore is VersionProbeResult.Unavailable ||
                        versionAfter is VersionProbeResult.Invalid ||
                        versionAfter is VersionProbeResult.Unavailable ||
                        versionBefore != versionAfter
                    ) {
                        failed = true
                    }

                    if (failed) {
                        // Epoch corruption in an obtained copy is definite
                        // evidence; every other failure here (and the
                        // copy-obtain failures above) stays transient.
                        BbcConsentDurableSnapshot.failClosed().let {
                            if (epochCorrupt) it.copy(definiteCorruption = true) else it
                        }
                    } else {
                        BbcConsentDurableSnapshot(
                            optIn = when (optIn) {
                                null -> BbcOptInValue.ABSENT
                                true -> BbcOptInValue.TRUE
                                false -> BbcOptInValue.FALSE
                            },
                            classification = classification,
                            migrated = migrated,
                            legacyRuntimeEnabled = when (runtime) {
                                BbcRuntimePrefValue.TRUE -> true
                                BbcRuntimePrefValue.FALSE -> false
                                else -> null
                            },
                            coherent = true,
                            enablePending = enablePending,
                            runtime = runtime,
                            consentEpoch = consentEpoch,
                            grantedConsentEpoch = grantedConsentEpoch,
                        )
                    }
                }
            }
        },
    ).also { store ->
        // E07: wire the one-shot repair signal back to the saveRaw lambda above.
        invalidRepairTarget.set(store)
        // P1-2: install the commitEntered-tracking runtime writer.
        store.setBbcRuntimeDetailedRawOverride(saveRuntimeDetailed)
        // Stage N1 P1: evidence probe for hasCorruptEvidence() (zero-touch,
        // 僅查 evidence map，不碰 prefs getStringSet)。
        store.setCorruptEvidenceProbe {
            val prefs = try {
                provider()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } ?: return@setCorruptEvidenceProbe false
            hasCorruptEvidence(prefs)
        }
        // Stage L4 best-effort 備份鉤子（Phase2 #1：單一固定鍵覆寫，不無界增長；
        // A3-1：commit 後讀回 BACKUP_KEY 驗證，失敗誠實回報）。
        // - 固定鍵 dual_policy.bak 覆寫（不再 dual_policy.bak.<ts> 無界增長）；
        //   每次修復先遷移清除舊 bak.* 鍵（至多殘留 1 個新鍵）。
        // - value ≤4KB：超限（總長超 BACKUP_MAX_CHARS 或非 Set 型錯亂值）不再
        //   存「類型名+長度」標記 — 標記不是內容，讀回驗證只會假成功；
        //   SEC-M: 一律回 BackupOutcome.Failed（修復仍進行，結果誠實為
        //   RepairedNoBackup）。讀回比對僅對完整內容生效。
        // - A3-1（S3）：commit 回 false／拋出／讀回 BACKUP_KEY 缺席或內容不一致
        //   → BackupOutcome.Failed（+backupFailureCount++＋logStore 一行），
        //   repairCorrupt 據以回 RepairedNoBackup —— 修復（刪除）仍發生，但絕不
        //   靜默宣稱證據保留；讀回成功才 Written。無可備份內容（policy 鍵本就
        //   缺席、僅遷移）→ Skipped（視為 Written，無證據可驗證）。
        // - prefs.all 失敗／provider 缺席 → Failed（record；CE 透傳）。
        // - 讀回經 prefs.all 而非 getStringSet：直接對 raw map 字典序查找，不依賴
        //   每鍵型別 parse（損壞後端上 getStringSet 必拋）；生產 RemotePreferences
        //   同樣支援。
        store.setBackupHook { _ ->
            val prefs = try {
                provider()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } ?: return@setBackupHook recordRepairBackupFailure("provider unavailable")
                val snapshot: Map<String, *> = try {
                    prefs.all
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    return@setBackupHook recordRepairBackupFailure("prefs.all threw")
                }
                // 遷移：舊 bak.* 鍵單 edit 批量刪，上限前 N/次（殘留下次再清）。
                val legacy: List<String> = try {
                    snapshot.keys.filter { it.startsWith(BACKUP_LEGACY_PREFIX) }
                        .take(BACKUP_MIGRATION_MAX_KEYS)
                } catch (_: Throwable) {
                    emptyList()
                }
                val rawObj: Any? = try {
                    snapshot[PolicySource.POLICY_KEY_EXTRA_PACKAGES]
                } catch (_: Throwable) {
                    null
                }
                val backupSet: Set<String>? = if (rawObj != null) {
                    try {
                        try {
                            @Suppress("UNCHECKED_CAST")
                            val asSet: Set<String>? = try {
                                (rawObj as? Set<*>)?.mapNotNull { it?.toString() }?.toSet()
                            } catch (_: Throwable) {
                                null
                            }
                            if (asSet != null) {
                                // 截斷：總字元超限只存類型+大小。
                                var total = 0
                                for (s in asSet) total += s.length
                                if (total > BACKUP_MAX_CHARS) {
                                    // SEC-M: the size marker is NOT content — once
                                    // truncated away it preserves nothing recoverable,
                                    // so the read-back "verify" would be a lie. Record
                                    // the failure honestly (repair still proceeds;
                                    // outcome is RepairedNoBackup).
                                    return@setBackupHook recordRepairBackupFailure(
                                        "backup exceeds BACKUP_MAX_CHARS ($total chars); marker is not content",
                                    )
                                } else {
                                    // 逐條亦截斷單條超長（防單包名異常大）。
                                    asSet.map { if (it.length > BACKUP_MAX_CHARS) it.take(BACKUP_MAX_CHARS) else it }.toSet()
                                }
                            } else {
                                // SEC-M: 非 Set（String 型錯亂等）— a type/length marker
                                // is NOT content either; report Failed honestly instead
                                // of fake-verifying a marker.
                                val s = try { rawObj.toString() } catch (_: Throwable) { null }
                                if (s == null) {
                                    return@setBackupHook recordRepairBackupFailure(
                                        "backup value not a Set and unreadable (${rawObj.javaClass.simpleName.take(64)}); marker is not content",
                                    )
                                } else if (s.length > BACKUP_MAX_CHARS) {
                                    return@setBackupHook recordRepairBackupFailure(
                                        "backup value not a Set and exceeds BACKUP_MAX_CHARS (${s.length} chars); marker is not content",
                                    )
                                } else {
                                    setOf(s)
                                }
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        } ?: return@setBackupHook recordRepairBackupFailure(
                            "backup snapshot unreadable (${rawObj.javaClass.simpleName.take(64)}); marker is not content",
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Best effort: 備份失敗不擋修復。
                        null
                    }
                } else {
                    null
                }
                // 無可備份內容（policy 鍵本就缺席，僅有遷移）：無證據可保留/可驗證；
                // commit 仍落遷移，備份層面視為 Skipped（不算 Failed）。
                if (legacy.isEmpty() && backupSet == null) return@setBackupHook BackupOutcome.Skipped
                val backupCommitted = try {
                    val ed = prefs.edit()
                    for (k in legacy) {
                        try {
                            ed.remove(k)
                        } catch (_: Throwable) {
                        }
                    }
                    if (backupSet != null) {
                        try {
                            ed.putStringSet(BACKUP_KEY, backupSet)
                        } catch (_: Throwable) {
                        }
                    }
                    // 單次 commit 批量落盤（遷移 + 備份同一事務）。
                    try {
                        ed.commit()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        false
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    false
                }
                if (!backupCommitted) {
                    return@setBackupHook recordRepairBackupFailure("commit failed")
                }
                if (backupSet == null) {
                    // 僅遷移無備份內容：commit 即結果，無證據可驗。
                    return@setBackupHook BackupOutcome.Written
                }
                // A3-1: 讀回驗證（raw map，不依賴每鍵型別 parse）。
                val readBack: Any? = try {
                    prefs.all[BACKUP_KEY]
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    return@setBackupHook recordRepairBackupFailure("read-back threw")
                }
                val readSet: Set<String>? = try {
                    @Suppress("UNCHECKED_CAST")
                    (readBack as? Set<*>)?.mapNotNull { it?.toString() }?.toSet()
                } catch (_: Throwable) {
                    null
                }
                if (readSet == null) {
                    return@setBackupHook recordRepairBackupFailure("read-back missing or unreadable")
                }
                if (readSet != backupSet.toSet()) {
                    return@setBackupHook recordRepairBackupFailure(
                        "read-back mismatch (wrote ${backupSet.size} entries, read ${readSet.size})",
                    )
                }
                BackupOutcome.Written
            }
        }
}
