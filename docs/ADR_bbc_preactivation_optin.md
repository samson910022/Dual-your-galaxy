# ADR — Hook 端真正的 BBC pre-activation opt-in（PR5 Phase A/B / #80 / PR #90 review 修正；PR3/#96 epoch 撤回增量）

- 狀態：已接受（orchestrator 產品決策，2026-11-24）。**Phase A（owner App 持久化 install classification＋一次性 migrate marker、Hook 唯讀）、B1（單一 coherent 唯讀快照）、B2/C（App consent 狀態機＋durable Unknown fence）皆已完成**；本文件按 PR #90 review 修正為實際行為，不再描述為「wiring 屬後續 phase」。PR3（#96）另加同意 epoch 雙鍵撤回增量（見下方「Epoch 撤回」章節）；其餘 PR #90 基線描述自 PR3 起以 epoch 匹配為額外前提適用。
- 關聯檔案（關鍵實作與測試）：
  - 決策：`hook/src/main/java/com/galaxydual/hook/BbcPreactivationGate.kt`、
    `BbcPreactivationPrefs.kt`、`BbcPreactivationHookReader.kt`；keys 與分類值字彙定義於
    `PolicySource.kt`（含 `install_classification`）。
  - App 分類／寫入：`app/src/main/java/com/galaxydual/plus/BbcInstallClassification.kt`
    （framework-free planner）、`HookPolicyStore.kt`（`versionCommitLock` 內的同一 transaction）、
    `GalaxyApp.kt`（`XposedService` bind 時 idempotent 分類；owner App 的可寫入 remote prefs 通道）。
  - App consent：`BbcActivationConsentState.kt`、`BbcToggleCoordinator.kt`、`MainActivity.kt`，
    以及 `app/src/main/res/values*/strings.xml`。
  - Hook 接線：`hook/src/main/java/com/galaxydual/hook/DualHook.kt`
    （`bbcCoherentEffectGateBounded()` → `bbcCoherentEffectDecision()`，搭配
    `readBbcPreactivationBounded()` 的單一 `getAll()` coherent snapshot 與
    `BbcPreactivationHookReader.readCoherent()`）。**Hook 側沒有任何
    migration marker writer**；API 102 在 hooked app 取得的 remote preferences 是唯讀的。
  - 測試：`BbcPreactivationGateTest`、`BbcPreactivationPrefsTest`、`BbcCoherentGateTest`、
    `BbcPreactivationReadOnlyTest`、`BbcPreactivationClassificationTest`（production writer →
    Hook gate 的跨邊界測試）、`BbcActivationConsentStateMachineTest`、
    `BbcConsentDurabilityFenceTest`、`BbcPreactivationConsentTest`；
    `BbcStickyPolicyTest`／`BbcGateBoundedWaitTest` 隨 fail-closed 決策更新。

## 背景（OLD／released-beta 行為，非目前 HEAD）

以下描述的是**舊版／已 released beta 的出貨行為**，保留只為說明本 ADR 的動機，
**不是目前 HEAD 的行為**。舊版是 `BBC_AVAILABLE_APPS_INJECTION=true`（compile-time）加上
`dual_policy/bbc_injection_enabled` 缺席／首次讀取失敗一律視為 `true`，
因此 Hook **可能早於 App 首次風險警告或確認就生效**。App 的 `RiskNotice`
checkbox 只是 app-private pref，不是 Hook 的 gate；Hook 只認 remote prefs。
這與「生效前 opt-in」的要求不符，且此前的揭露已明確把它列為已知限制。
PR #90 已把 compile-time 開關降為最終 AND 的緊急開關、把執行期讀取失敗改為
fail-closed，並把 legacy 判定從「目前的草稿 bytes」改為 App 持久化的安裝分類。

## 決定

1. **新安裝 fail-closed。** owner App 在任何新世代草稿（packages／version）寫入之前或
   同一 transaction（`versionCommitLock`）寫入
   `dual_policy/install_classification=NEW_GENERATION_NOT_CONSENTED`。
   `dual_policy/bbc_preactivation_optin` 缺席或讀取失敗 → BBC 效應 **OFF**，直到 App
   在使用者明確 pre-activation opt-in 後以可寫入通道持久化 `true`。目前的
   packages／version bytes **不是** consent 證據；普通草稿保存不能隱含授權。
