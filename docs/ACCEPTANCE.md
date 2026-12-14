# ACCEPTANCE — 實機/模擬器驗收矩陣（Phase P29, issue #29）

> 定位：harness（`app/src/androidTest`）只保證
> **編譯通過 + 零真機寫入**；另在 API 29 emulator 上自動執行 instrumented tests
> （`locale-instrumentation`，60 tests／15 test classes；**tested APK byte 未錨定**）。
> 真正的裝置驗收一律走本文件的人工矩陣記錄。
> harness 測試於每次 PR 的 `locale-instrumentation` job（API 29 emulator）自動執行，
> 另於 `workflow_dispatch` 的 `instrumentation-manual` job（API 34 emulator）手動執行（beta.3 為 **SKIPPED**）；
> PR CI 另跑 `:app:assembleDebugAndroidTest`（編譯）作為編譯閘門。

**版本範圍註記（2026-12-15 補錄）**：現行 release 為 `v0.1.0-beta.4`（§1.3，commit `44aef0bc`）。本文 Round-7b 與 §6 中「本版本（beta.3）」係 beta.3（annotated tag → `fc579de3`）當時錨點的歷史表述，僅描述該版；現行 beta.4 同樣無正向實機證據，§2 人工矩陣兩版皆未測（全部 ☐）。表中「本 PR」指 PR #91 審查基線（見 §1），非現行 release。beta.3 的 run／provenance 不得當作 beta.4 驗收；各歷史列的狀態 enum、日期、run 與 ☐ 不因本註記改變。

## Round-7b 範圍收斂（2026-11-23；優先於本文 round-2～6 的合併閘門用語）

> 依最新 Scoped Review，本文所有 N01/D01/E00/F00/G00、N08/D08、N09、D06、D07 及 Scope A 的 UNMEASURED／NOT a pass 列，全部是**風險揭露與後續研究清單**，**不是 PR #74 的合併阻擋項**；唯一合併門檻為 **M1**（風險 UX）與 **M2**（主功能正確性），已於 PR #74（r7b-1..3）實作。下文 round-2～6 的「P0 合併門檻維持開啟／未關閉」用語保留為歷史風險揭露記錄，由本節重新分類。
>
> P0（Samsung system-uid user95 DELETE）是**真實觀察，不是通過／不是已修復**：A/B/C 為負向控制關聯（各臂 App build 不同；`pm install-existing --user 95` 只還原套件存在、不還原 user-95 原有資料；根因未證實；原始私有 log 未由本 reviewer 獨立覆核）。依 round-7b 維護者決策，在 M1/M2 完成並誠實揭露後，**接受為 experimental limitation**——此為發布責任、風險資訊與操作保護的分離，**不是安全宣稱**。**H01–H04**（RepairHintStore durability／`commit(false)`、被拒絕重入的警告 generation、ack 的 SharedPreferences commit on UI、PM IPC／15ms gate／30min sticky／Samsung UI 矩陣）與 **#75**（DAAgent pre-DELETE 研究）為 **follow-ups，非 blocker**。PR #74 的 Round 7b/8 程式與 CI 驗證**未新增實機驗收**；另於 2026-11-23 依持有人授權在已備份裝置完成 A/B/C 破壞性對照（本節 §6，三臂皆清除 user-95 分身與資料，**不是安全通過**），原始私有 log 未由本次 review 獨立覆核；最終 run #45103347110（PR head）與 #45113206916（main merge 後）皆 **SUCCESS**（build／locale-instrumentation 通過，manual emulator matrix **SKIPPED**）——此二者為 **PR #74 歷史 run**，**不用於驗證當時本版本（beta.3）**；當時本版本（beta.3）的 CI 錨點為（現行 beta.4 錨見 §1.3） run **#45228233599**（Android CI，PR head `e5c61f51`，build／locale-instrumentation SUCCESS、manual emulator matrix **SKIPPED**）與 **#45233459919**（Release，tag push（commit = main HEAD `fc579de3`），release／publish SUCCESS；無 manual matrix job）；兩者 tree hash 相同（`33614a81…`），APK SHA256 `98a3ce205c9a8b5a4f6cc6870c7afa9e93731655cc0a3d0f7f7147335a5a1531`，無 tested-byte provenance；JVM／CI 全綠不構成裝置通過。

## 1. 版本錨定（v0.1.0-beta.3；固定錨點，非日後 source 的驗收）

> **免責**：此固定版本錨點僅對應 beta.3（annotated tag → `fc579de3`），**不得當作日後 source 的驗收**；日後 source 須重新建立 provenance（tag／commit／tree／asset digest／tested byte／installed byte 皆須重新錨定）。本節 **beta.3 相關** run／artifact 只描述 beta.3 當時的事實，不隨目前分支 head 變動；表中『本 PR』列另行揭露本次文件審查基線（PR #91 head `6876be77`／run #45326857828）與 Stage C 審查快照（固定標籤；非證據錨定 commit 之後的真正最新 head，不隨後續文件 commit 更新；`991fba60`／run #45442918490），兩者皆已錨定為既成事實。

| 面向 | 狀態 | 證據／限制 |
| --- | --- | --- |
| Release artifact provenance | 已錨定 | annotated tag `v0.1.0-beta.3`（tag object `d71972eb8bc458490b4c38c9b7df0338ecec12f9`）→ commit `fc579de348f21dc3a0ed5f88f7148736805a8119`；release asset `app-release.apk` digest `sha256:98a3ce205c9a8b5a4f6cc6870c7afa9e93731655cc0a3d0f7f7147335a5a1531`（GitHub API metadata，未重新下載 hash binary；非 tested byte） |
| API 29 automated harness（debug） | 已執行 | run #45228233599，event=pull_request，head `e5c61f51a3ad24acfeac45f66df82c71547d595e`，tree `33614a81…`；build success（`apk-debug` artifact 含 `debug/app-debug.apk` 與 `androidTest/debug/app-debug-androidTest.apk`）；locale-instrumentation success（API 29 connectedDebugAndroidTest，`locale-instrumentation-reports` 上傳）；**tested APK／installed APK SHA 未記錄、未核實**；無 `tested-apk-provenance` artifact |
| Release run | 已發布 | run #45233459919，event=push，head `fc579de3…`，tree `33614a81…`；release＋publish success；無 manual matrix job |
| API 34 manual emulator matrix | 未測 | `instrumentation-manual` job SKIPPED（僅 workflow_dispatch 啟用；本 run event=pull_request） |
| Samsung 實機／人工矩陣 | 未測 | 無 beta.3 人工紀錄；§2 全部 ☐ |
| 通道／驗收人／日期 | 未測 | 無畫面「實際：」紀錄 |
| installed APK SHA／install result | 未測 | 無實機安裝；不得與 release digest 混為 tested byte |
| 本 PR（#91，純文件） | 已揭露 | **審查基線** head `6876be77`，run #45326857828，tree `c00fe1db…`（與 beta.3 的 `33614a81…` 不同）；build／locale-instrumentation success、manual skipped。**Stage C 審查快照（固定標籤；非最新 head）** `991fba60dfa850c377853f7c5f59df15d042bb88`，tree `eadd5222ea0df69c13e6812bdf9251ac90e5a7c2`，run #45442918490（event=pull_request，head_branch=docs/honesty-and-acceptance，status=completed，conclusion=success；build／locale-instrumentation SUCCESS、manual emulator matrix SKIPPED）；此 run 已錨定為該審查快照的 CI 事實；**皆為純文件 run，不構成 Samsung 實機通過、無 tested-byte provenance** |
| versionCode / versionName | 4 / 0.1.0-beta.3（beta.3 時與當時 build.gradle.kts 一致；現行 HEAD 為 5 / beta.4，見 §1.3） | beta.3 時與當時 app/build.gradle.kts 一致（現行 HEAD 見 §1.3） |

### 1.1 錨點連結

