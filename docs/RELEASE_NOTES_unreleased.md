# Unreleased

> 本檔描述**尚未 released** 的變更。
> `v0.1.0-beta.4` 已發布（標籤指向 `44aef0bc`，即 PR #96 base）；本檔描述其後的
> 未發布變更，最終版本號以待後續 version-bump PR 為準，勿將本條目視為 beta.4
> release asset 行為，正式 notes 見
> [docs/RELEASE_NOTES_beta4.md](RELEASE_NOTES_beta4.md) 與該版 GitHub Release。
>
> - 文件小修（PR #94，分支 `docs/issue-triage-20261211`，2026-12-11 起、2026-12-15 複審修正）：README／HOOK／USAGE／ACCEPTANCE 的 beta.4 版本錨、#65／#66 已修狀態、beta.4 provenance 小節、Tab S7 負向控制關聯列與 RELEASE_NOTES_beta4 措辭釐清（§6.0 基準歷史化、#65 span 限定、CI 分 job 歸因）；無行為變更。
> - 待辦（合併後）：將修正後 RELEASE_NOTES_beta4 同步至已發布 GitHub Release `v0.1.0-beta.4` body（僅改 body，不重打 tag／不重發 APK／不更改 digest）。

- BBC 同意撤回（#80）：使用者按「停用」或關閉開關時，App 在同一次原子 commit 內除 runtime=false 外另遞增同意 epoch（恆寫 `granted=next-1`）；殘留的舊授權與 legacy 分類寫入後不再匹配。同行程 OFF 後下一次 ON 即要求重新同意；跨行程待權威同步確認不匹配後亦然。撤回待 hook 行程以新快取重新讀取設定（行程重啟／開機／daemon 重建）才在 hook 端生效，不宣稱即時停止；此變更不改變任何既有政策草稿值，不強制既有安裝重新同意（雙鍵皆缺席視為 `0/0` 匹配，僅一鍵缺席時另一鍵與 `0` 比較，向後相容）。仍非 Samsung 冷啟動刪除（#75）防護。更新 App 與 Hook 須同版並重啟 Hook 行程：舊 Hook 忽略 epoch 鍵，runtime=false 仍可阻擋（待快取刷新），但再次開啟時舊授權可能復活，混搭不保證撤回防復活。毀損恢復：current 負數經 OFF reset 為 `(0,-1)` 後再明確 grant 以 `(0,0)` 兩步復原（不靜默相等）；granted 單鍵毀損由 grant 覆寫治癒；current 錯型別無 App 內復原，清 `dual_policy` remote prefs 程序未驗證、可能遺失草稿。（#80 撤回子項；#80/#75 維持 OPEN）

> 提醒：一旦 HEAD 繼續演進，本檔描述的 HEAD 行為**不等於**
> 已發布的 `v0.1.0-beta.4` notes／產物；beta.4 以該版 notes／實際 artifact 為準，
> 請勿據其判斷目前 HEAD 的行為。