2. **既有安裝由 App 分類與遷移。** 分類鍵缺席且判定為升級前既有草稿
   （`extra_whitelist_packages` 非空或 `extra_whitelist_version` Present）時，owner App
   在**每一次 bind** 的同一個 forced durable commit 寫入
   `install_classification=PRE_UPGRADE_EXISTING` 與一次性 `bbc_legacy_migrated=true`；
   Hook 只讀取這兩個鍵。**舊政策草稿的值不變**
   （不刪除、不清空、不改寫 draft keys）。**草稿內容本身不被當成 legacy 同意證據**
   （App 只用它們判別升級前既有，並把結果寫入分類鍵；Hook 永不從草稿推斷同意）；
   升級後，若 owner App 尚未被開啟至少一次、或 bind commit 持續失敗／仍在重試，則在沒有新的明確 opt-in 時，注入維持 OFF
   （刻意 fail-closed）。只有 `Confirmed` 的分類＋標記 commit 才算 migration 完成，
   下一次 bind 會重寫相同鍵值。Hook 端 API 102 remote prefs 唯讀，
   **不聲稱 Hook 曾完成任何 marker 寫入**。
   App 授權端比照 Hook gate：**所有** legacy classification（`PRE_UPGRADE_EXISTING`、
   以及保留值 `MIGRATED`／`EXPLICITLY_GRANTED`）都須 authoritative marker
   read 為 `true` 才進入 `Legacy`（SEC-F2：保留值目前沒有 live writer，
   不得單獨開閘）；bind-time 分類 commit 失敗時，App 不從被污染的 local mMap resync，而是對該
   generation 安裝 Unknown fence；只有來自真正不同 prefs instance（新 session 身份）的權威 resync，或新的 Confirmed grant，才能清除它（僅較高 generation 號、同一 prefs instance 的重讀不行）。此「不同 instance 即新 mMap」為 `docs/HOOK.md` §1.1 所述的 DEVICE-UNVERIFIED 假設，非實機證明。
3. **明確 opt-out 永遠優先。** `bbc_injection_enabled=false` 或新 optin 鍵為
   `false` → OFF，優先於分類／遷移狀態。
4. **App checkbox 不是 gate。** `RiskNotice` 只是 app-private 提示狀態；Hook 只認
   `dual_policy` remote prefs。
5. **Compile-time gate 改為緊急開關。** `BBC_AVAILABLE_APPS_INJECTION` 不再作為
   「預設開」的依據；保留為最終 AND 的一環（`false` 即零偏好讀取、零合併），設 `false`
   即 BBC 零合併。
6. **混合閘也 fail-closed。** 執行期 opt-out 鍵缺席不再是「預設開」的依據
   （缺席只表示沒有明確 opt-out；新安裝仍須明確 opt-in）；讀取失敗、
   timeout、contention、clock/CAS 例外一律 closed；confirmed OFF 的 sticky 語意
   （`BBC_STICKY_MAX_AGE_MS`，process-local）維持不變。**SEC-F3**：當 effect gate
   明確關閉（opt-out／coherent 同意快照不可讀；compile-time 開關 OFF 先由 SEC-F8
   零觸碰短路、不會走到此 discard）時，先前成功的
   sticky last-good 與 cached freshness 會一併丟棄並 fence 既有 in-flight read，
   避免閘重開後的一次失敗讀取把已移除的套件重新附著；此丟棄只由 gate 訊號驅動，
   不增加 clock-distrust 計數或日誌。Hook 以單一 `getAll()` 的
   coherent snapshot 同時判定 pre-activation 與 hybrid 兩層；torn generation／錯型別
   即整份 fail-closed。
