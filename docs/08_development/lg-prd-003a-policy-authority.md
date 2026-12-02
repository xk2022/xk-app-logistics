# LG-PRD-003A｜政策版本與主管權限（候選規格）
2026-12-02。依 [002V](lg-prd-002-policy-baseline.md) 訪談方向，未取得具名客戶簽核，不啟用。
## 權限映射
| 權限候選 | 業務權責 |
| --- | --- |
| DISPATCH_ASSIGN / DISPATCH_REASSIGN / DISPATCH_REVOKE | 調度員及調度主管 |
| EXCEPTION_REVIEW / TASK_CONFIRM | 調度主管 |
| EXCEPTION_APPROVE / DISPATCH_OVERRIDE / RESOURCE_RELEASE_OVERRIDE / ORDER_CLOSE | 營運主管 |
| POLICY_APPROVE | 公司負責人指定具名核准人 |
保留 ADMIN/DISPATCHER/DRIVER 基礎角色；主管能力為獨立、預設拒絕、具名授權，不因 ADMIN 自動取得。授權建立及撤銷流程、授權人與自我授權限制待核准；每次敏感寫入重驗 fresh actor、session、權限及政策版本，撤權後舊 session 不得繼續操作。DRIVER 只限本人；拒絕 client actor/tenant/policy override。政策版本不可變，核准人、時間、來源、內容摘要與完整 hash 皆留存；hash 本身不代表核准。啟用須另行明確授權。
## 細部決策
| ID | 待取得資料 | 確認人 |
| --- | --- | --- |
| PD-01 | 車種、拖板、貨櫃、載重矩陣及來源 | 營運主管 |
| PD-02 | 駕照、必要證照、期限邊界 | 營運主管 |
| PD-03 | 合法內部例外白名單、期限及證據 | 營運主管 |
| PD-04 | 任務節點、必填照片、補登規則 | 調度主管 |
| PD-05 | 異常分級、阻擋、解除條件 | 營運主管 |
| PD-06 | 安全釋放及多段交接條件 | 營運主管 |
| PD-07 | 取消、終止、結案後更正 | 營運主管 |
| PD-08 | 具名權限、政策核准及撤銷流程 | 公司負責人 |
另需照片保存/法律保留、刪除、重送保存及移轉中任務策略。不得以預設值代替客戶政策。
## 工程 gate
重用 production-dispatch-foundation 草案及 M3/M4/M5；先完成 LG-PRD-001V、PR34/35 必要 CI、V13/V14 證據鏈及既有 API 相容性。正反向測試：未核准政策、無權限、撤權、錯誤角色、版本衝突、重送、稽核與交易回滾。未執行不得 PASS。
SEC-001：ESLint 10.15.0 依賴 cross-spawn ^7.0.6，lockfile 7.0.6。官方修正 7.1.0（https://github.com/advisories/GHSA-ghv9-86vm-4v8m）。本輪 npm registry DNS EAI_AGAIN，未取得完整性資料，未修改 lockfile。舊證據 commits acd5a8abacd9daf2558d5f5182b5f4d6a95af03b / 184d8e9c00978a4bcf5d8266ce78c8b58039ff7b 遠端查詢 HTTP422；25 PASS/5 NOT RUN 為舊工作區回報，待原始證據核對。禁止採購、部署、真實資料及合成政策移植。
