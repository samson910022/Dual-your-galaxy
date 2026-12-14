# Lint Baseline 治理（PR #97）

本文件記錄三個 module 的 lint baseline 治理規則。原則一句話：baseline 只「凍結」
既存 findings，不宣稱已修復；新問題必須先修，例外才可進 baseline。

## 覆蓋範圍

- `app`、`core`、`hook` 三個 module 皆設定 `lint { baseline = file("lint-baseline.xml"); warningsAsErrors = true }`。
- AGP 8.5.2 的 `./gradlew lint` 只分析預設（debug）variant：`:lintDebug` 含
  `debugAndroidTest`／`debugUnitTest` 分析；**`lintRelease` 不在覆蓋範圍**，
  baseline 不保證 release-only 路徑。
- CI 的 `android.yml`、`release.yml` 跑同一個 `./gradlew lint`。`android.yml`
  第一階段的 `generateDebugLintModel` 只是暖身（warm-up）相依、不是 lint 本身。

## 計數口徑

- 處理既存 findings 共 **92** 項：56 項 baseline 條目（app 51，含 1 項
  warning 分級的 `QueryAllPackagesPermission`；core 1；hook 4）＋ 36 項版本通知
  在 `app/lint.xml` 窄範圍 ignore（見下節）＝ 92（原始 112 − PR #97 已修 20）。
- app 報告中的「0 errors, 0 warnings (50 errors, 1 warning filtered by baseline …)」
  只表示沒有未凍結的 finding 存活，**不等於全部已修**；在 baseline 內者仍是
  未修的既存問題。

## 版本 metadata 波動（36 項）

- baseline 精確比對完整訊息（id＋message＋path）。`GradleDependency`（30）與
  `AndroidGradlePluginVersion`（6）的訊息內嵌外部建議版號
  （如 "is available: 9.5.3"），外部一旦發佈新版，訊息字串改變、baseline 對不齊，
  在 `warningsAsErrors` 下會讓未改動的程式碼在 CI 失敗（本機 lint 已出現
  baseline "not found" 實證）。
- 處理方式：這兩個資訊性 check 在 `app/lint.xml` 以
  `<ignore path="../gradle/libs.versions.toml" />` 對版本目錄路徑 ignore
  （不帶全域停用設定，detectors 在其他路徑仍啟用）。移除全域停用設定後重新
  驗證：`./gradlew :app:lintDebug` 仍成功，HTML 報告不再把此二類列入
  「Disabled Checks」，且版本目錄通知仍被抑制（app 為
  `0 errors, 0 warnings (50 errors, 1 warning filtered by baseline …)`）；此結果
  正面證明該路徑範圍與版本目錄相符。**不是已修復**，是窄範圍忽略。
- 規則：永不把這 36 項加回 baseline、永不 wholesale-regenerate baseline。
  這兩類通知不由任何閘門浮現，只有在刻意進行 toolchain／catalog 升級檢視
  時才會一併檢視（可見度僅發生於該次升級檢視）。
- 此 app-only 處理依賴目前 AGP 8.5.2 的行為：core／hook 目前不產生 catalog
  通知且無 `lint.xml`；若未來 AGP 讓 library modules 也報告此類通知，屆時
  必須再決定 core／hook 的處理方式。

## transform-hash 路徑（ObsoleteLintCustomCheck）

- app、hook 各有 1 項 `ObsoleteLintCustomCheck` baseline，路徑指向
  `$GRADLE_USER_HOME/caches/transforms-4/<hash>/…/lint.jar`（libxposed lint jar）。
- lint 會正規化 Gradle cache 路徑（similar-path 比對）；libxposed 座標不變時
  hash 預期穩定，**不預期必然失敗**。若真出現 mismatch，先確認不是新程式碼問題，
  再只更新這兩項條目。
- CI #397 是 cache-restored（`GRADLE_BUILD_ACTION_CACHE_RESTORED: true`）的執行，
  不是 cold-cache 證明；cold cache 目前僅本機已驗證，如需證明須另做
  `cache: false` 探針。

## severity 例外

- 恰好一個降為 warning 的 severity 例外：`app/lint.xml` 的 `QueryAllPackagesPermission` 設為
  `warning`（理由見該檔註解：套件列舉是核心功能、sideload 非 Play），且該項
  本身已列入 `app/lint-baseline.xml`。
- 新增任何降級都必須寫明理由並經 review；不得悄悄編輯 `lint.xml` 擴大例外。

## 更新／移除規則（ratchet）

- 修掉一項 finding → 從 baseline 刪正好一項並重新計數，逐步縮減；不得
  wholesale-regenerate 來掩蓋。
- 若確有必要 regeneration，必須在 PR 列出新舊差異與理由。
- 新 finding 先修；只有在同一變更附 reviewed 理由時才可加入 baseline。
- 已延後項目（toolchain 升級、Typography 文案、`UseTomlInstead` 的 catalog
  統一、上游 libxposed、`PluralsCandidate` (15)、`IconLauncherShape` (4)、
  `ObsoleteSdkInt` (1)、`UnusedResources` (1) 等）列為 follow-up；
  「在 baseline 內」≠「已修」。
- 手動探針：暫時在 `values` 新增一個未列入 baseline 的新字串資源 →
  `./gradlew :app:lintDebug` 必須非零結束 → 移除探針並確認該檔無 diff。
  （實測：孤立未引用字串觸發 `UnusedResources` 等未凍結 finding；
  `TypographyDashes` 類觸發需配合有引用的資源。）正向控制：已在 baseline
  內的訊息仍應通過（完整 lint 綠燈即此控制）。
- 可執行 ratchet：`scripts/check-lint-baseline.py`（自測
  `scripts/check-lint-baseline.test.sh`，於 `android.yml`／`release.yml` 的
  CI 執行）釘選三個 module baseline 的 issue id multiset 與總數（56 項
  baselined）、禁止 `GradleDependency`／`AndroidGradlePluginVersion` 進入
  baseline，並釘選 `app/lint.xml` 僅 `QueryAllPackagesPermission` 一項
  warning severity 例外（且無 element children）、兩項版本 check 各恰有
  一個 `<ignore path="../gradle/libs.versions.toml"/>` child（無 `regexp`
  屬性，36 項版本通知），且 `app/lint.xml` 恰含三個釘選 issue
  （`QueryAllPackagesPermission`、`AndroidGradlePluginVersion`、
  `GradleDependency` 各一）；任何漂移須經 review 並同步更新本文件計數，
  不得以 wholesale-regenerate 滿足 ratchet。

## 備份規則交叉引用

備份 XML 以結構 fail-closed 並由 `BackupRulesStructureTest` 釘選（見兩份 backup
XML 檔頭註解）；當 `targetSdk` 達到 Android 16 QPR2（API 36.1）時，須重新評估是否新增 `<cross-platform-transfer>`（並同步更新兩區段釘選測試）。

## PrivateApi suppression

`DualHook` lazy property 上的 `@delegate:SuppressLint("PrivateApi")` 是刻意
的 hidden-API 反射抑制，Kotlin／AGP 升級後必須重驗其仍生效。