7. **durable Unknown fence（單調）。** App consent 狀態機在 `commit(false)`／拋錯後安裝跨
   store／controller／Activity／service rebinding 的 Unknown fence；fence 的 generation
   只升不降（`maxOf`），同一 generation 的本地／污染讀取永遠不能清除它。只有 `Confirmed`
   grant 或來自真正不同 prefs instance 的權威 resync 可升級為 `Granted`
   （同一 prefs instance 的較高 generation 不行；「不同 instance 即新 mMap」為
   `docs/HOOK.md` §1.1 的 DEVICE-UNVERIFIED 假設），
   被樂觀污染的 local `mMap` 不可清除該 fence。

### 目前實作的取捨（PR #90 Phases 1–3）

- **Hook 完全唯讀，不寫任何 marker。** hooked app 的 API 102 remote preferences 唯讀；
  Hook 不寫入 `bbc_legacy_migrated`、`install_classification`、`bbc_enable_pending`，
  也不改政策草稿（值不變；不刪除、不清空、不改寫 draft keys）。所有 durable 寫入都由 owner App 在其可寫入的
  `XposedService.getRemotePreferences` 通道完成；Hook 只讀取同一批 coherent 鍵。
- **owner App 每次 bind 都重新確認分類。** 分類＋一次性遷移標記在同一個 forced durable
  commit 寫入，只有 `Confirmed` 算數；bind commit 失敗會對該 generation 安裝 Unknown
  fence，下一次 bind 重試。若 App 從未開啟或 commit 一直失敗，則在沒有新的明確 opt-in 時，既有安裝維持 OFF。
- **app-only `bbc_enable_pending` 讓 cold-start／rebind 收斂，但不反轉已持久化的 OFF（未持久化的 OFF 仍可能被反轉，見下「已知殘餘風險」）。** grant 時
  App 在同一個 atomic forced commit 寫入 `bbc_preactivation_optin=true` 與
  `bbc_enable_pending=true`；其後每一次 runtime 偏好寫入（consumer 的 enable 與使用者的
  OFF 都算）都在同一個 commit 把此標記清除。bind/resync 的 coherent 讀取必須同時看到
  optin=true 與 marker=true，app IO consumer 才補寫**恰好一次** effect enable；即使原始
  grant 回覆為 Unknown／在 rebind 中遺失，只要較新 session 的權威 coherent 讀取確認兩鍵
  已落盤，accept 時記錄的 app-scoped grant attempt 就會被提升為有效理由並驅動該次補寫
  （R5-04）。已持久化的 OFF 已在同一 commit 清除標記，背景 resync 因此不會把 OFF 翻回 ON。
  較舊的 Confirmed runtime OFF 不再永久否定較新的 verified grant，但真正較新的使用者 OFF
  （abandon／block／marker-clearing runtime write）仍然優先。此標記只給 App 用，Hook gate 永不讀它。
- **進程死亡殘餘（如實揭露）。** 若 grant 已 `Confirmed`（或其回覆 Unknown／在 rebind 中
  遺失但 optin＋marker 已落盤）、runtime enable 尚未寫入時進程死亡，marker 仍在，
  App 下次 bind/resync 的權威 coherent 讀取會補上該 enable（一次）；但若 coherent 讀取
  讀不到 optin／marker，或該次 resync 的 enable commit 回報 Unknown，該 generation 不再補寫、效應在該 generation 維持 OFF；下一次 bind 若權威讀取仍見 optin+marker，仍可能再補寫一次。hook 行程的 RemotePreferences 快取也可能仍落後，需重啟 hook 行程／開機
  才觀察到新值。若是使用者 OFF 的 runtime commit 回 Unknown 且標記仍在，使用者應先按「停用」並確認寫入落盤，再重啟 Hook 行程驗證；Hook 行程重啟本身不會清除標記（Hook 永不讀該鍵），App 重新開啟後的 resync 仍可能補寫一次 ON。
  這不是即時跨行程保證，也不是 #75 防護或資料安全保證。
- `POLICY_KEY_EXTRA_VERSION`（`extra_whitelist_version`）損毀／讀取失敗會讓整份 coherent
  snapshot fail-closed，效應 OFF 直到修復（C3）；草稿曾非空不能繞過它，也不是 consent 證據。

