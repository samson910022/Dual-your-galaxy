# Dual your Galaxy — v0.1.0-beta.4（同 id in-place 升級；實驗性 beta；含 BBC pre-activation opt-in breaking change）

> **Post-release correction（2026-12-15，PR #94）**：本檔 repo 版已於標籤 `44aef0bc` 後修正 #69 措辭與最終 run 時態／provenance；標籤 source 與已發布 GitHub Release body 仍為原版，合併後由協調者同步至同一 Release（不重打 tag、不重發 APK、不更改 digest）。

**定位：實驗性 beta。本版不是「P0 已解決」或「資料安全保證」版本；不承諾零資料遺失，也不承諾 Samsung 不刪除分身資料。**

- 版本：`0.1.0-beta.4`（versionCode `5`）
- 標籤：`v0.1.0-beta.4`
- GitHub Release 請標記為 **Pre-release / beta**，不要設為最新穩定版（not latest stable）
- LSPosed 模組 id：`io.github.samson910022.galaxydualplus`（**未變更**；`module.prop` 版本與 app 同步為 beta.4 / versionCode 5）

## ⚠️ 身分辨識與升級路徑（先確認目前安裝的 id）

- **目前已裝 beta.3（同一 id `io.github.samson910022.galaxydualplus`）**：beta.4 為**同 id、同簽章 in-place 升級，不需卸載**。Android 通常會就地保留該管理 App 的資料，但**不保證 Samsung 分身或其資料完好**。升級後仍請先備份並確認可還原（見下方 breaking change 的遷移步驟）。
- **仍是舊 id `com.galaxydual.plus`**：相對於舊 id 為**全新安裝，不遷移舊資料**（偏好／政策草稿／風險確認不會自動搬移），且**不可與新 id 共存**（新舊管理 App／LSPosed 模組不可同時啟用）；請先備份並確認可還原，再停用並解除安裝其中一個版本後安裝另一個。一般既有雙開 App 不需為此套件 id 遷移**手動移除**，且這**不表示**分身「不受影響」——本 App 沒有刪除防護。
- 沒有 App 內建匯出／匯入（no in-app import/export）。
- 本檔為 repo 內 release notes；GitHub Release page 由 maintainer 同步，同步前以本檔與 README／USAGE／HOOK 的安裝警告為準。

## ⚠️ BREAKING CHANGE（PR #90／issue #80）：BBC 生效前置 opt-in

BBC 注入效應維持四層 AND（compile-time 緊急開關 × pre-activation opt-in × 執行期 opt-out × hybrid fail-closed），但 beta.4 起，pre-activation opt-in 不再是「合併後才有」：

- **新安裝**：BBC 預設 **OFF**（fail-closed）。使用者首次在 App 內把「BBC 注入」切到 ON 時，會先出現明確 consent 對話框；同意持久化（`Confirmed`）後才接著寫入 BBC 開關設定。**取消／返回鍵／外部觸控／對話框顯示失敗＝零寫入**、UI 回到最後已知狀態，不對 Hook 實際效應作宣稱。
- **既有安裝升級（beta.3 → beta.4）**：升級後必須先**開啟 owner App（user 0）至少一次**，等待其 bind 的分類（classification）＋一次性 migrated marker 以 `Confirmed` 落盤；在此之前、或 bind commit 持續失敗時，**沒有新的明確 opt-in，BBC 維持 OFF（fail-closed）**。舊政策草稿的值不變（不刪除、不清空、不改寫草稿 bytes）；不從草稿 bytes 推斷 legacy 同意。
- **已明確 opt-out 者**：`bbc_injection_enabled=false` 仍**最高優先關閉**，無需任何動作。
- **讀取失敗**：同意／opt-out 閘讀取失敗一律 fail-closed（該閘關閉、不寫 marker、不碰草稿）；政策清單讀取失敗時，Hook 僅在 30 分鐘內沿用 sticky last-good，超過即回空（有界降解，不是資料安全保證）。
- **觀察延遲**：可能需要**重啟 Hook 行程／重開機**才觀察到生效或停用；Hook 行程的 remote-prefs 快取無即時跨行程推送，不得宣稱即時生效。
- **OFF-Unknown 殘餘風險**：若停用（OFF）寫入結果為 Unknown（尚未確認落盤）且 pending-enable 標記仍在，App 重新開啟的 resync **可能自動補寫一次 ON** 完成先前已接受的啟用。遇到 OFF Unknown 時，請先明確按「停用」並確認該次寫入落盤後，再重啟 Hook 行程／重開機核對效應；不要把一次未確認的 OFF 當作已關閉。

opt-in 只校正「生效前取得同意」的時機，**不是**資料安全保證，也**不是** Samsung 冷啟動刪除（#75）的防護。

## 此 beta 包含的變更（自 beta.3 起）

