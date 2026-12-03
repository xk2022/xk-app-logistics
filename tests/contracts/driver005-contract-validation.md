# LG-PRD-005 隔離 HTTP 契約驗證

`docs/06_api/driver-execution-v2-draft.json` 是獨立 JSON Schema 2020-12 工程契約。`NON_FORMAL_005` 僅供明確載入的 test-only bridge，以隔離 PostgreSQL 及合成資料驗收。此檔案不修改既有 API、不授予正式政策或照片讀權，也不註冊正常產品或 Showcase 入口。

使用既有 `tests/contracts/requirements.txt` 的固定相依環境執行：

```sh
python tests/contracts/validate_driver005_contract.py \
  --responses 'test-results/**/driver005-responses.json' \
  --binary-proofs 'test-results/**/driver005-private-photo-proofs.json'
```

命令僅為使用方式；實際執行結果應由本工作包原始命令及輸出證據證明。未提供照片回應證據時，工具會明確列 `binaryMetadataSchema: NOT RUN`。

每個 JSON 輸入檔案須為非空陣列。每筆紀錄必須包含 `schema`、實際 HTTP `status`、`method`、不含 query string 的 `path`，以及原始回應解析所得的 `value`。允許的額外欄位只有 `headers` 及布林值 `deliveredToClient`；後者可記錄上游已回應、但測試刻意中斷傳回瀏覽器的情境。不得保存請求、密碼、Cookie、CSRF、Idempotency-Key、Authorization 或私有 Provider URL。

`headers` 僅可包含 `engineeringProtocol`、`replayed`、`cacheControl`、`nosniff` 四個安全回應欄位。工具只查核實際提供的 header，並獨立回報帶 header 的紀錄數，不把缺少 header 當成已驗證。

同一次 aggregate 驗證必須有以下四類實際回應，任何一類為零即失敗：

- `Driver005TaskListEnvelope`
- `Driver005DetailEnvelope`
- `Driver005ResultEnvelope`
- `Driver005ErrorEnvelope`

成功回應僅接受定義的 GET／POST 路徑及 HTTP 200；錯誤回應允許標準 HTTP 方法及同一路徑模板內的有界不合法識別值。正常產品拒絕入口的既有四欄 envelope 屬於另一項邊界證據，不能混列成此工程協定的成功或錯誤回應。

照片讀取證據另存非空陣列，每筆僅含 `status`、`path`、`contentType`、`byteSize`、`sha256`、`cacheControl`、`nosniff`。不在 JSON 中保存影像 bytes。工具驗證 metadata 形狀及界限；實際影像內容、雜湊計算、授權及儲存完整性仍由原始測試證據證明。

Schema 採封閉欄位與明確 nullable 值，另查核派工／任務／Generation 綁定、照片及異常事件、固定生命週期版本與原始事件時間。完成提交仍是 `AWAITING_COMPLETION`／版本 3／`PENDING_ADMIN_CONFIRMATION`；不包含資源釋放或結案狀態。來源的 `plannedStartAt`、`plannedEndAt` 保留 TOM 字串表示，不增訂時區轉換。異常原因保留原文字及合法換行，不 trim 或正規化。

工具的數量代表 HTTP 回應紀錄與照片回應 metadata，**不是測試案例數**。Schema 通過不等同權限、交易、併發、實際檔案或正式上線通過。工具禁止遠端 schema retrieval，以 SHA-256 固定新契約來源；變更契約時須另行覆核並更新 validator pin。所有原始失敗批次仍須保留。