### 純函式決策表（`bbcPreactivationGate`）

（PR3 前基線；PR3 起下表所有 ON 列均額外要求 epoch 匹配，見下方 Epoch 撤回增量表）

| compileTimeGate | optIn | classification | migrated | effectOpen |
| --- | --- | --- | --- | --- |
| false | 任意 | 任意 | 任意 | false |
| true | false | 任意 | 任意 | false |
| true | true | 任意 | 任意 | true |
| true | null | `EXPLICITLY_GRANTED`／`MIGRATED` | true | true |
| true | null | `EXPLICITLY_GRANTED`／`MIGRATED` | null／false | false |
| true | null | `PRE_UPGRADE_EXISTING` | true | true |
| true | null | `PRE_UPGRADE_EXISTING` | null／false | false |
| true | null | `NEW_GENERATION_NOT_CONSENTED`／null／未知值 | 任意 | false |

**任何** classification（含保留值 `MIGRATED`／`EXPLICITLY_GRANTED`）都需可信的
`migrated=true` 才開閘（SEC-F2；`optIn=true`（PR3 起且 epoch 匹配時）仍是最優先的明確授權，epoch 不匹配時不得開閘）。保留值
目前沒有 live writer，不得視為已交付的寫入路徑；未知值 fail-closed。若未來加入
producer，必須同時重新審查此規則。使用者清空政策規則只是移除規則，不等於
opt-out（opt-out 有專用鍵），不能因此靜默撤銷同意。

`optIn=true` 在決策表中刻意勝過 `NEW_GENERATION_NOT_CONSENTED`（SEC-F4；PR3 前基線，PR3 起此勝出僅在 epoch 匹配時成立，epoch 不匹配時 OFF）：
opt-in 是使用者對「生效前注入」的明確同意，classification 只是沒有同意時的
legacy 授權依據。App 目前不會在寫入 `NEW_GENERATION_NOT_CONSENTED` 的同一個
commit 清除 opt-in／marker，因此**若資料還原或卸載 wipe 未如預期而讓
舊的 `bbc_preactivation_optin=true` 殘留**，Hook 會視為已同意而開閘；這是
remote-prefs 生命週期與 reinstall 語意的已知限制，不是資料安全保證。
`docs/TAB7_BBC_INJECTION_PLAN.md` 是舊規劃文件，其 `pm clear`／卸載 wipe
描述需重新確認，不是現行保證。PR3 起的使用者撤回路徑見下「Epoch 撤回」章節：
使用者明確 OFF 仍寫入 runtime=false 並在同一 commit 清除 pending 標記，同時遞增
同意 epoch（current 遞增並恆寫 `granted=next-1`）；殘留的 `optIn=true`／classification＋migration marker 與新 epoch 不匹配後
不再授權（hook 端待行程重啟／開機／daemon 重建以新快取重新讀取 prefs，非即時，SEC-F1 限制不變）。
同意鍵位於 LSPosed daemon 側的 remote prefs（不是 App 私有資料），其生命週期仍
DEVICE-UNVERIFIED，不能保證清除 App 資料即可撤回同意；以上為生命週期描述，
不是撤回操作建議。分類鍵本身永遠不能撤銷同意（撤回由 epoch 遞增達成）。

## Epoch 撤回（PR3，#80 撤回子項）

PR3 解決 #80 的「撤回」子項：使用者 OFF／停用時遞增同意 epoch，使殘留的舊授權與
legacy 分類在 hook 以新快取重新讀取 prefs 時不再匹配、不能復活；但生效定義為「hook
以新快取重新讀取（行程重啟／開機／daemon 重建）」，非對舊 `mMap` 再 poll，不保證
60 秒或下次 poll 看到（SEC-F1），不宣稱即時生效（見下 SEC-F1 限制）。下文「讀到／
重新讀取」一律指此定義。

