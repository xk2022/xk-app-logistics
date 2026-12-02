# LG-PRD-001 / 002｜正式交付基線
2026-12-01；001 IN_PROGRESS（深度原始碼及契約驗證待完成）；002 待客戶核准。公司商業基線見 [CM-003B PR](https://github.com/xk2022/xplore-kaleidoscope/pull/35)。
main 01fb1bae59c6b6ec4010ef65524fc32bc9e6a2bf；歷史 CI [45930137774](https://github.com/xk2022/xk-app-logistics/actions/runs/45930137774) 四 jobs success（Dependency and secret checks, Backend verify, Compose and browser smoke, Frontend quality）。本輪未重跑。
35 branches、33 merged PRs（查核時）；production-dispatch-foundation 9db74ab5f58c953545c1afff881bf176c7c114d4 ahead 6 behind 0，11 files：三個 production policy 類別、兩個 UPMS security 修改、三個測試檔、draft OpenAPI、交接、Python validator。草案五種請求與未來成功 schema；v2 全拒絕，無 controller/bean/migration/activation；hash 非核准證據。不得直接合併或重寫；先驗證 DTO、錯誤 registry、衝突 schema、權限及 V13/V14 deferred proof。
## 差異矩陣
| 領域 | 既有基線 | 缺口 |
| --- | --- | --- |
| UPMS/ADM/CRM | V2–V4，既有角色與主檔 | 正式字典、帳號及復原；單 instance |
| TOM/FMS | V5–V8，草稿/受理/車司機 | 匿名案例、主檔核准 |
| TMS | V9，[派工 API](../06_api/tms-dispatch.md) 七操作 | 正式適格、v2 草案驗證 |
| 執行/照片/異常 | V10–V12，既有 OpenAPI | 私有持久化、政策及責任 |
| 完成/結案 | V13–V14，[結案 API](../06_api/tom-closure.md) 九操作 | 安全釋放、管理確認、歷史相容及原子證據 |
| M5 | [七包](m5-release-handoff.md)，compose.prod.yaml 故意退出 | 隔離 STG/PRD、HTTPS、備份還原、發布核准 |
V1–V14 檔名盤點完成，未逐行驗證 SQL；保留原 migration，不補造歷史。ADMIN/DISPATCHER 管理、DRIVER 本人最小資料，Session/CSRF/冪等/版本守衛維持。原 API envelope 不改。帳務與 BI 不自動納入方案 B。
## LG-PRD-002 決策清單
客戶業務及安全責任人書面核准：D01 車司機適格與載重；D02 證照期限、例外權限；D03 出發/進度/完成；D04 照片必填、私有 provider、容量、保存刪除；D05 異常補件與責任；D06 安全釋放、管理確認、未完成任務及結案；D07 主機責任、RPO/RTO、備份及復原；D08 匿名案例、移轉欄位與 UAT 簽核。另確認重送紀錄保存（原 D10）、合約外帳務需求。上述編號為本清單局部識別，不覆蓋原產品決議。
## 四週目標（非無條件承諾）
| 時間 | 工作及 gate |
| --- | --- |
| 12/01–07 | 001/002 盤點、政策、正式分支驗證 |
| 12/08–14 | 003 核准政策實作及回歸；004 對應 M5-02/03 |
| 12/15–21 | 004/005/006 對應 M5-04/05，合成移轉演練、隔離驗收 |
| 12/22–31 | 007 UAT、008 對應 M5-07；發布另行核准 |
原 172h 估算，人力與客戶回饋未確認。M5-01/06 展示範圍不重做，既有 M5 gate 不跳過。未執行測試不得 PASS；禁止採購、正式部署、真實資料匯入、移植合成政策。
