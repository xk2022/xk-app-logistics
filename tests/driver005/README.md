# 005 隔離瀏覽器驗收

本目錄只使用 `NON_FORMAL_005` 隔離入口 `/__005__/`、真實後端與專用 PostgreSQL 17.12。正常產品、Showcase 與既有 D06 DRIVER 拒絕策略維持原狀。正式啟用、照片 Provider 與客戶讀取政策仍為 **BLOCKED**。

測試原始碼不代表測試已執行。實際結果以各次新建的私有命令收據、原始 Playwright JSON/HTML 與資料庫證據為準；失敗批次不得覆寫。Pixel7 專案是 Chromium 手機瀏覽器模擬，並非實體手機或客戶驗收。

## 必要前置

- 工程管理已結案 004D-06 並授權 005。
- 鎖定相依與 Chromium 已由執行管理者備妥；本設定不安裝套件、不自動啟動服務、不觸發 CI。
- 專用 native PostgreSQL、`Driver005E2eApplication` 與同源 loopback HTTPS 代理已啟動。Java fixture builder 僅信任明確指定的本機 PEM；不可降低 Session Cookie、CSRF 或正常產品安全設定。
- `Driver005BrowserFixture` 已透過實際 CRM/FMS/TOM、隔離 D05 與 005 API 建立合成資料。補件 cohort 的待補件請求是明確標記的預先存在合成事實，不代表實作 006 核准操作。
- `/tmp/xk-lg-prd-005-owned/` 為 0700；下列私有輸入為 0600，不能放入 Git、測試報告或交付封存。

`initialize-owned-tls.py` 只在新建私有目錄產生三日、RSA 2048、SAN 僅 localhost／127.0.0.1 的憑證，不覆寫既有憑證。`serve-owned-gateway.mjs` 只綁定 `127.0.0.1:8444`，讀取 `frontend/dist-driver-acceptance` 的明確建置來源清單，僅服務 `/__005__/`；`/api` 串流至 `127.0.0.1:18085`，移除使用者傳入的 forwarding 標頭後設定受控 HTTPS／Host。它不提供其他建置的 fallback、不改寫成功／拒絕回應，也不停止既有 listener。私有 PEM 以 `LG_005_TRUST_CERT`／`LG_005_TLS_KEY` 傳入；執行只限明確授權的本機驗收。

私有輸入包括 `source.env`、`browser-fixture.json`、`generated-it-credentials.jsonl`、`browser-secret-inventory.jsonl` 及各專案的 `browser-restart-*.json`。其中保留測試用帳密、實際 Session/CSRF/冪等鍵及重啟前原始請求，僅供執行與逐位元隱私檢查。不得列印內容或將其當作公開範例。

## 執行介面

在 Repo 根目錄，透過私有證據命令記錄器執行 Playwright。每次 `LG_005_BROWSER_OUTPUT` 必須是 `/workspace/artifacts/lg-prd-005-private/` 下新的空目錄；設定拒絕 CI、非 loopback HTTPS、符號連結及已存在的批次內容。

| 變數 | 用途 |
| --- | --- |
| `LG_005_BROWSER_BASE_URL` | 同源 loopback HTTPS；預設 `https://localhost:8444` |
| `LG_005_BROWSER_OUTPUT` | 必填，新建且受控的原始批次目錄 |
| `LG_005_BROWSER_FIXTURE_PATH` | 預設私有 `browser-fixture.json`，含兩專案各三組獨立 cohort |
| `LG_005_BROWSER_PHASE` | `main`（預設）、`restart` 或 `report` |
| `LG_005_BROWSER_HANDOFF_PREFIX` | 私有原始提交交接檔前綴；重新建立 cohort 時必須另用新前綴 |

命令入口為 `playwright test --config tests/driver005/playwright.config.ts`。執行管理者須用 `/workspace/artifacts/lg-prd-005-private/run-engineering-command.py` 保存實際命令、stdout、stderr、Exit Code 與工具版本；不在本文件填入未執行結果。

`main` 共四個案例（桌面與 Pixel7 模擬各兩個）：