- **雙鍵 schema（皆 `Long`、同住 `dual_policy`）**：
  `bbc_consent_epoch`（`POLICY_KEY_BBC_CONSENT_EPOCH`，目前 epoch，缺席 = `0`）與
  `bbc_consent_granted_epoch`（`POLICY_KEY_BBC_CONSENT_GRANTED_EPOCH`，授權時快照，
  缺席 = `0`）。兩鍵皆缺席 → `0 == 0` 匹配，既有安裝零行為變化、不強制重新同意、
  不改寫任何既有鍵；只有一鍵缺席時另一鍵與 `0` 比較（例如 current 已遞增為 `1`
  而 granted 仍缺席 → 不匹配，撤回對 legacy 殘留生效）。
- **原子寫入位置（皆在既有 `versionCommitLock` 內、單一 editor 單次 `commit()`，
  不新增 commit 模式、不觸碰政策草稿鍵）**：
  - Grant：`HookPolicyStore.saveBbcConsentGrantRaw` 在同一個 editor 內於
    `optin=true`＋`pending=true` 之外，以 `contains()` 把關讀出的 current
    同時寫入**雙鍵** `current=current`、`granted=current`（缺席得 `0`，即寫入 `0/0`）。
    讀取與 commit 同一臨界區，防 grant／revoke 競態。current 為負數時拒寫
    （回 `Unknown`、零寫入，不建立 editor）；current 錯型別時 `getLong` 於
    editor 前拋錯，同樣整筆中止、零寫入（例外：`CancellationException` 一律透傳）。
  - Revoke（runtime 寫入 seam `HookPolicyStore.saveBbcRuntimeAndPendingRaw`／
    `saveRuntimeDetailed`）：**僅 `enabled==false`** 時在同一個 editor 內寫入
    `current=next` 並**恆常**寫入 `granted=next-1`，故任何不一致舊 pair 都不會因
    連續 OFF 爬升至相等（`next>=1` 時 `granted!=current`；`current >= Long.MAX_VALUE`
    時保持 `MAX`、granted 為 `MAX-1`）。current 為負數時 reset 為 `0`、寫出
    `(0,-1)` 令讀取端 fail-closed mask，後續明確 grant 才把雙鍵寫為 `(0,0)` 治癒
    ——兩步治癒、OFF 本身永不寫出相等 pair、亦不靜默相等。`enabled==true`
    （consumer enable／resync 補寫）絕不讀、不增、不寫 epoch。epoch 讀取拋錯
    （錯型別等）→ 於建立 editor 前中止、整筆回 `Unknown`、零寫入（不得半寫）；
    **例外：`CancellationException` 一律透傳、不降級為 `Unknown` 且零寫入**。
    current 錯型別時 grant 與 OFF 兩 writer 皆於 editor 前被 trap（見毀損段）。
  - Bind-time 分類確認、`saveRaw` 草稿／分類寫入、對話框取消（零寫入）皆不觸碰 epoch；
    deprecated 單鍵 seam `setBbcPreactivationOptInDetailed` 維持 test-only、不 stamp granted。
- **Hook 決策表增量（`bbcPreactivationGate`，順序在既有列 1–2 之後、`optIn=true` 與
  legacy 分支之前）**：

  | compile | optIn | epoch（granted vs current） | legacy（classification＋migrated=true） | 輸出 |
  | --- | --- | --- | --- | --- |
  | false | 任意 | 任意 | 任意 | OFF |
  | true | false | 任意 | 任意 | OFF（明確 opt-out 最高優先） |
  | true | 任意 | **不匹配**（含任一負數） | 任意 | **OFF**（撤回：舊授權／舊 legacy 不再復活） |
  | true | true | 匹配 | 任意 | ON |
  | true | null | 匹配 | 是 | ON |
  | true | null | 匹配 | 否（未遷移／無效分類／未知） | OFF |

  逐情境：fresh grant 匹配（`N/N`）→ ON；legacy 匹配（`0/0`）→ ON；撤回後舊授權
  （`granted=0, current=1`）→ OFF；撤回後舊 legacy → OFF；重新 grant（`1/1`）→ ON；
  `optIn=false` 與 compile 關閉仍各自先行短路。reader 側型別錯誤／負數視為毀損，
  整份 coherent snapshot fail-closed（`coherent=false`），負值永不進入 gate 比較。