- **PR #90（#80）：BBC pre-activation opt-in（見上方 breaking change）**——新安裝首次 ON 才取得同意、既有安裝經 owner App bind 分類＋一次性 migrated marker 遷移（未 `Confirmed` 即維持 OFF，草稿值不變）、明確 opt-out 仍最高優先、讀取失敗 fail-closed。
- **PR #86：DEX `class_defs` 精確驗證**——release gate 改以 DEX `class_defs` 表實際定義驗證目標類別，不再以 descriptor 字串出現與否判定，避免僅有字串／type 參照的假陽性（no descriptor-string false positives）。此為 JVM／CI 閘門，非裝置驗證。
- **PR #88：身分／選取 fence（#66／#68／#69／#70）**——listing 後 serial drift（#66）、同 id 新 serial 的選取重建（#68）、單筆 `VerifyUnknown`：原 inventory 為 FRESH 時，經 FRESH-guarded `toStaleOrUnknown` 僅降為 STALE（`queryTimeMs` 等其餘欄位保留原值）；原為 STALE 或 UNKNOWN 時不呼叫該 helper，原 inventory snapshot 原樣保留、不升級新鮮度（#69）、clear-selection 的 generation fence（#70）。
- **PR #89：fail-closed 持久化／warning retry／consent 生命週期（#76／#77／#78／#81）**——`PolicyTxCoordinator` ticket fence、程序內 risk-ack 狀態不再讀取可能被污染的 `mMap`、repair-hint 的 durabilityUnknown、BBC sequence 的 mint-before-enqueue。
- **PR #91：文件誠實性／provenance 校正**——僅文件，無行為變更。

## ⚠️ 風險揭露（必須保留在使用者看得見的地方）

1. **Samsung 可能自動刪除分身並永久清除資料。** 停用／卸載／opt-out／重開機**都不是**刪除防護（#75 維持 OPEN／未防護）。「已安裝」「政策已存」「BBC ON/OFF」都不等於「資料安全」。
2. **opt-out 不是刪除防護；opt-in 也不是。** opt-in 只控制 BBC 效應生效前是否有明確同意，不保證分身存活或資料完整。
3. **Root / Shizuku 只是操作路線，不是資料保護。** `pm install-existing` 只還原套件存在，不還原已清除的聊天、登入與私人檔案；即使有 Root，也不等於私有資料可完整還原。Root／Shizuku 的成功**不是** LSPosed BBC 的驗證證據。
4. **LSPosed BBC 仍為 experimental。** 其正向證據來自舊 build 的歷史觀察，不適用於宣稱本版本效果；單次觀測到 hook 安裝或 merged 行不構成普遍有效性或資料安全保證。
5. 未驗證的 ROM／版本組合一律視為 UNKNOWN／未驗證。

**使用前請先以各 App 支援的方式完成並確認可還原的備份；不要把唯一重要資料只放在分身內。本版沒有任何零資料遺失保證（no zero-data-loss guarantee）。**

## 驗證狀態（如實）

- JVM 單元測試結果（僅限有 artifact 數字證據的 run）：main run `48338175870`（`30bbc0679`，attempt 1 的 `locale-instrumentation` failure 後 rerun success）與對應 PR run `48329515038` 皆為 app 1778／hook 601／core 597（合計 2976，failures/errors/skipped 皆 0，依該等 run 的 `unit-test-reports` artifact 重算）。以上僅指**該等 CI run 的 JVM 結果**，不代表裝置行為。最終標籤 commit `44aef0bc`：Android CI run `48467811151` 的 `build` SUCCESS、`locale-instrumentation` SUCCESS（API 29 automated emulator，非 Samsung 實機、非 API 34 manual matrix pass）、`Instrumentation (manual emulator matrix)` SKIPPED（僅此 Android CI job）；Release run `48467830204` 的 `release` SUCCESS、`publish` SUCCESS（含簽章與 SHA256SUMS gates），該 workflow 無 manual emulator matrix job。`30bbc0679`→`44aef0bc` 僅版本／metadata、相應 identity gate/test pins 與文件同步，無業務邏輯修改。
- release workflow 的簽章與 SHA256SUMS 等閘門仍為 fail-closed（閘門失敗即不發布／不通過）；具體 artifact 與 digest 以 GitHub Release `v0.1.0-beta.4` 的 `app-release.apk`／`SHA256SUMS.txt` asset 為準（Release run `48467830204` publish SUCCESS），本 notes 不填未核實的 digest 數字。
- **DEVICE-UNVERIFIED（本版本未實機驗證）**：
  - BBC 跨行程可見性（LSPosed remote-prefs 在 hooked app 中的實際讀取時機）；
  - opt-in／遷移在真實裝置上的矩陣（#80 維持 OPEN）；
  - Samsung 冷啟動刪除（#75）——已知發生、根因未證實、本版未防護；
  - LSPosed／Shizuku 裝置路徑見既有文件（`docs/HOOK.md`／`docs/USAGE.md`／`docs/ACCEPTANCE.md`），各通道以文件內標示為準，不以本 notes 升級其狀態。
- JVM／CI 全綠不是 Samsung 端資料安全保證，也不是裝置通過證明。

## 已知 follow-up（尚未修）

- #75：Samsung 冷啟動 pre-DELETE 根因（未防護）。
- #80：opt-in 實機矩陣（LSPosed 跨行程可見性、UI 與相容性）。
- #79／H04 等效能量測、Scope A dialog 實機 UI 驗證：仍 UNMEASURED。

## 安裝注意

- 一般安裝：由 GitHub Release 下載已簽章 `app-release.apk`，先備份並確認備份可還原，再依上方身分辨識結果安裝／升級；並比對 Release 附的 `SHA256SUMS.txt`。無內建匯入／匯出。
- 自建 debug APK 的 id（`io.github.samson910022.galaxydualplus.debug`）與 `module.prop` 的 module id 不一致，是**不同套件**，不保證被 LSPosed 正確載入（已知限制）。
- 需要 Root（KernelSU / Magisk）+ LSPosed 與相容的 Xposed API（102），以及 Samsung Dual Messenger；不同 One UI／Android 版本行為可能不同，未驗證組合視為 UNKNOWN。