1. 本人接單、出發照片、出發、途中、抵達照片、抵達與完成提交。照片首次請求由真實後端成功提交後才中斷回應；明確點擊重試須保留相同內容、原冪等鍵及原收據。實際 Chromium 傳輸限速用來觀察真實 XHR 位元組進度。提交後保持待主管確認，資料庫查核三項／兩項資源仍占用，沒有 V13 完成、管理確認或訂單結案。ADMIN、DISPATCHER、其他司機的伺服器拒絕另行核對。
2. 真實 CSRF 拒絕後清除私有畫面與檔案、重新驗證僅讀取；另一筆實際命令造成過期版本時拒絕並要求明確採用新狀態；真實登出使 Session 失效。補件保留原異常及歷史，且不能解除異常或提交完成。

`restart` 另有兩個案例。**執行前必須由管理者真正停止並重新啟動同一專用後端 JVM**，保留舊／新 PID、啟動識別、私有儲存根與資料庫未重建的原始收據。案例從私有原始交接檔登入、重讀照片實際位元組、以原內容／原鍵取得原提交收據，並比對資料庫雜湊及筆數。僅執行這兩個案例不構成 JVM 重啟證據；若未實際重啟，該覆蓋必須列 **NOT RUN**。

`report` 另有兩個案例，使用尚未執行的獨立 normal cohort，完成接單至抵達，再透過實際異常表單上傳及明確選照、準備與確認回報。核對新建 `OPEN`／版本 0、原原因、伺服器時間、照片與稽核綁定，以及前端完成按鈕及後端提交均被阻擋。此階段不重跑已通過的原 normal／restart 案例，也不操作管理員解除。

## 原始證據與發布守衛

每案保存允許的五欄 005 JSON 回應、HTTP 狀態、方法、去除 query 的 API path 及四個安全標頭；實際照片讀取另存位元組數、SHA-256、格式與快取標頭。不得保存認證回應、Cookie、CSRF、冪等鍵、完整請求、私有 Provider URL 或照片原檔。無法取得的原始回應明列 `UNREADABLE_BODY_NOT_INVENTED`。

403／401 安全狀態以實際 HTTP 狀態及私有畫面清除為驗收依據，不等待可能無法讀取的 browser response body。已攔截的真實上游 403 可獨立保留一次原始 JSON；僅在 browser bytes 實際可讀且雜湊相符時宣稱完整送達，不重複計為另一筆伺服器回應。擷取及 drain 均有界限，關閉自己建立的 context 後才完成序列化；缺失及逾時筆數保留，不補造內容。

新批次由 coordinator 建立獨占 0600 marker，記錄 nonce 雜湊、PID／start ticks、config SHA、phase 及 output。worker 必須持有繼承的原 nonce，並核對同一個仍存活的 coordinator；新 coordinator 一律拒絕既有非空批次。原 nonce 只保留於該次執行的程序環境，不寫入證據。

`read-db-proof.py` 在同一個 `REPEATABLE READ READ ONLY` 交易觀察該合成派工，保存 SQL、原始 stdout/stderr、Exit Code 及收據。它不重送業務命令，也不宣稱整個資料庫零寫入或提供併發測試證明。

契約查核使用 `tests/contracts/validate_driver005_contract.py`。`--responses` 接受實際 `driver005-http-responses.json` 的 glob；只有非空實際照片證據檔才傳 `--binary-proofs`。聚合必須包含列表、詳情、結果與錯誤四種 JSON 契約。HTTP 回應筆數不得當成測試案例數。

`assert-report-privacy.py --batch <原始批次> --output <批次外新收據>` 必須在證據發布前執行。它使用真實測試帳密、Java 測試帳密、瀏覽器記錄的實際 Session/CSRF/冪等值及專用 DB 密碼，比對原始批次每個檔案及 Playwright HTML 內嵌 ZIP 每個解壓成員。任何遺漏、敏感位元組、trace 或符號連結均拒絕發布。此工具不改寫、遮蔽或排除原始掃描證據。隱私收據置於批次外，避免自我雜湊循環。

所有 traces、影片及自動失敗截圖均停用；只在已登入、無密碼欄位的合成任務畫面明確截圖。所有原始失敗、Exit Code 與未執行限制均須保留。