- **App `resolve()` 映射與 OFF admission（不新增 UI 狀態）**：epoch 不匹配映射到既有 `NotGranted`
  （TRUE＋不匹配、已確認 legacy＋不匹配皆然）。同行程 OFF 一經 admission 即同步失效：
  `Granted`／`Legacy` 轉 `NotGranted` 並清除授權 stamp，`Unknown`／`Initializing` 保持
  原狀態（`Unknown` 僅清除如有的授權 stamp）、靠 pending-revoke 抑制授權；無論前置狀態
  為何，下一次 ON 皆須重新同意，於任何 resync 前即彈重新同意對話框；
  跨行程無 admission 時，則待權威 resync 的 `resolve()` 確認不匹配後映射 `NotGranted`，
  其後下一次 ON 亦彈重新同意——兩條路徑下「下一次 ON 須重新同意」皆成立，觸發時點
  不同（admission 同步 vs resync 確認），不得混述為即時跨行程同步。OFF 寫入已進入
  commit 但回 `Unknown` 時，holder 對該 session 安裝 `Unknown` fence 並清除授權 stamp；
  editor 前失敗（未進入 commit）不裝 fence。
  `classificationConfirmed` 只是「此 generation 分類 commit 已成功」，與 epoch 匹配是
  AND 關係、不得繞過 epoch；未確認 legacy 維持既有 keep 語意。`grantedFromThisRead`
  必須加 `epochMatch` 前置，且須同時 `!definiteCorruption && !pendingRevokeActive`，
  撤回後的 TRUE 讀取不得 promotion 為 resync 補寫理由。
  同 generation 內已 `Granted`／`Legacy` 者遇後續 resync 的 epochMismatch 同樣落
  `NotGranted` 並清除授權 stamp（不等下次 generation 變化）。
- **優先序：fence > definite-corruption > coherent > epoch**。帶 stamp 的明確 epoch 毀損
  讀取（copy 已取得但 epoch 型別錯誤／負數）使 holder 落入 `Unknown` fence（Phase3）；
  copy 取得失敗等暫態失敗則保持既有 holder 狀態、不升 fence。session fence（durable Unknown fence，決定 7）
  仍在 epoch 判斷之前且無條件保持：同 prefs 污染讀取即使 epoch 看似匹配也不能清 fence；
  `!coherent`／`UNAVAILABLE` 亦先行保持。epoch 欄位與 `optIn`／`migrated`／`runtime`
  同來自同一 coherent snapshot，無跨代混合。此優先序與決定 7「fence 單調、只有
  `Confirmed` grant 或不同 prefs instance 的權威 resync 可清除」相容、不放寬。
- **UI 呈現（Stage 3，toast-only 主案 U3）**：使用者 OFF 的 per-intent `Confirmed(false)`
  才顯示誠實提示 toast（`settings_bbc_consent_revoke_restart_hint`，三語），明示撤回已保存
  但 hook 可能仍用快取設定、待以新快取重新讀取才生效，不代表注入已停止；`Unknown`／`Skipped`、
  bind／resync／effect-read 路徑不觸發。既有常駐 summary 投影不改文案，僅保底「可能需重啟
  才生效、非 #75 防護」，**不涵蓋**撤回已保存／舊授權失效／須重新同意；handler 另以
  `announceForAccessibility` 對 summary view 公告同一新提示，惟 TalkBack 裝置宣告仍
  **未驗證**（見下 DEVICE-UNVERIFIED），不得宣稱已驗。
