# Unreleased

> 本檔描述**尚未 released** 的變更。
> `v0.1.0-beta.4` 將以標籤 `v0.1.0-beta.4` 發布（合併後推送該標籤才觸發
> release workflow；在此之前該標籤與 GitHub Release 尚不存在，正式 notes 見
> [docs/RELEASE_NOTES_beta4.md](RELEASE_NOTES_beta4.md) 與屆時發布的 GitHub Release）。

- BBC 同意撤回（#80）：使用者按「停用」或關閉開關時，App 在同一次原子 commit 內除 runtime=false 外另遞增同意 epoch；殘留的舊授權與 legacy 分類寫入後不再匹配，下次開啟需重新明確同意。撤回待 hook 行程下次讀到設定（通常需重啟 Hook 行程或重新開機）才在 hook 端生效，不宣稱即時停止；此變更不改變任何既有政策草稿值，不強制已授權安裝重新同意（缺席 epoch 視為 0、向後相容）。仍非 Samsung 冷啟動刪除（#75）防護。

> 提醒：一旦 HEAD 繼續演進，本檔描述的 HEAD 行為**不等於**
> `v0.1.0-beta.4` 將發布的 notes／產物；發布後以該版 notes／實際 artifact 為準，
> 請勿據其判斷目前 HEAD 的行為。
