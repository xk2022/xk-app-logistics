# 005 瀏覽器工具執行前覆核

2026-12-03。第二位工程代理採唯讀方式查核本目錄、前端實際元件、隔離 HTTP 契約與 Migration 欄位；未執行瀏覽器或資料庫測試。以下皆在首次 live 瀏覽器執行前修正。

| 查核發現 | 修正及驗證範圍 |
| --- | --- |
| 隱私收據原先只檢查 lexical 路徑與 `exists()`，dangling output symlink 或 ancestor symlink 可能越界 | 拒絕收據及所有 ancestor symlink；最終寫入使用 `O_EXCL`、`O_NOFOLLOW`、0600 及 fsync。兩種越界情境有獨立工具測試 |
| `/content` 先排除 binary，導致實際照片拒絕 JSON 不會擷取 | 先判斷 HTTP 錯誤，再排除成功 binary；成功實際位元組仍獨立保存 SHA-256。跨司機 fetch 先消耗原始拒絕 body 才關閉 context |
| psql timeout／啟動失敗可能在寫入 command receipt 前拋出，遺失失敗的原始輸出 | 使用自己建立的 Popen 子程序；timeout 後只終止該 psql，保存實際 partial stdout/stderr、真實子程序 Exit Code 與 timeout outcome。未啟動明列 `NOT_STARTED`／null child Exit，不捏造子程序輸出。衍生 SQL／輸出／收據檔亦採逐檔 symlink 拒絕、`O_EXCL`／`O_NOFOLLOW`、0600 及 fsync，不覆寫既有證據 |
| 原 CSRF 案例未先建立可撤銷的照片預覽與未提交選照 | 新增真實私人照片讀取／blob 預覽及已讀取未提交照片；403 與觀察到 401 後核對 blob URL 已失效，重新驗證後未保留舊選照。這是待執行的驗收覆蓋，非已通過的 runtime 宣告 |
| 只解碼第一個內嵌 ZIP，遇到額外編碼 payload 會有未查核區段 | 固定 Playwright 格式要求剛好一個原始 archive；多個 archive 明確拒絕，另有工具測試 |

修正前的未追蹤檔案沒有保存完整 byte snapshot；本紀錄只保存當時的獨立靜態發現與修正，不重建或宣稱持有原始舊版本，不宣稱曾對舊版本執行 exploit。

`test_report_privacy.py` 首次實際執行為 **9 PASS、0 FAIL、0 NOT RUN**，外層 Exit Code 0。八個刻意不安全的「非運作合成工具輸入」各產生並保留原始 guard Exit Code 1；一個乾淨輸入產生 Exit Code 0。工具測試查核原始報告雜湊沒有被遮蔽或修改。這些不是 HTTP 案例、真正帳密掃描或 `SCANNER_PASS`，亦不替代 live 批次對實際測試憑證的完整位元組查核。

原始命令與 stdout/stderr 收據標籤：`browser005-privacy-guard-unit`，UTC 起始 `2026-12-03T15:28:42.246602Z`。live 瀏覽器、真實 PostgreSQL、跨 JVM 與實際憑證查核結果，以工程管理者另外保存的原始批次及最終報告為準。