- **殘餘限制（保留，不得省略）**：同意已撤回≠hook 已停止（SEC-F1）——hook 行程以新快取
  重新讀取 prefs 前仍可能讀到快取舊值、注入可能繼續；opt-out 仍非 #75 防護
  （此開關不是 Samsung 冷啟動刪除防護）；跨行程可見性與一切實機行為仍
  **DEVICE-UNVERIFIED**。新版 APK 已安裝但 Hook 行程仍載入舊 code 時舊 gate 忽略 epoch 鍵：
  `runtime=false` 本身仍可阻擋效應（待快取刷新），epoch 防復活須待行程重啟／開機載入新 code；
  舊 App＋新 Hook 僅雙鍵從未由新 App 寫入（`0/0`）時零變化，若中間新 App 已遞增 current，
  降級期間新 Hook 讀到不匹配仍 fail-closed，屬刻意安全方向。
  回滾本 PR 後舊 code 忽略 epoch 鍵、行為回到 PR3 前（已遞增的 current 靜默殘留、不需
  清 prefs），再升級時若 current 與 granted 不匹配將多彈一次同意（一次性、fail-closed
  方向）。epoch 防護僅限**同一 prefs 生命週期內**；還原雙鍵至 PR3 前快照屬恢復資料，
  非安全邊界（舊授權可因此復活）。Downgrade 至舊 app 期間的 OFF 不遞增 epoch、撤回狀態不保證（降級非安全邊界，
  與既有 downgrade 立場一致，不另加防護）。
- **epoch 毀損恢復限制**：epoch 任一鍵型別錯誤／負數時雙側讀取恆 fail-closed（負值永不
  進入 gate 比較），帶 stamp 的明確毀損讀取另使 holder 落入 `Unknown` fence（見優先序段；
  暫態 copy 失敗不升 fence）。**`bbc_consent_epoch`（current）鍵錯型別**時 grant 與 OFF
  兩 writer 皆因 `getLong` 於建立 editor 前拋錯而整筆中止回 `Unknown`、零寫入，無 App 內
  復原路徑；清除該 `dual_policy` remote prefs 資料（非清除 App 私有資料；政策草稿可能
  一併遺失）之程序目前 DEVICE-UNVERIFIED／未指定，不得呈現為已驗證恢復程序。
  **current 負數**時 grant 拒寫（`Unknown`、零寫入）；OFF 路徑先 reset 為 `0` 並恆寫
  `granted=-1`（`(0,-1)` fail-closed mask），之後明確 grant 寫雙鍵 `(0,0)` 才治癒——兩步
  治癒、過程中不靜默相等。**`bbc_consent_granted_epoch`（granted）鍵單獨錯型別／負數
  （current 合法且非負）**時，一次明確 OFF 恆寫 `granted=next-1` 亦覆寫該鍵（OFF writer
  不讀 granted），使 snapshot 由 definite 毀損轉為 coherent 不匹配（`NotGranted`，非授權
  治癒）；明確 grant 雙鍵覆寫 `granted=current` 才恢復匹配授權。是即「鍵治癒」不以 grant
  為唯一路徑，「授權治癒」須走完經同意對話框的明確 grant；同行程 `Granted` holder 跳過
  對話框的 ON 不寫 epoch。

## 破壞性變更與 key 穩定性

`bbc_preactivation_optin`、`bbc_legacy_migrated`、`install_classification`
（連同其分類值字彙）、`bbc_consent_epoch`／`bbc_consent_granted_epoch` 與
app-only 的 `bbc_enable_pending` 是
breaking-change-sensitive keys（epoch 雙鍵改名即放棄已持久化的撤回／授權快照狀態）。
**重命名任何一個或其值都會放棄已持久化的
同意／遷移／分類狀態**（`bbc_enable_pending` 改名只會失去 pending-enable 收斂，
方向是 fail-closed：不會因此多開效應），必須經過明確的遷移計劃與審查；
`BbcPreactivationGateTest` 以字面值 pin 住鍵與值。

## 後果

- 新安裝若 App 尚未持久化 opt-in，BBC 效應保持 OFF（保守、可預期）；第一次 ON
  由 app-scoped 狀態機直達 consent，取消／返回鍵／外部觸控／show 失敗零寫入並回到
  最後已知狀態，不虛構 Hook 效應 OFF。
