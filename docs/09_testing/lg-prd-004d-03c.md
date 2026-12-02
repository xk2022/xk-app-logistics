# LG-PRD-004D-03C｜推薦唯讀整合驗收

工程基準：`e05e729f92be42be990af2a6edc10f1064c63dab`，分支
`feat/production-dispatch-foundation`。公司規範固定至
`d8accb21f8e1be1f6ce88c7c1c5cc6c8a3e06d11`。
本文件記錄通用工程行為；個案政策及原始驗收證據保存在私有交付庫。

## 範圍及安全邊界

`RecommendationFactsReader`、`RecommendationDataAdapter` 與純函式
`RecommendationEngine` 維持未註冊狀態，沒有新 HTTP 入口、Spring Bean、
排程、環境啟用旗標或派工寫入。預設推薦將資格視為 UNKNOWN，
`productionApproved()` 維持 false。行政可用、字典啟用、歷史計數或合成資格
均不構成正式法規／客戶政策授權。

整批 FMS 主檔、ADM 選項、TMS 占用、歷史、候選組裝及核心評估，在同一個
新建 JPA／JDBC REPEATABLE READ 唯讀交易完成。Reader 核對實際 PostgreSQL
交易設定及原始 ConnectionHolder／EntityManagerHolder 身分，拒絕跨交易混用。
唯讀由 PostgreSQL 強制，並在回傳前重新核對交易狀態。

歷史查詢使用呼叫者明確提供的 `[start, end)`，最近派工取 `assigned_at < end`。
資料庫的微秒精度與呼叫者奈秒邊界以向上取整的查詢界線對齊。
計數仍是含撤派／被取代事件的診斷值，未定為正式工作量政策。
未新增正式時區、自然日或 UUID tie-break 規則。

有效占用沿用 V13：`released_at IS NULL AND completion_id IS NULL`。
合法完成可保留舊 `released_at` 為 NULL 並以 `completion_id` 有效解除；
本包不提前改成後續管理確認釋放政策。V1～V14、既有 API 契約及正式拒絕策略保留。

## IT01～IT15

這是本輪新增的工程覆蓋矩陣，不是既有客戶政策簽認。
案例位於 `backend/src/test/java/com/xksystem/logistics/tms/internal/RecommendationIntegrationIT.java`。
使用獨立 Testcontainers PostgreSQL 17.12 與合成資料；正向資格及完成流程
使用 test classpath 的明確合成測試設定，不進正式註冊流程。

| ID | 覆蓋 |
|---|---|
| IT01 | 真實 Reader→Adapter→核心；合成固定搭配、計數、最久未派與截斷 |
| IT02 | UNKNOWN、拒絕、缺少評估及正式推薦拒絕；未註冊檢查 |
| IT03 | 司機行政狀態、缺少或停用駕照分類 |
| IT04 | 主車／拖板行政狀態與字典停用 |
| IT05 | 三種資源主檔缺漏 |
| IT06 | 司機／主車／拖板占用與合法撤派解除 |
| IT07 | 完整合法 V13 完成證明及舊釋放欄位相容性 |
| IT08 | 起點含、終點不含、微秒／奈秒及等價 offset 時間 |
| IT09 | 公司、司機及撤派／被取代歷史範圍 |
| IT10 | 輸入界限、重複、身分、矛盾歷史及計數溢位；畸形來源以 stub 注入 |
| IT11 | PostgreSQL 實際隔離／唯讀設定及寫入拒絕 |
| IT12 | 跨主檔讀取間的獨立併發提交 |
| IT13 | 全批次與歷史／占用的同一快照 |
| IT14 | 暫停／恢復外層可寫交易，拒絕外來同設定交易 |
| IT15 | 列舉全部實際資料表，前後列數／SHA-256 相同及交易 tuple writes 為零 |

資料準備及併發寫入見證在獨立測試流程執行；不能將它們計入推薦零寫入窗口。
IT15 的實際表數、摘要與各表雜湊以原始輸出為準。

Testcontainers 整合類別維持 `@Testcontainers` 在 `@SpringBootTest` 之前的宣告順序。
僅 test classpath 註冊的 `ContainerContextCleanupListener` 在 Spring 的
afterTestClass 收尾清除該 Context，使連線池及測試伺服器在資料庫容器停止前關閉。
此修正處理多個快取 Context 在 JVM 結束時累積關閉逾時；沒有調整 Failsafe、
連線池逾時或略過案例，也不會進入正式 JAR。

## 執行結果

最終 `clean verify` Exit Code 0：163 項單元、468 項整合，共 **631 PASS／0 FAIL／0 SKIP**。
其中 IT01～IT15 為 **15 PASS／0 FAIL／0 NOT RUN**；原有 Engine 11 項、Adapter 12 項
獨立檢查也通過，不重複計入 JUnit 總數。47 張實際資料表的列數／SHA-256 與逐表
INSERT／UPDATE／DELETE 計數向量均未改變；同一 Backend PID 的推薦窗口 DML 差值為 0。
21 個測試 Context 正常關閉，最終沒有 Watchdog 訊息或 Dump 檔。

首輪 IT15 對 PostgreSQL 尚未送出的 Backend 累計計數採用絕對值斷言，結果為 FAIL；
修正為同一交易／PID 的窗口前後差值，沒有重設統計或放寬零寫入條件。
首次全量雖然案例通過，另發現快取 Context 關閉累積逾時；上述 test-only 清理修正後，
重新完成全量驗證。原始失敗、關閉診斷及後續成功輸出均保留在私有證據，不覆寫。

本機工具為 Temurin 21.0.12.1、Maven Wrapper 3.9.16、Docker 29.9.2、
PostgreSQL 17.12；Spring Boot 維持既有 4.1.3。14 份 Migration、29 份 API 文件、
Workflow 及原有兩份推薦檢查程式逐 byte 核對不變，正式 JAR 未包含測試政策／清理 Listener。
GitHub Actions：NOT RUN_BY_USER_REQUEST；本次不建立產品 PR、不合併 main、不部署。
前端及瀏覽器 E2E：NOT RUN，本輪沒有前端或 HTTP 契約變更。

本機執行使用專案 Maven Wrapper 與 Java 21。推薦整合案例可透過
`./mvnw --batch-mode -Dit.test=RecommendationIntegrationIT -DskipTests=false verify`
執行；需要可用 Docker。完整後端回歸使用 `./mvnw --batch-mode clean verify`。
不要將一般 DEV 或正式資料庫傳給測試。

工程結案須有實際案例、零寫入、相容性及遠端 Feature Commit 核對證據，
再由工程管理驗收。工程測試通過不代表客戶合規、正式資格政策或正式上線核准。
