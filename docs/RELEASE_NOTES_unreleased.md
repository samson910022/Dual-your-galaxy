# Unreleased

> 本檔描述**尚未 released** 的變更。
> `v0.1.0-beta.4` 已以標籤 `v0.1.0-beta.4` 發布（commit `44aef0bc`，versionCode `5`；正式 notes 見 [docs/RELEASE_NOTES_beta4.md](RELEASE_NOTES_beta4.md)）。本檔其後僅記錄尚未 released 的變更。
>
> - 文件小修（PR #94，分支 `docs/issue-triage-20261211`，2026-12-11 起、2026-12-15 複審修正）：README／HOOK／USAGE／ACCEPTANCE 的 beta.4 版本錨、#65／#66 已修狀態、beta.4 provenance 小節、Tab S7 負向控制關聯列與 RELEASE_NOTES_beta4 措辭釐清（§6.0 基準歷史化、#65 span 限定、CI 分 job 歸因）；無行為變更。
> - 待辦（合併後）：將修正後 RELEASE_NOTES_beta4 同步至已發布 GitHub Release `v0.1.0-beta.4` body（僅改 body，不重打 tag／不重發 APK／不更改 digest）。

- BBC 同意撤回（#80）：使用者按「停用」或關閉開關時，App 在同一次原子 commit 內除 runtime=false 外另遞增同意 epoch；殘留的舊授權與 legacy 分類寫入後不再匹配，下次開啟需重新明確同意。撤回待 hook 行程下次讀到設定（通常需重啟 Hook 行程或重新開機）才在 hook 端生效，不宣稱即時停止；此變更不改變任何既有政策草稿值，不強制已授權安裝重新同意（缺席 epoch 視為 0、向後相容）。仍非 Samsung 冷啟動刪除（#75）防護。

> 提醒：一旦 HEAD 繼續演進，本檔描述的 HEAD 行為**不等於**
> `v0.1.0-beta.4` 已發布的 notes／產物；發布後以該版 notes／實際 artifact 為準，
> 請勿據其判斷目前 HEAD 的行為。