- 既有安裝的舊政策草稿完全保留；owner App **額外寫入一個一次性遷移標記與分類**
  （都在其可寫入的 `XposedService` remote-prefs 通道），Hook 端唯讀；不聲稱 Hook
  端曾完成任何寫入。
- 沒有測試被跳過；既有 hybrid 測試中「首次讀取失敗 fail-open」的預期已改寫為
  fail-closed 版本（非靜默移除）。API 102 marker-writer 測試
  (`BbcMigrationMarkerTest.kt`) 已隨其 production writer 一併移除（Hook 唯讀），
  並由 read-only／owner-write 測試取代。
- **已知限制（App opt-in commit Unknown 與冷行程）**：`commit(false)`／拋錯時如實
  回報 Unknown 且不寫 BBC 開關；本地 mMap 可能被樂觀污染，但單調 durable fence 不允許
  同 generation 的讀取或污染值清除 Unknown。有 `bbc_enable_pending=true` 的
  grant（即使原始 grant 回覆 Unknown）在 cold start／rebind 的 coherent resync 會被
  app IO consumer 補寫一次 effect enable（而不會反轉已清除標記的 durable OFF；較舊的
  Confirmed OFF 不再永久否定較新的 verified grant，但較新的使用者 OFF 仍優先）；
  但 grant 已落盤而 runtime 寫入缺席時，若下次讀取讀不到 optin／marker 或 commit 仍為
  Unknown，就不補寫，
  授權與效應仍可能不一致。因此**不能**宣稱「Hook 一定不提前生效」，也**不能**宣稱
  「App 重啟一定自癒」；重啟只是重新讀取，不保證回到重新詢問，hook 行程的快取亦可能
  落後。這是同意 UX 的可觀測限制，不據此宣稱已修正或資料安全。
- **已知殘餘風險（P3-1／P3-STAMP-1／P3-CB-1，未修）**：未持久化的 OFF
  （runtime commit 回 Unknown）在行程死亡後，若 `bbc_enable_pending` 仍在，
  cold-start coherent resync 可能補寫一次 ON，把該 OFF 反轉；這是同意生命週期的
  殘餘風險（已持久化的 OFF 自 PR3 起在同一 commit 遞增 epoch、見上「Epoch 撤回」章節；
  未持久化／`Unknown` 的 OFF 因未落盤仍可能被此補寫反轉，維持未修）。
  `BbcToggleRuntimeState.applyOutcome` 在 `session==null` 的 Unknown 會把較新
  session stamp 覆寫為 null（保守歸屬；未改以免把無法歸屬的結果錯記到舊 session）。
  `executeConsentWrite` 的 UI callback 傳原始 commit outcome；若 holder 因
  session／generation 不匹配而記為 Unknown，callback 仍可能是 Confirmed
  （授權仍以 holder 為準，`driveConsumerEnable` 會因非 owner 而不寫入）。
- **SEC-F1（誠實揭露）**：hook 行程的 `RemotePreferences` `mMap` 是一次性快取
  （API 102 無跨行程推送）。停用或撤回同意可能要到被 hook 的行程重啟（或開機）
  後才會被觀察到；不得宣稱即時生效，也不保證 60 秒內或下一次 poll 看到新值。
- 真實 LSPosed 跨行程可見性（remote prefs 的 daemon／`mMap` 快取是否如預期重同步）
  仍 **DEVICE-UNVERIFIED**；Samsung 冷啟動刪除（#75，DELETE 早於 BBC 回調）亦
  **DEVICE-UNVERIFIED**。opt-in 只校正「生效前取得同意」的時機，**不是 #75 防護**，
  也不構成任何資料安全保證。
- **追蹤中的實機議題**：#73（Scope A 警告）、#75（Samsung 冷啟動刪除）與
  #79（熱路徑效能／15ms gate／512-entry IPC）皆維持 **DEVICE-UNVERIFIED**；
  本 PR 不關閉任何實機驗收。**#80 維持 OPEN**，待 real-device LSPosed 跨進程
  可見性、UI 與相容性矩陣。不承諾零資料損失，也不承諾 Samsung 不刪除分身資料。