- [Android CI run #45228233599](https://github.com/samson910022/Dual-your-galaxy/actions/runs/45228233599)
- [Android CI run #45442918490（PR #91 Stage C 審查快照 `991fba60`；固定標籤、非最新 head，純文件 run）](https://github.com/samson910022/Dual-your-galaxy/actions/runs/45442918490)
- [Release run #45233459919](https://github.com/samson910022/Dual-your-galaxy/actions/runs/45233459919)
- [Release tag v0.1.0-beta.3](https://github.com/samson910022/Dual-your-galaxy/releases/tag/v0.1.0-beta.3)
- [Release asset app-release.apk](https://github.com/samson910022/Dual-your-galaxy/releases/download/v0.1.0-beta.3/app-release.apk)（[SHA256SUMS.txt](https://github.com/samson910022/Dual-your-galaxy/releases/download/v0.1.0-beta.3/SHA256SUMS.txt)）

### 1.2 provenance 限制（誠實揭露；完整版，其餘章節為摘要）

- **兩 run 的 head 不同**：Android CI = `e5c61f51a3ad24acfeac45f66df82c71547d595e`；Release = `fc579de348f21dc3a0ed5f88f7148736805a8119`。兩者 tree 相同（`33614a81…`）**僅代表 source tree 一致，不代表 tested byte 或 installed byte 同一**。
- **無 `tested-apk-provenance` artifact**。實際存在的 artifact：`apk-debug`、`locale-instrumentation-reports`、`unit-test-reports`、`lint-reports`、`release-publish`（Release run 的 `unit-test-reports`／`lint-reports` 帶 `-release` 後綴，如 `unit-test-reports-release`、`lint-reports-release`）。
- **測試 APK（androidTest）已產出並用於 API 29 locale-instrumentation**（`apk-debug` 內 `androidTest/debug/app-debug-androidTest.apk`）；其 SHA256／tested-byte provenance **未記錄、未核實**。
- **無 tested-byte provenance**：測試位元組證據必須來自 manual job 的 `tested-apk-provenance` artifact；`apk-debug` 僅為編譯產物，**不是** tested-byte 證據；無 emulator 時由本機 build 取得且須自行記錄 provenance。其餘章節為摘要，完整限制以本節為準。
- build／CI 成功、release asset digest 皆**不是**裝置通過證明；§2 人工矩陣維持全部 ☐，不得留空冒充通過。

### 1.3 v0.1.0-beta.4 provenance（2026-12-11 補錄；2026-12-15 擴充 tree／assets／分 job 明細）

本小節只補 beta.4 的 commit／CI 錨，不更新 §2、§6 的任何 pass／UNMEASURED 狀態；上列 beta.3 錨（`fc579de3`、APK `98a3ce20…`、run `#45228233599`／`#45233459919`）保留為歷史記錄。

| 面向 | 狀態 | 證據／限制 |
| --- | --- | --- |
| 版本錨定 | 已記錄（文件補錄；非 tested/installed-byte 錨定） | `v0.1.0-beta.4`（versionCode `5`），commit `44aef0bc` |
| Source tree | 已記錄（git 核實） | tree `077891b5e2ba8390674adbc69dfbad15062c2d72`（兩 run head 皆 `44aef0bc`） |
| Android CI | SUCCESS（分 job） | run `48467811151`（event=push，head `44aef0bc`）：`build` SUCCESS、`locale-instrumentation` SUCCESS（API 29 automated emulator；**非** Samsung 實機、**非** API 34 manual matrix pass、無 tested-byte provenance）、`Instrumentation (manual emulator matrix)` SKIPPED（僅限此 Android CI run，僅 `workflow_dispatch` 啟用）。此 run 含 JVM 單元測試、lint 與 API 29 instrumentation，非純 JVM、非裝置驗收 |
| Release run | SUCCESS（分 job） | run `48467830204`（event=push，tag `v0.1.0-beta.4`→`44aef0bc`）：`release` SUCCESS、`publish` SUCCESS（含 release 簽章／SHA256SUMS gates）；該 workflow **無** manual emulator matrix／emulator job，不得將 Android CI 的 SKIPPED 套用至此 run |
| Release assets | 已記錄（GitHub API metadata） | GitHub API metadata：`app-release.apk` sha256 `199fd252…62a15e`、`SHA256SUMS.txt` sha256 `d56c95ac…501f`（未下載重 hash；非 tested byte） |
| manual emulator matrix（API 34） | 未測 | 僅 Android CI `48467811151` 的 `Instrumentation (manual emulator matrix)` 為 SKIPPED；Release `48467830204` 無此 job。未測，不得寫成通過 |
| Samsung 實機／人工矩陣 | 未測 | 無 beta.4 正向實機證據；§2 全部 ☐ 維持，BBC 效應仍 experimental／DEVICE-UNVERIFIED |
| tested-byte／installed-byte provenance | 未記錄 | 無 tested-byte 證據；tree／digest 見上列（git tree／GitHub API metadata，未下載重 hash，非 tested byte），不填未核實數字，不得以 CI 結果冒充 |

## 2. 操作矩陣

本矩陣同時適用已錨定的 beta.3（§1）與現行 beta.4（§1.3）：兩版皆無人工矩陣紀錄，下表全部 ☐ 維持；各列「無 beta.3 人工矩陣紀錄」為當時記錄，不代表 beta.4 已測或通過。

| # | 操作 | 預期 | 實際 | 通過 |
| --- | --- | --- | --- | --- |
| C1 | 開確認框後按取消 | pending 清除，零 uninstall，訊息「已取消移除」 | 未測（無 beta.3 人工矩陣紀錄） | ☐ |
| C2 | 開確認框後按返回鍵 | 同 C1（同走 `cancelRemove` 路徑） | 未測（無 beta.3 人工矩陣紀錄；無 back-press 自動化，見 §5） | ☐ |
| R1 | 有 pending 時旋轉 | 對話框重顯，pending 保留，不重送 | 未測（無 beta.3 人工矩陣紀錄） | ☐ |
| R2 | 搜尋輸入後旋轉 | 同一 query 仍顯示 | 未測（無 beta.3 人工矩陣紀錄） | ☐ |
| R3 | 勾選後旋轉 | 同一選取保留 | 未測（無 beta.3 人工矩陣紀錄；Activity 層 partial） | ☐ |
| B1 | 開確認框後退後台再返回 | pending 保留，不自動 confirm，零 uninstall | 未測（無 beta.3 人工矩陣紀錄） | ☐ |
| B2 | 前台連點重新整理 | 不疊加寫入，零 uninstall/install | 未測（無 beta.3 人工矩陣紀錄） | ☐ |
| I1 | 搜尋輸入 + 通道偏好行旋轉後渲染 | 輸入與通道行仍顯示 | 未測（無 beta.3 人工矩陣紀錄） | ☐ |
| W1 | 確認移除（真機專用，需明確授權） | 單次 uninstall，結果釘住 | 未測（未經明確授權，不對真機執行破壞性操作） | ☐ |

## 3. 未測項（誠實揭露）

- LSPosed 通道未在真機驗證（`[待實機驗證]`）。
- §2 人工矩陣（C1/C2/…；未綁定 API 29/34）與 API 34 manual emulator matrix 未跑（automated locale-instrumentation 已執行，見 §1）。
- Samsung 實機人工矩陣（§2 C1/C2/R1/R2/R3/B1/B2/I1/W1）全部未測、☐；通道／驗收人／日期無畫面「實際：」紀錄；installed APK SHA／install result 無實機安裝紀錄。
- Scope A dialog（PreClear warning）從未在裝置上觸發或擷錄；ROOT dialog 未測。
- 512-entry IPC（政策規模 1/50/200/512）與 15ms opt-out gate 的真實 wall-time p50/p95/max、Binder IPC 次數（含 cold process）未量測。
- 30min sticky 到期／fresh DAAgent 行程 failover、政策 TTL 於活躍 user-95 clone 下的降解未測。
- BBC4（`pm path`）／BBC5（並存 `ps`）於 11-18 unified build 皆 UNVERIFIED；11-17 pre-unification 正向觀察僅為歷史，不用於 beta.3（§1）或現行 beta.4（§1.3）驗收。
- 序號／marker 邊界未於 beta.3 或現行 beta.4（§1.3）實機核對；寫後 listing 目標身分核對仍待實機驗證。
- Activity 層 rotation/background 檢查部分自動化（view 存在 + EditText 文字 + 對話框重顯 via `activity_recreate_retainsPendingDialog`）；選取恢復、back-press 仍為手動（見 §5）。
- 任何未執行的列在「實際」填 `未測`，不得留空冒充通過。

## 4. 脫敏聲明

- 本文件與診斷匯出只記錄**已遮蔽可辨識資料**（包名白名單、serial、路徑經遮蔽）。
- 分享前請人工確認無 IMEI / 序號 / 私有路徑 / 帳號外洩。
- 驗收截圖/日誌上傳前同樣先遮蔽，原文確認對話框（含完整包名）僅留本機核對，不得貼入公開 issue。

## 5. Harness 對照（免裝置可跑）

Harness 共 60 個自動化測試（`app/src/androidTest`，16 個檔案 / 15 個 test class：52 個 JUnit4 `@Test` + 8 個 JUnit3 `test*` 方法；`HarnessFakes.kt` 僅提供 fake，不含測試）；與 CI locale-instrumentation 的 60 tests 一致。
其中 `LocaleResourceSelectionTest`（locale-aware remove-confirm 標題/訊息）與 `RemoveConfirmationUiTest`（ack 詳情/busy/替換 + blocked-channel gating）為輔助 harness，未對應單一人工列。
這些測試在每次 PR 的 `locale-instrumentation` job（API 29 emulator）自動執行，
並於 `workflow_dispatch` 的 `instrumentation-manual` job（API 34 emulator）手動執行；
並非僅手動執行。

| 人工列 | 對應 androidTest | 寫入保證 / 備註 |
| --- | --- | --- |
| C1 | `CancelZeroWriteTest`（cancel + cancel 後 confirm）+ `RemoveFlowTest`（NotInstalled/SerialUnavailable） | `FakeHarnessGateway.uninstallCalls == 0` 與 `writeCalls == 0`；C1 另斷言訊息「已取消移除：…」 |
| C2 | （uiautomator 已刻意省略；以 CancelZeroWriteTest cancel 路徑等價） | 等價性由程式碼/文件保證，無 back-press 自動化 |
| R1 | `RotationTest` VM 同實例 pending 保留 / 新實例 fail-closed；Activity `activity_recreate_retainsPendingDialog` 斷言 recreate 後「確認移除分身」對話框仍顯示 | fake 計數 + dialog assertion（對話框重顯已自動化） |
| R2 | `RotationTest`（query retained + Activity EditText 文字恢復） | EditText 文字斷言 |
| R3 | `RotationTest`（同實例選取保留）；Activity 層未自動化（partial） | fake 計數 |
| B1 | `BackgroundReturnTest`（pending 保留 + refresh 零 uninstall）；Activity 背景往返僅渲染（partial） | fake 計數 |
| B2 | `BackgroundReturnTest`（兩次 refresh 零 uninstall/install） | fake 計數；無快速連點自動化 |
| I1 | `InputRestoreTest`（query/選取保留 + Activity EditText 文字 + 通道行）；`activity_recreate_retainsNonDefaultChannelPreference`（ROOT）recreate 後仍顯示 | fake 計數 + EditText 文字 + 通道偏好（含非預設通道 recreate） |
| W1 | `RemoveFlowTest.confirmRemove_success_uninstallsOnce`（VM 半邊：單次 uninstall、結果釘住） | `uninstallCalls == 1`；真機仍須驗 W1 |

## 6. BBC 注入驗收紀錄（2026-11-17 雙裝置 pre-unification；2026-11-18 unified build 部分重驗）

### 6.0 Evidence Matrix（版本化，唯一狀態來源）

> **版本：v1.1（PR #91 建立，2026-11-24；2026-12-15 補 E-B4-RELEASE 與欄頭基準）；最後更新 2026-12-15；本 PR 為唯讀文件審查，所有 `private-only` raw log 未經 reviewer 獨立稽核。**
>
> **本矩陣為 BBC 證據狀態的唯一真相來源（single source of truth）；其餘保留歷史摘要與既有標記的檔案（README／HOOK／TAB7／USAGE／ARCHITECTURE 等）一律以本矩陣為準；既有 ☑/☐ 標記僅為歷史摘要，不得解讀為 beta.3（§1 歷史錨）或現行 beta.4（§1.3）通過；下表各列維持原狀態分類（歷史／負向控制），不得挪用為 beta.4 正向證據。**
>
> 狀態 enum：`POSITIVE-HISTORICAL`／`PARTIAL-POSITIVE`／`UNVERIFIED`／`NEGATIVE-CONFIRMED`／`DESTRUCTIVE-FAIL`／`NOT-TESTED`／`INCONCLUSIVE`／`NEGATIVE-CONTROL ASSOCIATION`。可重查性 enum：`repo-artifact`／`private-only-not-in-repo`／`user-report-only`／`JVM-only`／`CI-only`／`session-only-not-persisted`。每列均標「本 PR 是否獨立稽核：No」。
>
> `NEGATIVE-CONTROL ASSOCIATION` 指跨裝置對比中未觀察到目標刪除之關聯（非同裝置對照臂、非因果證明），與 E-23-ABC 的 `NEGATIVE-CONFIRMED`（同裝置三臂皆觀察到 DELETE）有別。

| ID | Build / source | 日期時間 | 裝置 / ROM | 項目 | 觀察結果 | 狀態(enum) | 可重查性(enum) | 與現行 release（beta.4）的關係 | 限制 / 風險 | 引用 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| E-17-P-S23-BBC1 | pre-unification build（政策 group `galaxydual_policy`；reader 已退役） | 2026-11-17 22:54 | S23 Ultra / One UI 9、Android 17、DAAgent 3.7.00.0 | BBC hook 安裝 | `BBC-HOOK installed=1 (daagent, pid=21472)` | POSITIVE-HISTORICAL | private-only-not-in-repo | 僅歷史；非 beta.4（亦非 beta.3）驗收證據 | raw log 私有、reviewer 未獨立稽核；pid 屬 11-17 歷史 | `s23_bbc_evidence_20261117.log`；本 PR 是否獨立稽核：No |
| E-17-P-S23-BBC2 | pre-unification build | 2026-11-17（空政策基線） | S23 Ultra / One UI 9 | 空政策基線 | `initial load: 0 package(s)`；callback 回傳 Samsung 原始物件（僅回傳物件位元一致） | POSITIVE-HISTORICAL | private-only-not-in-repo | 僅歷史；非 beta.4（亦非 beta.3）驗收證據 | 位元一致僅指回傳物件，不代表裝置行為不變 | `s23_bbc_evidence_20261117.log`；本 PR 是否獨立稽核：No |
| E-17-P-S23-BBC3 | pre-unification build | 2026-11-17 23:01 | S23 Ultra / One UI 9 | 非空政策合併 | `BBC-HOOK merged +1 packages (total 7, pid=21472)`；ChatGPT 出現在清單 | POSITIVE-HISTORICAL | private-only-not-in-repo | 僅歷史；非 beta.4（亦非 beta.3）驗收證據 | raw log 私有、本 PR 未獨立稽核 | `s23_bbc_evidence_20261117.log`；本 PR 是否獨立稽核：No |
| E-17-P-S23-BBC4 | pre-unification build | 2026-11-17 | S23 Ultra / One UI 9 | `pm path --user 95 com.openai.chatgpt` | 回應 base＋split dual APK paths | POSITIVE-HISTORICAL | private-only-not-in-repo | 僅 11-17 歷史；**不得被 11-18 的缺證下修**；非 beta.4（亦非 beta.3）驗收證據 | raw log 私有、本 PR 未獨立稽核；11-17 與 11-18 為不同 build／不同 observations | `s23_bbc_evidence_20261117.log`；本 PR 是否獨立稽核：No |
| E-17-P-S23-BBC5 | pre-unification build | 2026-11-17 | S23 Ultra / One UI 9 | 雙開 launch | 同時 `ps` 見 `u0_a431`＋`u95_a431`；分身 launch | POSITIVE-HISTORICAL | private-only-not-in-repo | 僅 11-17 歷史；**不得被 11-18 的缺證下修**；非 beta.4（亦非 beta.3）驗收證據 | raw log 私有、本 PR 未獨立稽核 | `s23_bbc_evidence_20261117.log`；本 PR 是否獨立稽核：No |
| E-17-P-S23-BBC6 | pre-unification build | 2026-11-17（未執行） | S23 Ultra / One UI 9 | 破壞性 deletion | 未執行；11-17 舊表 ❌ 為 11-18 unified 事件的交叉參照，非 11-17 實測；SSAID 細節另見 E-18-U-S23-BBC6 | NOT-TESTED | private-only-not-in-repo（無 11-17 專屬擷錄；引用檔為 11-18 事件） | 無 11-17 證據可歸屬；11-18 破壞性事件保留於 E-18-U-S23-BBC6 | TAB7 §12 第 9 條明載「pre-unification build 亦未執行」；不得把 11-18 SSAID／卸載細節挪為 11-17；raw log 私有、本 PR 未獨立稽核 | `TAB7_BBC_INJECTION_PLAN.md` §12 第 9 條；`BBC6_SSAID_INCIDENT.md`（11-18 事件，僅供交叉參照）；本 PR 是否獨立稽核：No |
| E-17-P-S7-LIST | pre-unification build（S7） | 2026-11-17 | Tab S7 / One UI 5、Android 13、DAAgent 3.3.00.0 | 清單可見／toggle（union no-op） | `installed=1`（pid 7812／18538／21602）；`merge added 0 packages`；Firefox/Gemini 列可見＋toggle 可操作 | POSITIVE-HISTORICAL | private-only-not-in-repo | 僅歷史；非 beta.4（亦非 beta.3）驗收證據 | **union no-op 非注入生效證明**；raw log 私有；分身安裝另見 E-17-P-S7-DUAL（UNVERIFIED／無持久化 u95 process 證據） | `s4_gate_true_bbc.log`；本 PR 是否獨立稽核：No |
| E-17-P-S7-DUAL | pre-unification build（S7） | 2026-11-17（session） | Tab S7 / One UI 5 | 分身啟動（dual install） | `pm path --user 95` 回 dual paths＋`11_firefox_dual.png` first-run 畫面；**無持久化 `u95_*` process 證據** | UNVERIFIED | session-only-not-persisted | 僅 session；**不得與 S23 並列** | 未持久化、無 `ps` 旁證；不得宣稱 Firefox 已啟動雙開／u0 並存 | `s4_gate_true_bbc.log`；本 PR 是否獨立稽核：No |
| E-18-U-S23-BBC1 | unified build `3e9ccede`／APK `953803c4…` | 2026-11-18 | S23 Ultra / One UI 9 | reader installed | `BBC-HOOK installed=1 (daagent, pid=29265)` | PARTIAL-POSITIVE | private-only-not-in-repo | 僅 11-18 reader 接線部分重驗；非 beta.4（亦非 beta.3）驗收 | raw log 私有、本 PR 未獨立稽核 | `s23_bbc_unified_20261118.log`；本 PR 是否獨立稽核：No |
| E-18-U-S23-BBC2 | unified build `3e9ccede`／APK `953803c4…` | 2026-11-18 | S23 Ultra / One UI 9 | 空政策 callback | `BBC-HOOK callback … (pid=29265)`，不帶 `nonempty`／無 merged 行 | PARTIAL-POSITIVE | private-only-not-in-repo | 僅 11-18 reader 接線部分重驗；非 beta.4（亦非 beta.3）驗收 | raw log 私有、本 PR 未獨立稽核 | `s23_bbc_unified_20261118.log`；本 PR 是否獨立稽核：No |
| E-18-U-S23-BBC3 | unified build `3e9ccede`／APK `953803c4…` | 2026-11-18 | S23 Ultra / One UI 9 | 非空政策 callback＋merged | `(nonempty, pid=1519)`＋`merged +1 packages (total 7, pid=1519)`；截圖 `s23u_02_bbc3.png` | PARTIAL-POSITIVE | private-only-not-in-repo | 僅 11-18 reader 接線部分重驗；非 beta.4（亦非 beta.3）驗收 | raw log＋截圖私有、本 PR 未獨立稽核 | `s23_bbc_unified_20261118.log`；本 PR 是否獨立稽核：No |
| E-18-U-S23-BBC4 | unified build `3e9ccede`／APK `953803c4…` | 2026-11-18 17:56 | S23 Ultra / One UI 9 | `pm path --user 95` | 本機 log 回 dual APK paths，但未入 repo | UNVERIFIED | private-only-not-in-repo | 11-18 UNVERIFIED；非 beta.4（亦非 beta.3）驗收證據 | 本機 log 未入 repo、不可獨立重查 | `s23_bbc_unified_reenable_20261118.log`；本 PR 是否獨立稽核：No |
| E-18-U-S23-BBC5 | unified build `3e9ccede`／APK `953803c4…` | 2026-11-18 17:22:20；22:31 截圖（22:31 為恢復後截圖，非 17:22 啟動旁證） | S23 Ultra / One UI 9 | 分身 launch | `am start --user 95` → pid=3568；22:31 截圖；**無同時 `ps` u95＋u0** | UNVERIFIED | private-only-not-in-repo | 11-18 UNVERIFIED；非 beta.4（亦非 beta.3）驗收證據 | pid 僅 historical note；無並存 process 證據、無持久化 `ps` | `s23_bbc_unified_20261118.log`；本 PR 是否獨立稽核：No |
| E-18-U-S23-BBC6 | unified build `3e9ccede`／APK `953803c4…` | 2026-11-18 | S23 Ultra / One UI 9 | 空政策 deletion／SSAID／恢復 | 卸載分身、SSAID 拒絕；reboot＋toggle 恢復；資料全清 | DESTRUCTIVE-FAIL | private-only-not-in-repo | 歷史事故，非 beta.4（亦非 beta.3）通過項 | 「清空才刪」因果已撤回；raw log 私有 | `BBC6_SSAID_INCIDENT.md`；本 PR 是否獨立稽核：No |
| E-20/21-DELETE | 非空政策冷啟動（11-20／11-21） | 2026-11-20／21 | S23 Ultra / One UI 9 | 系統 DELETE | 非空政策下遭 system uid 刪除 u95 分身；DELETE 早於回調 116–144ms | NEGATIVE-CONFIRMED | private-only-not-in-repo | 負向控制；不解讀為 beta.4（亦非 beta.3）通過 | 觸發機制未證實；raw log 私有、本 PR 未獨立稽核 | `BBC_COLDSTART_DELETE_INCIDENT.md`；本 PR 是否獨立稽核：No |
| E-23-ABC | 11-23 三臂 A/B/C（不同 App build） | 2026-11-23 | S23 Ultra / One UI 9 | 對照臂 DELETE | A/B/C 皆出現 system uid DELETE；A/B 早於回調（−83/−99 ms、−69/−89 ms），C 無回調可比（process-start 代理、低精度 +103 ms）（ASSOCIATION，非因果） | NEGATIVE-CONFIRMED | private-only-not-in-repo | 負向控制關聯，非 beta.4（亦非 beta.3）通過 | 不同 build；prior data 未還原；C 臂非 pure Samsung baseline（其他 LSPosed/framework 修改仍在、scope row 事後還原、soft reboot）；非因果 | `BBC_COLDSTART_DELETE_INCIDENT.md`；本 PR 是否獨立稽核：No |
| E-24-XDEV-TAB7 | 跨裝置對比觀察（build 未錨定至 repo commit；Tab S7 模組為舊版 `v0.0.1`（2026-11-17）、scope `{daagent@0, system@0}` 仍在、Vector 2.2 啟用且 LSPosed 停用） | 2026-11-24 | Tab S7（SM-T870，Android 13／SDK 33／One UI 5／daagent 3.3.00.0）vs S23 Ultra 參照（One UI 9／Android 17／daagent 3.7.x） | 僅目標套件存在基線下 DELETE／SSAID 對比（不主張資料／歷史狀態相同） | 分三臂，不得合併解讀：(1) 冷啟動臂：Tab S7 以 `pm install-existing --user 95 com.openai.chatgpt` 僅建立目標套件存在（installed-state 限定此義，不含 user-95 資料、歷史狀態或完整環境相同）；單次 daagent 冷啟動前後無 `START DELETE PACKAGE`，daLogs 67 列／max_id 200 前後不變、無 `Delete forbidden package` 列、daApps 不變；本模組 hook `installed=1`（pid 21538）且 callback 觸發、`merge added 0`（政策不含目標，僅此義近似 Arm C；與 S23 Arm C 本模組 BBC hook 缺席不同，非同等 control）。(2) 鎖屏 reboot 臂：停在鎖屏、daagent 未啟動、`BOOT_COMPLETED` 路徑未觸發，CE locked 下 DB 無法直接讀取，該臂僅能說「未觀察到 DELETE」（依 logcat／套件狀態），不能證明 reboot 路徑安全；該鎖屏階段 SSAID 未測（`Error type 3`、app 未真正啟動），不得與下述結果合併。(3) 解鎖後補測（單次）：持有人解鎖後單次 `am start --user 95 com.openai.chatgpt/.MainActivity` 成功（pid 10100，`notLaunched/stopped` true→false），SSAID crash／FATAL／ANR 全 0、keymint 正常，DB forbidden/delete/chatgpt 列 0（PRE 69 列／max_id 202 → POST 相同、daLogs delta 0）；此僅為該次單一啟動觀察。 | NEGATIVE-CONTROL ASSOCIATION | private-only-not-in-repo | 非 beta.4 驗收證據；與 S23 的 DELETE 差異僅屬跨裝置／ROM／framework／模組版本差異的關聯，不能歸因，非根因證明、非任何裝置安全結論 | 單一裝置單次對比；冷啟動／鎖屏 reboot／解鎖後 SSAID 三臂須分開，reboot 臂不足、SSAID 僅解鎖後單次觀察；ROM／framework（含 Vector／LSPosed 差異）／模組版本／build 未錨定皆為混淆因素，不宣稱 Root／Shizuku／Knox 狀態是原因；Scope A dialog 仍未觸發（§3 Scope A bullet 與 §6「Scope A dialog（issue #73）」段維持 UNMEASURED）；Scope B（`settings_ssaid.xml` 手改）維持否決，本次僅觀測、未嘗試 SSAID／ABX／keystore 修補 | [#75 冷啟動對比](https://github.com/samson910022/Dual-your-galaxy/issues/75#issuecomment-7116259039)；[#75 解鎖後 SSAID 補測](https://github.com/samson910022/Dual-your-galaxy/issues/75#issuecomment-7128312537)；[#73 SSAID 對比（同一解鎖後補測之摘要，非獨立第二次觀察）](https://github.com/samson910022/Dual-your-galaxy/issues/73#issuecomment-7128313724)；§6.0 `E-23-ABC` 參照；本 PR 是否獨立稽核：No（private-only-not-in-repo，未獨立稽核原始 log） |
| E-B3-HEAD | beta.3 source `fc579de3`／APK `98a3ce20…` | 2026-11-24 review | —（無實機） | BBC effect／tested-byte／manual matrix | 皆 NOT-TESTED／EXPERIMENTAL；CI #45228233599／#45233459919 | NOT-TESTED | CI-only | beta.3 歷史錨（非現行 beta.4）；無實機、無 tested-apk-provenance | build 成功不等於裝置通過 | `docs/ACCEPTANCE.md` §1；本 PR 是否獨立稽核：No |
| E-B4-RELEASE | beta.4 source `44aef0bc`（versionCode `5`；見 §1.3） | 2026-12-15 補錄 | —（無實機） | BBC effect／tested-byte／manual matrix | Android CI `48467811151`：`build`／`locale-instrumentation` SUCCESS、`Instrumentation (manual emulator matrix)` SKIPPED（僅此 Android CI job）；Release `48467830204`：`release`／`publish` SUCCESS（無 manual emulator matrix job）；皆為 CI 結果（Android CI 含 API 29 locale-instrumentation，非純 JVM）；BBC effect／tested-byte 皆 NOT-TESTED | NOT-TESTED | CI-only | 現行 release（beta.4）；無實機、無 tested-apk-provenance；上方 beta.3 列不得挪用為 beta.4 驗收 | CI 成功不等於裝置通過；不填未核實數字 | `docs/ACCEPTANCE.md` §1.3；本 PR 是否獨立稽核：No |
| E-JVM-LOCAL-18 | 本機 orchestrator 記錄（unified tree） | 2026-11-18（orchestrator 記錄） | —（JVM） | 本機 JVM tests／build | 1924 JVM tests 全綠；`assembleDebug` OK | POSITIVE-HISTORICAL | JVM-only | 僅 11-18 本機記錄；非 beta.4（亦非 beta.3）驗收證據 | 未錨定 CI run／commit；**不含 locale-instrumentation**；不證明 hook 安裝／callback／裝置行為；raw log 私有、本 PR 未獨立稽核 | `TAB7_BBC_INJECTION_PLAN.md` §12 第 1 條／Addendum B；本 PR 是否獨立稽核：No |
| E-CI-ANCHORED | beta.3／PR #91 CI（#45228233599／#45233459919；run #45326857828（PR #91 審查基線 head `6876be77`）、run #45442918490（Stage C 審查快照 `991fba60`；固定標籤、非最新 head，tree `eadd5222…`）） | 2026-11-24（§1 錨定 run；Stage C 審查快照 run 已錨定） | API 29 emulator（CI；僅 #45228233599／#45326857828／#45442918490；#45233459919 release／publish run 無 emulator job） | build＋locale-instrumentation（CI，僅上述 PR run） | build＋locale-instrumentation SUCCESS 僅屬 #45228233599／#45326857828／#45442918490；instrumentation-manual SKIPPED 亦僅屬上述 PR run；#45233459919 為 §1 的 release／publish run，無 emulator／manual job，不納入上述 emulator 狀態；無 tested-byte provenance；#45442918490 conclusion=success（Stage C 審查快照純文件 run），manual matrix SKIPPED | POSITIVE-HISTORICAL | CI-only | beta.3／PR #91 CI 錨點（歷史；非現行 beta.4 錨）；非 beta.3 裝置通過，亦非 beta.4 實機通過；Stage C 審查快照 run 亦非 Samsung 實機通過 | CI/emulator only，非 JVM-only、非 beta.3 裝置通過（beta.4 裝置狀態見 E-B4-RELEASE）；無 tested-byte；manual matrix SKIPPED | `docs/ACCEPTANCE.md` §1／§1.1／§1.2；本 PR 是否獨立稽核：No |

> **provenance 聲明（先讀）**：2026-11-17 的 BBC 實測在 **pre-unification build**（BBC 分支；政策 group `galaxydual_policy`）上做；其改變的讀者模型**已不再實作**。unified tree（`unify/bbc-on-main`）已遷移為共享 `dual_policy/extra_whitelist_packages` → `EffectivePolicyCache`（60s TTL 輪詢）→ `BbcInjector.mergeAvailableList`（`BBC_AVAILABLE_APPS_INJECTION=true`；unified tree 自 11-18 起 `NON_EMPTY_POLICY_EFFECTIVE_GATE=false` 封緘不變）。**2026-11-18 已於 S23 Ultra 以 unified build 部分重驗（BBC1–BBC3 正向紀錄；BBC4（`pm path` 17:56 本機 log，未入 repo）／BBC5（17:22:20 啟動，無並存 `ps`）皆 UNVERIFIED；BBC6 破壞性不通過；詳 §6.0／§8.3）。** Samsung BBC6 刪除分身後 SSAID 拒絕；恢復 = 裝置重啟 + Samsung 原生 toggle-on（見 BBC6_SSAID_INCIDENT.md）；BBC6=系統自動卸載分身，資料清除。狀態以 §6.0 矩陣為唯一真相來源；v0.1.0-beta.3 release source（annotated tag → `fc579de3`）之 BBC 效應為 experimental／未實機驗證（「本版本」指 beta.3，僅 §1 歷史錨），下列 11-17/11-18 舊 build 證據不用於驗證 beta.3 或現行 beta.4（§1.3）。 結論補錄如下；2026-11-17 段落作為 reference 保留。

> **2026-11-20/11-21 更新（優先於本文 11-18 結論）**：非空政策下 daagent 冷啟動仍遭 Samsung 以 system uid 刪除 u95 分身，DELETE 早於 BBC 回調 116–144ms，toggle-ON 可恢復但資料全清；11-18「清空才刪」與「回傳位元一致＝零行為變更」不足以描述冷啟動風險。詳 `BBC_COLDSTART_DELETE_INCIDENT.md`、issue #75（issue #75 已於 2026-11-21 更正為非空回調；仍以 BBC_COLDSTART_DELETE_INCIDENT.md 為準）。本節所有 11-18 列（含 BBC6）皆受此更新節制。

> 裝置序列已遮蔽；路徑與截圖留本機。擷錄檔不入 repo（本 PR 未獨立稽核）。

### 8.3 紀錄（S23 Ultra only，unified build）

| 欄位 | 值 |
| --- | --- |
| 驗收日期 | 2026-11-18 |
| source commit | `3e9ccedee504e014b1e37d9e77446a81c4ae41b7`（unified tree，origin/main 7fd25d00 合併後；與 APK 完全一致） |
| APK（本機） | `app/build/outputs/apk/debug/app-debug.apk`（unified build）；sha256=`953803c455cc17f1ad3cde70db8e072b03381c36540a407940ceb0d15f31496f` |
| 版本 | `versionName=0.0.1` `versionCode=1` |
| 裝置 | Galaxy S23 Ultra（SM-S9180，Android 17／One UI 9，DAAgent 3.7.00.0，Zygisk-LSPosed，KernelSU，user 0／95） |
| 政策（裝置本機） | `com.openai.chatgpt`（unified 後重新勾選） |
| 證據檔（本機） | `s23_bbc_unified_20261118.log`（unified 全部 BBC-HOOK 行 + pm path + ps，相對根 `s23ultra/`）；`s23u_01_baseline.png`／`s23u_02_bbc3.png`／`s23u_03_bbc6_cleared.png`／`s23u_04_bbc6_restored.png`（本機私有、不入 repo、本 PR 未獨立稽核） |

| # | 操作 | 預期 | 實際（2026-11-18，unified build） | 歷史觀察／結果 |
| --- | --- | --- | --- | --- |
| BBC1 | daagent 啟動時 BBC hook 安裝 | `BBC-HOOK installed=1 (daagent, pid=…)` | ✅ `BBC-HOOK installed=1 (daagent, pid=29265)`（verbose mirror，force-stop daagent 後首次開頁） | ☑ |
| BBC2 | 空政策 | BBC callback 回傳物件與 Samsung 原始物件位元一致（僅指回傳物件，不代表裝置行為不變；冷啟動刪除見 incident） | ✅ `BBC-HOOK callback getPossibleDualAppPackages (pid=29265)`（不帶 `nonempty`／無 merged 行） | ☑ |
| BBC3 | 勾選政策 app → 重進頁面 | ChatGPT 出現在清單 | ✅ `BBC-HOOK callback getPossibleDualAppPackages (nonempty, pid=1519)`；**`BBC-HOOK merged +1 packages (total 7, pid=1519)`**；頁面截圖 `s23u_02_bbc3.png`（ChatGPT 列出現，可切換） | ☑ |
| BBC4 | 切換 ChatGPT toggle → 等待安裝 | user 95 安裝 dual APK、無重啟需求 | ⚠️ `pm path --user 95 com.openai.chatgpt` 於 2026-11-18 **17:56 的 `s23_bbc_unified_reenable_20261118.log`（本機）** 量測：含 base＋split APK 多行輸出（`# exit=0`）；此 log **未由本 repo 收錄**，不可獨立驗證，僅有裝置端 session 記錄相映；本節不再將之視為可重查證據（E-18-U-S23-BBC4；本 PR 未獨立稽核） | ☐（UNVERIFIED；非通過） |
| BBC5 | launch 分身實例 | 雙開實例啟動、主 profile 並存 | ⚠️ 僅本機私有 session log（不入 repo、本 PR 未獨立稽核）記載 unified build 於 17:21–17:30 確有 u95 分身進程且系統未強制其退出；**session 觀察，無持久化 `ps` 證據；本節沒有同時 `ps` 擷錄 U95 + U0 的證據**；`s23u_05_chatgpt_working.png`（22:31 截圖）顯示分身以第一次啟動歡迎畫面可見，無崩潰；不得稱證據 `u95_a431 pid=10165` — 該 pid 為 user 自陳、未收錄 log；pid=3568 僅 historical note（E-18-U-S23-BBC5） | ☐（UNVERIFIED；非通過） |
| BBC6 | **破壞性卸載（不是回滾）：清空政策／冷啟動 deletion（資料全清）** | **不應發生**：分身遭系統解除安裝／user-95 資料清除（破壞性，不得標 ☑） | **11-18 觀察**：空政策 daagent 冷啟動與 `START DELETE PACKAGE (caller{1000})` 同時出現（11-18 BBC1 pid=29265 政策空；11-17 pre-unification BBC1 pid=21472 政策空）。**因果鏈已撤回**：原主張「空政策 → possible-list 空 → Samsung 刪除」被 2026-11-20/11-21 反證——兩次皆在非空政策（`nonempty` + `merged +1 total 7`）下遭系統 uid 刪除，且 DELETE 早於 BBC 回調 116–144ms；刪除觸發機制未證實（見 `BBC_COLDSTART_DELETE_INCIDENT.md` §5/§8）。**恢復**：toggle-ON 重裝即可（11-20/11-21 免重啟）；11-18 當次另以 `adb reboot` + Samsung「設定→雙開應用」切回 ON，22:30 **使用者回報**正常（`u95_a431 pid=10165` 為口述、未收錄；截圖 `s23u_05_chatgpt_working.png`）；資料全清、無法復原。 | ❌ 不通過、不得標 ☑；BBC6 屬破壞性指令；詳 `BBC6_SSAID_INCIDENT.md` 與 `BBC_COLDSTART_DELETE_INCIDENT.md` §8 |
| BBC7 | Knox／Secure Folder（user 150） | 零觸及、零查詢 | ✅ 全程未查詢 user 150；所有 `pm` 查詢僅 user 0／95 | ☑ |

BBC6 注意事項（unified build）：
- 空政策清除的正規流程是**主畫面「清除草稿」**；編輯器「寫入政策草稿（N）」在 N=0 時被 VM 拒絕（CATALOG_MISSING 分支，目前僅顯示 VM 訊息，無確認對話框）。
- BBC6 不是回滾——是破壞性的系統刪除分身。11-18 觀察到其後伴隨政策清空；但 11-20/11-21 在不清空政策（非空）且冷啟動時亦遭刪除，故「清除政策＝刪除觸發」的因果已撤回，觸發機制未證實。見 `BBC6_SSAID_INCIDENT.md` 與 `BBC_COLDSTART_DELETE_INCIDENT.md` §5/§8。
- **恢復**：toggle-ON 重裝即可；11-18 當次另以裝置 `adb reboot` → Samsung「設定→雙開應用」對目標 app 切回 ON → Samsung 重新安裝；**使用者回報**分身正常（pid 未收錄於 repo 擷錄）；BBC3 merged +1 生效與否亦以使用者回報為準。資料全清、無法復原。
- 觀察到 `PACKAGE_FULLY_REMOVED`（`START DELETE PACKAGE`）伴隨 deletion；恢復用 Samsung 原生 toggle-on 即可（11-20/11-21 免重啟）；不必、也不應嘗試 ABX 修補 ssaid.xml（見 incident）。此為 correlated observation，非觸發因果證明。

### 11-20/11-21 破壞性 fault matrix（誠實揭露；非通過宣稱）

> 本表為 11-20/11-21 事件後補錄的 fault matrix，列出**未對照／未證實**的破壞性路徑；不得解讀為任何一列已通過驗收。

| 情境 | 設計意圖 | 實測／對照狀態 |
| --- | --- | --- |
| `BBC_STICKY_MAX_AGE_MS`（30 分鐘）到期 | fail-closed 回空，停止沿用 last-good，為**有界降解視窗**上限 | 此上限與冷啟動 deletion 無對照證據（DELETE 早於回調 116–144ms 且回調非空，sticky 路徑無對照；見 `BBC_COLDSTART_DELETE_INCIDENT.md` §8.4）；**不是**冷啟動刪除的結構性修正。 |
| daagent 冷啟動（force-stop 後開 DualAppActivity） | BBC 回調應先於任何 deletion 判定 | 11-18/11-20/11-21 皆出現 deletion；11-20/11-21 於**非空政策**（`nonempty` + `merged +1 total 7`）下 DELETE 早於回調 116/144ms；觸發機制未證實，見 incident §2/§8。 |
| LSPosed daemon／root daemon 失去同步（底層 `mMap` 陳舊） | 60s TTL 到期重讀應見新值 | API 102 無跨行程推送；到期重讀的是同一永久快取 `RemotePreferences` 實例，`mMap` 可能仍陳舊，不保證下一次 poll 看到新集合；重啟 hook 行程後才保證。見 `docs/HOOK.md` §1.1、`docs/USAGE.md` 政策 TTL 對照表。 |
| 政策清空／非空冷 deletion 造成 user-95 資料全清 | 清除前 Root probe 列出分身並警示 | 11-18/11-20/11-21 皆發生 deletion 且資料清除；toggle-ON 可重裝但資料無法復原；非可回滾操作。 |
| BBC hot path 於政策規模 1/50/200/512（hook on/off）的量測 | 合併應為有界、線性、不阻塞 DAAgent UI | **UNMEASURED／需裝置 trace**：從未在裝置上量測 `pm.getApplicationInfo` 等 Binder IPC 次數或 DAAgent UI 延遲。`BbcMergeTimingTest` 僅鎖「純內存合併」工作量與 2s 寬鬆上界；once-per-PID stack-trace 捕獲修正僅 JVM 測試覆蓋，真實 IPC 成本未量測。**不得**據此宣稱「50ms 內完成／1/50/200/512 無 ANR」；本列不是通過項。 |
| BBC 版本號 wraparound 重播視窗（~9.22e18 次寫入；`bbcVersionWraparoundReopensReplayWindowDocumentedBbc`） | 版本鍵固定格式、無 epoch；`Good(MAX)`→`Good(1)` 後 high-water 降到 1，中間範圍重播 `Good(500)` 被接受 | **已文件化限制／接受（非通過項）**：需約 9.22e18 次提交寫入才可能達成，實務不可及；未來若加入 epoch 方案，該測試應改為預期 Unknown。見 hook `BbcStickyPolicyTest.bbcVersionWraparoundReopensReplayWindowDocumentedBbc` 與 `EffectivePolicyCache.isBbcVersionWraparound`。本列為已知限制，不是驗收通過。 |

### 11-21／11-22 round-2+3 待實機驗收（UNMEASURED／NOT a pass／不得據此合併）

> **免責框架（先讀）**：本節所有列在產生實機證據前，一律標記為 **UNMEASURED／NOT a pass**；「已文件化」與「JVM／CI 全綠」皆**不是**通過。本輪獨立審查環境未執行 Gradle 裝置測試；2026-11-23 曾在 Samsung 裝置做**唯讀**觀察（未執行任何破壞性臂／冷啟動）。凡涉及分身刪除或 user-95 資料清除的步驟，必須在**明確授權且已備份**的裝置上、由持有人親自執行；未經授權**不得重跑破壞性實驗**（issue #75）。本節不得解讀為圓滿驗收，亦不得據以宣稱 P0 風險已關閉。

| 項目 | 狀態（round 2+3） | 未完成之必要裝置證據 |
| --- | --- | --- |
| N01／D01 P0 冷啟動 DELETE（default BBC） | **UNMEASURED／NOT a pass**；causal 機制未證實；runtime opt-out 非刪除防護；round-3 D02–D07 為 JVM／程式碼修正，未關閉此 P0 合併門檻 | 同基線三臂對照（見下）；trace 系統端 pre-DELETE 決策輸入；DELETE 與 callback 相對時序 |
| N08／D08 BBC hot path 1/50/200/512 | **UNMEASURED／NOT a pass**；`BbcMergeTimingTest` 僅量純內存合併 | wall-time p50/p95/max 與 Binder IPC 次數（含 cold process）；定義有界 fallback 與 measured go/no-go 閾值 |
| N09／D08 sticky 30 分鐘到期／fresh DAAgent 行程 | **UNMEASURED／NOT a pass**；設計為有界降解，非安全保證 | force-stop／重啟／>30 min 持續失敗後，分別觀測 available-list 與 user/profile 資料狀態 |
| D06 gate wall-time | **UNMEASURED／NOT a pass** | 阻塞 provider >200ms 時主線路返回上界（JVM 已證有界）、真實 Binder 延遲、DAAgent UI/ANR 未量測 |
| D08 go/no-go | **UNMEASURED／NOT a pass** | policy 1/50/200/512 p50/p95/max、Binder IPC 次數（含 cold process）、量測門檻定義 |
| D07 version repair | 文件化限制／NOT a pass | Invalid→v1 修復在已接受較高版本的 Hook 行程被單調門控拒收，需重啟 Hook 行程；App save 成功不證明已生效；UNMEASURED |

**N01 必要三臂同基線對照（缺一不可）**：在**同一台已備份且明確授權**的 Samsung 裝置、同一 user-95 app installed-state 起點，分別量測：
- **A 臂｜default BBC**：`BBC_AVAILABLE_APPS_INJECTION=true` 且 runtime gate `dual_policy/bbc_injection_enabled` 維持預設 ON；
- **B 臂｜confirmed-off runtime gate**：`dual_policy/bbc_injection_enabled=false`，且已確認 hook 行程確實讀到新值（RemotePreferences 無跨行程推送，可能需重啟 hook 行程／開機）；
- **C 臂｜Samsung baseline**：未安裝本模組，或本模組完全停用且未注入（Samsung 原生行為）。

每臂皆須記錄：daagent cold-start 後是否出現 `START DELETE PACKAGE`（caller uid）、DELETE 與 `BBC-HOOK callback` 的相對時序與回調是否非空、available-list 內容、分身是否存在、user-95 資料是否存活。**同一 installed-state 基線**是比較前提；無此三臂對照，不得宣稱任一臂安全、亦不得宣稱因果成立。B 臂的「OFF」在 round 2 N06 之後為「最後一次已確認 OFF；後續讀取失敗沿用」，但此語意本身**仍須實機驗證**。

> **round-3 更新（2026-11-22，D01–D08）**：本輪僅完成程式碼／文件修正（D02–D07 為 JVM／控制流程可推導缺陷的修正；D01、D06 裝置面、D08 仍為裝置驗收項目）。**P0 合併門檻（D01＝N01）維持開啟、未關閉**；D02–D07 即使 JVM／CI 全綠，**也不代表任何裝置閘門通過**。D06 的 opt-out gate 讀取雖已有 dedicated bounded executor（JVM 證明 wall-time 上界），真實 Binder 延遲與 DAAgent UI 延遲仍 **UNMEASURED／NOT a pass**；D08 的 512-entry IPC 耗時（1/50/200/512 的 p50/p95/max）、Binder 次數、30 分鐘 sticky 到期與 fresh process fallback 仍 **UNMEASURED／NOT a pass**。三臂同基線對照（default BBC／confirmed-off runtime gate／Samsung baseline）仍是 N01 的必要證據，缺一不得宣稱安全或因果成立。凡涉及分身刪除或 user-95 資料清除的步驟，須在**已備份且明確授權、持有人同意**的裝置上親自執行；未經授權不得重跑破壞性實驗（issue #75）。runtime opt-out **不是**刪除防護。

> **round-4 更新（2026-11-22，E00–E08）**：本輪僅完成 E01–E07 的程式碼／UI 契約修正（E01/E02 政策操作流程、E03 CancellationException 透傳、E04 toggle 的 Unknown→Confirmed UI 恢復、E05 探測失敗對話框生命週期 handle、E06 VM 生產寫入 seam 強制非 null consent、E07 Invalid→v1 需重啟的 UI 提示）；epoch/generation 修復不在本輪範圍。**E00（P0 冷啟動 DELETE）與 E08（512 條目 IPC／15ms 真實 Binder 延遲／sticky 30 分鐘／Scope A dialog）維持 UNMEASURED／NOT a pass，三臂同基線對照要求與備份＋授權前提完全不變**；不得因 E01–E07 的 JVM／UI 修正而宣稱任何裝置閘門通過。E07 的 UI 提示僅為誠實告知（修復可能尚未生效、需重新啟動 Hook 行程後驗證、不代表新政策已套用），不代表跨行程立即生效。**opt-out is NOT a deletion guard**（issue #75）；runtime opt-out 仍非刪除防護。

> **round-5 更新（2026-11-23，F00–F06；更新而非取代 round-2+3+4）**：本輪 F01–F04 僅為 JVM／UI 契約修正（F01 Unknown 警告的重新整理改為權威 `refreshPolicyDraft()` 並 await、盲清正式撤回停用；F02 修復提示 app-scoped 跨 VM 在 Main＋Editor 可見；F03 繼承 `Confirmed(value)` 時同步 CheckBox；F04 VM 對非 null consent 重算移除 delta）。**F00（＝D01/N01 P0 冷啟動 DELETE）與 F06（＝D06 gate 延遲／D08 512-entry IPC／sticky／Scope A dialog）維持 UNMEASURED／NOT a pass**；P0 合併門檻未關閉。**三臂同基線對照（default BBC／confirmed-off runtime gate／Samsung baseline）與備份＋明確授權＋持有人同意前提完全不變**；不得因 JVM／UI 全綠而宣稱任何裝置閘門通過。**opt-out is NOT a deletion guard**（issue #75）。

> **round-6 更新（2026-11-23，G03／G04；更新而非取代 round-2+3+4+5）**：G03 僅下修 SSAID 因果用語（直接存取未發現；間接貢獻未確立亦未排除；根因 UNKNOWN）；G04 僅要求效能／UI／安全驗收門檻維持 **UNMEASURED／NOT a pass**。**F00／F06 與 G00／G04 一律 UNMEASURED／NOT a pass；P0 合併門檻維持開啟**；三臂 A/B/C 僅為重要負向控制關聯，不是安全通過或根因定論。JVM／CI 全綠與破壞性 A/B/C 皆不構成通過；任何涉及分身刪除或 user-95 資料清除的步驟仍須明確授權＋備份＋持有人同意後親自執行（issue #75）。runtime opt-out 不是刪除防護。此輪 G03／G04 部分為純文件誠實性修正（G01／G02 為程式修正），不涉及禁止的 SSAID／Scope B 修改，亦不宣稱任何程式碼修正關閉 P0。

**Scope A dialog（issue #73）**：PreClear warning dialog 從未在裝置上觸發或擷錄，維持 **UNMEASURED／NOT a pass／device verification pending（backup+consent）**。

擷錄指引：
- S23 Ultra：BBC-HOOK 行只出現在 LSPosed verbose mirror：`adb shell su -c 'grep -E "BBC-HOOK|BBC-SPIKE|RemotePreferences" /data/adb/lspd/log/verbose_*.log'`；logcat 僅見 `adb logcat -d -s GalaxyDualHook`（unified build 不再印 `RemotePreferences initial load/updated`，pool/TTL 模式無此行）。
- 擷錄檔命名不含序號，存放於本機裝置證據目錄（私有，不入 repo、本 PR 未獨立稽核）；本節證據欄位僅記檔名。

### 2026-11-23 實機唯讀觀察（F00/F06 仍 UNMEASURED／NOT a pass）

> **誠實框架（先讀）**：本觀察為 round-5 的**唯讀**實機記錄，不是任何驗收通過。持有人於 G0 已備份並授權完整三臂（含破壞性冷啟動 DELETE 重現），但在最終閘門改口「只記錄，停止破壞性臂」；該次唯讀快照中 G1（force-stop ＋ daagent 冷啟動）**從未獲批**、 executor **未執行任何破壞性臂**、三臂 A/B/C 冷啟動對照**未執行**；**同日稍後已另外授權並完成三臂對照，見本節後「2026-11-23 三臂冷啟動對照」小節**。F00／F06 維持 **UNMEASURED／NOT a pass**，P0 合併門檻未關閉；**opt-out 不是刪除防護**（issue #75）。

- 裝置／環境：SM-S9180（S23 Ultra）、Android 17／SDK 37、KernelSU root、LSPosed active。全程僅唯讀 `pm`／`dumpsys`／`ps`／`logcat`／`su -c cat`／`screencap`，另有一次非破壞性的 App 啟動與 About 導航點擊（無寫入／無破壞性臂）；未查詢 user 150、未 force-stop／冷啟動／重開機、未寫政策或 DB；**Scope B `settings_ssaid.xml`／ABX／SSSAID 修補禁止、未嘗試**。
- 政策狀態（LSPosed remote-prefs DB，唯讀）：非空 BBC 政策**已提交**（`dual_policy/extra_whitelist_packages` ＝ `{com.openai.chatgpt}`；另有 `galaxydual_policy/packages`）。執行期閘鍵 `bbc_injection_enabled` **缺席** → 依預設推斷為 **ON**；此為**由持久化狀態推斷，非 UI 確認**（「關於」對話框未抵達，toggle 狀態 UNMEASURED）。
- u95 ChatGPT 分身：4 個 APK 路徑、`installed=true`、`ceDataInode=631837`、`firstInstallTime=2026-11-21 03:37:34`，但**已安裝卻故障**：啟動即崩潰 `IllegalStateException: Ssaid settings not accessible`（`SettingsProvider.generateSsaidLocked`）；持有人回報即使經 Samsung Dual Messenger toggle OFF→ON 重裝仍崩潰。資料大小 **UNMEASURED**（即使 `su -c` 下 `du`／`ls` 仍 Permission denied）。此 SSAID 崩潰與既有 incident 記錄一致，但**不證明亦不關閉 P0 因果問題**；根因位於硬禁止的 SSAID 區，**Scope B 修補禁止、未嘗試**。
- F00（P0 冷啟動 DELETE）：**UNMEASURED** — 無冷啟動、無 DELETE chain／caller uid／時序／分身與資料存活數據。F06：**UNMEASURED** — 無延遲／IPC／sticky／Scope A 量測。三臂同基線對照（default BBC／confirmed-off runtime gate／Samsung baseline）仍是必要證據，缺一不可。
- 證據（**不入 repo**，依本 repo 慣例）：目錄 `/mnt/seagate500g/opencode_tmp/device_evidence/`，共 54 檔（53 檔附 SHA-256 ＋ MANIFEST 自身）、約 81 MiB，含完整 LSPosed verbose log（181 行 BBC）、約 37 MB logcat dump（含崩潰堆疊）、截圖與 DB 快照；完整清單與每檔 SHA-256 見外部 `MANIFEST.md`（本 PR 未獨立稽核），原始記錄為同目錄 `FINAL_device_observation.md`。

#### 觸發場景分析（非根因；信心分級）

> **定位**：以下為觸發場景重建（correlated observation／排除法），**不是根因證明**。SSAID 根因位於 Scope B 硬禁止區，本輪未讀、未修補；本分析亦**不關閉 P0 因果問題**。

- **一句話**：崩潰**事實**為 **CONFIRMED（觀測）**；「崩潰與系統有無自動解除安裝是兩條不同的軸」為**推論（LIKELY）**、非直接量測。觸發為 u95 分身（uid 9510431／`effectiveUid=9510431`）啟動時讀 `android_id`，`SettingsProvider.generateSsaidLocked` 拋 `IllegalStateException: Ssaid settings not accessible`；4/4 次啟動崩潰（01:45:45、01:45:47、01:48:23、01:50:02；pid 7130／7425／8240／9082），u0 本體（pid 13642）正常。此些觀測**不構成** PR 無因果路徑的負向證明；SSAID 崩潰軸與系統 DELETE 軸維持分離。

- **再現場景（preconditions → action → failure）**：
  - 前提：u95 clone 已安裝（4 APK path、`installed=true`、data dir 在、`firstInstallTime=2026-11-21 03:37:34`）；自 11-18 22:25 無 reboot；非空政策 ＋ hook 正常（`installed=1`、nonempty、merged +1）——後兩者與崩潰**無 differential**。
  - 動作：啟動 u95 clone → app 讀 `Settings.Secure.getString(ANDROID_ID)`。
  - 失敗：`SettingsProvider.call → getSecureSetting → getSsaidSettingLocked → generateSsaidLocked(:4653)` 拋錯 → `Force finishing activity` → 崩潰。

- **關鍵對比（直接回答 owner 問題：「過去系統自動解除安裝 → toggle ON 重裝就好；這次沒有自動清除但 app 打不開」）**：
  - **本輪 DELETE 是人為，不是系統自動（CONFIRMED）**：01:49:52 的 `START DELETE PACKAGE … user{95} caller{1000}` 是持有人**手動把 Samsung「雙開應用」開關切 OFF** 造成的，01:49:56 的 `START INSTALL-EXISTING` 是隨後**手動切 ON 重裝**；**不是** Samsung 自動冷啟動對帳。G1／daagent 冷啟動從未核准，本輪**既未觀察到、也未測試、也未反證**系統自動 DELETE，該路徑維持 UNMEASURED（見上 F00）。
  - **與歷史路徑不可直接比較**：owner 問題中「過去系統自動刪 → toggle ON 重裝就好」是**自動清除**路徑；本輪是**人為 DELETE → toggle ON 重裝**，兩者不是同一路徑，不能拿來對照。崩潰在**不同的軸**（SSAID provisioning），且於人為 DELETE＋重裝後仍存在。
  - **就連人為完整 DELETE＋重裝都清不掉（CONFIRMED，log 旁證）**：`01:50:02` 全新 pid 9082 啟動仍崩。這是比「單純 toggle 重裝無效」更強的證據，且**獨立於尚未解決的冷啟動 DELETE 問題**。
  - 歷史「重裝就好」本身也不可靠：11-18 當天 17:55 立即重裝也崩（pid 15625 起），是後來 **reboot ＋ 22:26 toggle** 才恢復（唯一有 artifact 的恢復）；11-20/21「不崩」僅口述、無重裝後 log，而現在崩的正是 11-21 03:37 裝的那個。**reboot 是唯一有 artifact 的恢復要素（LIKELY 相關、因果 UNKNOWN）**；非空政策不是 DELETE 防護（11-20/21 非空仍被刪，DELETE 早於 callback 116–144ms）。
  - 持有人回憶（**UNKNOWN，文件無記錄**）：過去「系統自動移除／關閉 → 再次重 hook → 重開系統雙開開關 → 可正常啟動」的程序中，持有人記得有「重 hook」一步，但無法確認具體操作；該次觀察階段**確定沒有重開機**。repo 事故文件唯一有 device artifact 的恢復要素是 11-18 的 **reboot + toggle ON**；此回憶不作為已證事實，也不改變上述信心分級。
  - **2026-11-23 新增觀察（CONFIRMED，唯讀）**：持有人其後對裝置做**軟重開機**，出現「密碼正確仍無法進桌面」；logcat 顯示 `LockSettingsService.doVerifyCredential → SyntheticPasswordManager.unwrapSyntheticPasswordBlob` 因 `UnrecoverableKeyException`（Keystore code 4）失敗，`com.android.systemui` 連續 4 次 crash，底層 keymint 反覆報 `km_check_key_os_version_patchlevels failed / Failed to deserialize key`。持有人接著做**完整硬重開機**後，u0/u95 皆 `deviceLocked=0`、Launcher 在前景、最近 5000 行 log 無上述 keymint／SSAID／SystemUI crash —— **密碼驗證與桌面恢復（觀察，非根因證明、非永久修復）**。其後持有人明確授權一次**非破壞性**啟動 u95 分身並唯讀抓 log：02:25 啟動後分身進程存活（u95_a431 pid 18230，ELAPSED 00:43）、視窗聚焦於 `com.openai.chatgpt/.MainActivity`，最近 1500 行 log 中 `Ssaid settings not accessible` 計數 **0**（重開前為 4/4 啟動崩潰）——**本次唯讀覆查下 SSAID 崩潰未再現（CONFIRMED 觀察，非永久修復、非根因證明）**。亦**不排除** PR 的間接貢獻；此為單次唯讀覆查，非負向因果證明。持有人明確回報：**11/18 之後的每次成功啟動都是成功觀察**（該些成功案例多無 log 擷錄），故「成功」並非只有這一次；此回報與本次 log 覆查一致，但仍不等於根因或永久性。另 10 分鐘唯讀監控共 80 次取樣：02:24 仍短暫出現 `km_check_key_os_version_patchlevels failed / Failed to deserialize key`，而 02:25 分身啟動成功、02:28 取樣已無該錯誤 —— **keymint 失敗為間歇性，非重開後全部消失**（誠實揭露，不宣稱已根除）。上述再次支持「reboot 是唯一有 artifact 的恢復要素」（支持度提升，因果仍 UNKNOWN）。仍**未執行任何冷啟動 DELETE**，F00 三臂對照維持 UNMEASURED。證據：`/mnt/seagate500g/opencode_tmp/device_evidence/r5_reboot_recovery_record.md`、`r5_ssaid_after_hard_reboot_result.md`、`r5_reboot_monitor.log`（不入 repo）。

- **與 PR #74 關係（直接路徑未發現；間接因果未確立亦未排除）**：就已查證的**直接存取面**：`.kt` 原始碼中 `Settings.Secure`／`SSAID`／`android_id`／`generateSsaid` **0 命中**；LSPosed scope 只含 `system;com.samsung.android.da.daagent`（明確排除 `com.android.settings`）；BBC 只對 daagent 唯讀清單做 union-only append；logcat `avc: denied` **0 命中**。以上僅足以排除直接呼叫／直接修改 SSAID 設定，**不足以排除** Samsung provisioning／clone 生命週期／狀態相依的間接貢獻；SSAID 根因仍 **UNKNOWN**，PR #74 的間接因果貢獻**未確立、亦未排除**，機制未證實。此為證據誠實性降級，非新發現的 hook 缺陷。

- **信心分級表**：

  | 等級 | 項目 |
  | --- | --- |
  | **CONFIRMED（觀測）** | 崩潰觸發（SSAID 讀取失敗／4/4 啟動）／人為完整 DELETE＋重裝後仍崩／01:49:52 DELETE 是人為非系統自動。以上皆為觀測，**不推論 PR 因果** |
  | **未確立／未排除** | PR 無直接 SSAID 存取或 Settings scope（已查證）；間接路徑（Samsung provisioning／clone 生命週期／狀態相依）未觀測、未排除 |
  | **LIKELY** | 壞層在 u95 雙開供給層（排除法＋11-18 dump）／reboot 是恢復要素 |
  | **HYPOTHESIS** | SSAID registry 鍵配置（11-18 dump 理論，未重讀）／Samsung 只對白名單雙開 app 播種 |
  | **UNKNOWN** | 11-21→11-23 狀態變化／現在冷啟動是否 DELETE／SSAID 內部狀態（Scope B 硬禁令，未讀）／PR 對 SSAID 失敗的間接因果貢獻（直接存取未發現；未確立亦未排除） |

- **Hard prohibition 重申**：不提出任何 SSAID／`settings_ssaid.xml`／ABX 修補；不宣稱 P0 根因已證明；opt-out **不是**刪除防護（issue #75）。

> **round-6 G03 語境（2026-11-23）**：本節「與 PR #74 關係」已由「PR 無因果路徑 CONFIRMED」下修為「直接存取未發現；間接貢獻未確立亦未排除；SSAID 根因 UNKNOWN」。崩潰觀測（4/4、重啟後未再現）不等於負向因果證明；系統 DELETE 軸與 SSAID 崩潰軸分開處理。此為證據誠實性修正，非新 hook 缺陷，亦不涉及任何禁止的 SSAID／Scope B 修改。

### 2026-11-23 三臂冷啟動對照（已執行；F00 決策輸入仍 UNMEASURED）

> **定位（先讀）**：本節記錄**已完成**的三臂冷啟動對照結果，是重要的裝置關聯證據，**不是**任何驗收通過。上一節「2026-11-23 實機唯讀觀察」為執行前的唯讀快照，其中「三臂未執行」僅對該次觀察有效，已由本節後續的實際執行取代。不得據此宣稱任何合併閘門通過、或 BBC 預設設定安全；依 round-7b 維護者決策，此風險已作為 experimental limitation 接受揭露；本節不是 pass／安全結論，也不是 PR #74 合併門檻。**opt-out 不是刪除防護**（issue #75）。
>
> 三臂皆在同一台已備份且明確授權的 S23 Ultra（SM-S9180）執行；**Arm B/C 使用本機 `:app:assembleDebug` 於 02:59 安裝的實驗當時 build（commit 未獨立確定；非 PR #74 final head `e102a5ef`，亦非本文件的裝置驗證）**（APK byte grep 見 `bbc_injection_enabled` 執行期開關）；**Arm A（02:44）在此安裝之前，使用的是裝置上較舊的 app build**（該舊 APK 無 gate 開關，見 `latest_build_verification.md`）——此差異如實揭露，起點為同一 user-95 installed-state，由 sole device executor 完成。全程未嘗試 Scope B／SSAID／ABX 修補、未查詢 user 150、未平行 adb、未修改 repo。**三臂使用不同 App build（Arm A 為較舊 build、Arm B/C 為當日 02:59 build）且每臂後以 `pm install-existing --user 95` 還原，只恢復套件存在、不恢復 user-95 原有資料；故三臂並非「相同先前使用者資料」的嚴格對照，僅為 installed-state 起點的負向控制關聯。**

| 臂 | 條件（gate／hook） | 系統 DELETE（`START DELETE PACKAGE`） | BBC 回調／時序 | 結果 |
| --- | --- | --- | --- | --- |
| **A｜BBC ON ＋ 非空注入** | BBC 注入 ON；非空政策注入；gate 鍵缺席 → **預設 ON 推斷**（非 UI 確認） | 02:44:41.255；`pkg{com.openai.chatgpt}, user{95}, caller{1000}` ／ `android.uid.system:1000`；`PACKAGE_FULLY_REMOVED` | `nonempty` ＋ `merged +1 total 7`；D−E=−83 ms、D−C=−99 ms（DELETE 早於回調） | clone 消失、u95 data dir 移除、資料清除 |
| **B｜gate 確認 OFF** | About toggle 點 OFF ＋ DB 鍵 `bbc_injection_enabled=false`；新 daagent pid 4469 無 `nonempty`／無 merged，ChatGPT 不在 available list | 03:04:58.478；同樣 caller／uid／user | callback 空；D−E=−69 ms、D−C=−89 ms（DELETE 早於回調） | clone ＋ 資料清除 |
| **C｜本模組 BBC hook 完全缺席** | 僅移除本模組 2 條 LSPosed scope row；無硬重開機，以 `setprop ctl.restart zygote` 軟重開機套用；新 daagent pid 4523 **零** BBC log 行，framework／其他模組仍正常 | 03:29:30.206；同樣 caller／uid／user | 無 BBC 回調 → D−C 無法計算；D−E 以 process-start 為代理、**低精度**（無 hook 行），僅記 +103 ms 代理值 | clone ＋ 資料清除；available list 僅 Samsung 原生 5 個 app |

**誠實解讀**：
- **強關聯證據（ASSOCIATION，非因果證明）**：Samsung system-uid 的 DELETE 在 BBC 注入 ON、執行期 gate 確認 OFF、以及完全沒有 BBC hook 三種條件下**皆發生**；A/B 臂 DELETE 早於 BBC 回調（D−E/D−C = −83/−99 ms、−69/−89 ms），C 臂**無 BBC 回調可比**（process-start 代理、低精度 +103 ms）。三臂皆為 system-uid DELETE 的**負向控制關聯（ASSOCIATION，非因果）**，支持「刪除決策位於 Samsung `system_server`、與本模組 BBC 注入無關」的推論（issue #75，§6.0 E-23-ABC），並**確認執行期 opt-out 不是刪除防護**。此為 negative-control association，**不是**已完成的安全根因研究，亦不構成任何合併閘門通過。
- **DELETE 前的決策輸入仍 UNMEASURED**：三臂完成本身**不證明** P0 風險已排除、**不證明** BBC 預設設定安全、也不證明根因已定論；adb 無法讀取 `system_server` 內的 pre-DELETE 決策輸入，關聯與時序不等於因果。依 round-7b 維護者決策，此風險已作為 experimental limitation 接受揭露；本節不是 pass／安全結論，也不是 PR #74 合併門檻（不作任何通過或安全性的結論）。
- **F06／其餘未測項仍 UNMEASURED／NOT a pass**：DAAgent UI callback 中 512 次 package-manager 查詢的 p50/p95/max 與 Binder IPC 次數（含 cold process）、15ms opt-out gate 的真實 Binder 延遲、政策 TTL／30 分鐘 sticky 在活躍 user-95 clone 下的 failover、Samsung Scope A warning／ROOT dialog，全部 **UNMEASURED／NOT a pass**；Android CI #334 手動模擬器矩陣略過；PR 最終 run #45103347110 與 main merge 後 #45113206916 皆 SUCCESS（build／locale-instrumentation 通過，manual emulator matrix 仍 **SKIPPED**）——二者為 **PR #74 歷史 run**，非 beta.3 錨點；當時本版本（beta.3）＝v0.1.0-beta.3 release source（annotated tag → `fc579de3`，APK SHA256 `98a3ce205c9a8b5a4f6cc6870c7afa9e93731655cc0a3d0f7f7147335a5a1531`），CI run #45228233599（Android CI／PR head `e5c61f51`：build＋locale-instrumentation SUCCESS、manual emulator matrix SKIPPED）與 #45233459919（Release／tag push（commit = main HEAD `fc579de3`）：release＋publish SUCCESS，無 manual matrix job）為 beta.3 錨點（現行 beta.4 錨見 §1.3／E-B4-RELEASE），無 tested-byte provenance；JVM／CI 全綠不構成裝置通過。2026-11-23 破壞性 A/B/C 對照**不能替代**上述效能／UI／安全測試。

> **M2 版本標記證據註記（round-7b）**：Scoped Review 審查基線 `3e86f9a2daca6f5d2b4c57ba4b2879f3b785cbbf`（PR 最終 head `e102a5ef`；Round 8 僅修正 androidTest；main merge commit `ecf42d7e`）之 BBC 主要效果標為 **EXPERIMENTAL／NOT DEVICE-VERIFIED ON THIS VERSION**（此 Scoped Review 基線與 run #45103347110／#45113206916 皆為 **PR #74 歷史錨點**；**當時本版本（beta.3）＝v0.1.0-beta.3 release source（annotated tag → `fc579de3`），APK SHA256 `98a3ce205c9a8b5a4f6cc6870c7afa9e93731655cc0a3d0f7f7147335a5a1531`，CI run #45228233599（Android CI／PR head `e5c61f51`：build＋locale-instrumentation SUCCESS、manual matrix SKIPPED）／#45233459919（Release／tag push（commit = main HEAD `fc579de3`）：release＋publish SUCCESS，無 manual matrix job），無 tested-byte provenance；BBC 效應同樣為 EXPERIMENTAL／NOT DEVICE-VERIFIED ON THIS VERSION（指當時 beta.3；現行 beta.4 同為 EXPERIMENTAL／DEVICE-UNVERIFIED，見 §1.3）**）。2026-11-17 pre-unification（已退役的 listener reader 模型）與 2026-11-18 unified-build 的正向證據皆早於 r1–r6 各輪，**不用於驗證當時本版本（beta.3）或現行 beta.4**；上列 A/B/C 是關於 Samsung 刪除的**負向控制關聯**，**不是** BBC 主要效果的正向驗證。本文不對一般有效性或資料安全作任何宣稱。

**還原與重開機**：每個破壞性臂後皆以 `pm install-existing --user 95` 還原 baseline；Arm C 後另以 narrow restore 只回補本模組 2 條 scope row（共 19 條，其他模組未動），lspd 重啟 ＋ 軟重開機後 hook 重新生效（新 pid 4219 `installed=1`），clone 健康（SSAID=0）、gate ON、root 保留。**全程未使用硬重開機**（無 `adb reboot`／power cycle）。Scope B／SSAID／ABX 修補從未嘗試。還原僅限套件存在；user-95 資料於各破壞性臂皆已清除且未還原，故不聲稱回到相同 prior-data 基線。

**證據（外部、不入 repo）**：`/mnt/seagate500g/opencode_tmp/device_evidence/r5_v2_coldstart_20261123_024013/` — 關鍵檔：`armA_result.md`／`armA_delete_chain.txt`／`armA_bbc_lines.txt`、`armB_result.md`／`armB2_delete_chain.txt`／`armB2_bbc_lines.txt`、`armC_result.md`／`armC_11_delete_chain.txt`／`armC_11_bbc_lines.txt`／`armC_restore_record.md`／`armC_20_bbc_lines.txt`／`armC_16_final.db`、`latest_build_verification.md`、`gate_log.md`；authorization／scope／soft-reboot 授權檔亦在該目錄。原始 logcat／verbose log／截圖／DB 快照留該目錄，依慣例不入 repo、本 PR 未獨立稽核。

### 2026-11-17 紀錄（pre-unification build，reference）

provenance：pre-unification build 之 BBC 實測——政策 group `galaxydual_policy`、RemotePreferences listener push 模型；其合併演算法與 unified 逐字等價，故實證兩者成果可相互對照（但不得挪用為 unified 的通過證明）。

> 裝置序列已遮蔽；路徑與截圖留本機。

| 欄位 | 值 |
| --- | --- |
| 驗收日期 | 2026-11-17（pre-unification build） |
| 版本 | `versionName=0.0.1` `versionCode=1`（pre-unification build） |
| 裝置 1 | Tab S7（SM-T870，Android 13／One UI 5，DAAgent 3.3.00.0，LSPosed（Vector v2.2 API 102），user 0／95） |
| 裝置 2 | S23 Ultra（SM-S9180，Android 17／One UI 9，DAAgent 3.7.00.0，Zygisk-LSPosed，KernelSU，user 0／95） |
| 政策（裝置本機） | 裝置 2：`com.openai.chatgpt`；裝置 1：`com.shopee.tw`／`org.mozilla.firefox`／`com.google.android.apps.bard`（Gemini） |
| 證據檔 | `s23_bbc_evidence_20261117.log`（S23）；`s4_gate_true_bbc.log`（Tab S7）；`s3_boot.txt:8`（Tab S7 政策空基線） |

> **全表為 2026-11-17 pre-unification 舊 build 歷史紀錄，僅供溯源**：☑ 僅表示該次歷史觀察，**不用於驗證 v0.1.0-beta.3 release source（annotated tag → `fc579de3`）**；目前（現行 beta.4）BBC 效應為 experimental／未實機驗證。**BBC4/BBC5 的 ☑ 僅代表 11-17 pre-unification 歷史觀察；11-18 unified 的 BBC4/BBC5 另列為 UNVERIFIED（見 §8.3／§6.0）；兩者皆非 beta.3 或 beta.4 通過。** 狀態以 §6.0 矩陣為唯一真相來源。

| # | 操作 | 實際（裝置 2 ／ 裝置 1） | 歷史觀察／結果 |
| --- | --- | --- | --- |
| BBC1 | BBC hook 安裝 | ✅ 2：`installed=1 (pid=21472)`（verbose mirror）；✅ 1：`installed=1 (pid=7812／18538／21602)`（logcat） | ☑（11-17 歷史觀察；raw log 私有、本 PR 未獨立稽核） |
| BBC2 | 政策空 | ✅ 2：`initial load: 0 package(s)` 基線；✅ 1：`s3_boot.txt:8` | ☑（11-17 歷史觀察；raw log 私有、本 PR 未獨立稽核） |
| BBC3 | 勾選→重進頁 | ✅ 2：`merged +1 packages (total 7, pid=21472)`、ChatGPT 出現；✅ 1：`merge added 0 packages (policy=3:…)`（Firefox/Bard 已在 Samsung 執行期白名單 → union no-op，非失敗） | ☑（11-17 歷史觀察；raw log 私有、本 PR 未獨立稽核） |
| BBC4 | 切換→安裝 | ✅ 2：`pm path --user 95 com.openai.chatgpt` 回應 dual APK paths | ☑（11-17 歷史觀察；raw log 私有、本 PR 未獨立稽核） |
| BBC5 | launch 分身 | ✅ 2：`ps` 同時見 u0_a431＋u95_a431 | ☑（11-17 歷史觀察；raw log 私有、本 PR 未獨立稽核） |
| BBC6 | 破壞性卸載（不是回滾） | 11-17 未執行；❌ 不得通過（11-18 unified 事件見 BBC6_SSAID_INCIDENT.md／E-18-U-S23-BBC6） | 11-17 pre-unification：NOT-TESTED（未執行，見 TAB7 §12 第 9 條／E-17-P-S23-BBC6）；11-18 unified：DESTRUCTIVE-FAIL（E-18-U-S23-BBC6）；皆非 beta.3 或 beta.4 通過項 |
| BBC7 | Knox／Secure Folder（user 150） | ✅ 全程未查詢 user 150；`pm` 僅查 user 0／95 | ☑（11-17 歷史觀察；raw log 私有、本 PR 未獨立稽核） |

附記（2026-11-17，因未持久化故更正）：Tab S7 之 Firefox 雙開 session 觀察存在（`pm path --user 95` 回應 dual APK paths 見於當次 session；`screencap 11_firefox_dual.png` 為 Firefox first-run 畫面），**但未持久化為檔案：無 `u95_a306` 或任何 u95_* 進程持久證據，不得宣稱 Firefox 已啟動雙開／u0 並存**（E-17-P-S7-DUAL；本 PR 未獨立稽核）；BBC 注入不觸及 mutation 面（清單可見性）；安裝路徑永不掛勾。

殘餘未測（誠實揭露）：
- user 95 若由 ROM 指到其他 id，需以 `ps`/uid 前綴確認，勿假設 95。
- 連續 2 次重開機 + `logcat -b crash | grep -i galaxydual` 空 → 未測。
- BBC6 unified build 已測（2026-11-18，見上——結果為分身被卸載且 app 無法啟動）；11-17 pre-unification 未執行，見 E-17-P-S23-BBC6＝NOT-TESTED。
