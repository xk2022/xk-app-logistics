# LG-PRD-SEC-001｜相依安全修正與證據狀態

2026-12-02（UTC）。本次只修補開發相依與記錄實測；不採購、不部署、不匯入真實資料、不啟用未核准政策。既有 LG-PRD-001 深度驗證與客戶簽核狀態不因本修正自動完成。

## 公告與最小修正

- [GHSA-ghv9-86vm-4v8m](https://github.com/advisories/GHSA-ghv9-86vm-4v8m)／CVE-2026-137199；GitHub Reviewed Critical 9.2。受影響的 7.x 範圍為 `>=7.0.0 <7.1.0`，官方[修正版 release](https://github.com/moxystudio/node-cross-spawn/releases/tag/v7.1.0)為 `7.1.0`。
- 基準 main `01fb1bae59c6b6ec4010ef65524fc32bc9e6a2bf`、PR #34 原 head `e4bd54d729de34f7913d3a2c5c895a6b41b47f71`：frontend lock 的唯一 `cross-spawn@7.0.6` 由 `eslint@10.15.0` 的 `^7.0.6` 引入。原範圍容許 `7.1.0`。
- 以 npm 11.19.1 原生工具產生 lockfile。定向 update 會選到當時較新的 `7.1.2`，因此暫時設定精確 `7.1.0` 限制、執行 `npm install --package-lock-only --ignore-scripts`，再於 `npm ci` 前逐位元還原原 package.json。最終沒有新增直接相依、沒有 permanent override，ESLint 不升級。
- 嚴格比較所有 lock package entries，只有 `node_modules/cross-spawn` 的 version、resolved、integrity 三行改變；其他 entries、`frontend/package.json` 與根目錄 lockfile 不變。產品程式、API、migration、workflow、安全門檻與掃描排除規則均不改。

## 官方 Registry 與安裝驗證

使用原設定 `https://registry.npmjs.org`；沒有關閉 TLS 或 integrity 驗證。

| 項目 | 實際結果 |
| --- | --- |
| 官方 tarball | `https://registry.npmjs.org/cross-spawn/-/cross-spawn-7.1.0.tgz`，8,198 bytes |
| SHA-512 SRI | `sha512-/PHUIV1x/hZLpJN8KmyV2aYkT8pll4RjQ59TmhwkL/9B4HdOtlBQ2pos6iB2cfVRzpGHk3HXlRa8sdVYrPjIYw==`；下載 bytes、Registry metadata、lockfile 三者一致 |
| tarball SHA-256 | `45f2ecc5c1000c8043132b2b69fede0148a67d90ff07ce3eac8da7c74c2d3aa2` |
| package 身分 | tarball 內 package.json 為 `cross-spawn@7.1.0`；原 Node engine 相容 |
| 乾淨安裝 | `npm --prefix frontend ci` 成功，實際 node_modules 為 `7.1.0` |
| 相依樹 | `npm --prefix frontend ls cross-spawn eslint --all --json` 與 `npm --prefix frontend explain cross-spawn` 成功，直接引入者仍為 `eslint@10.15.0`／`^7.0.6` |
| npm audit | `npm --prefix frontend audit --audit-level=high --json` 成功；info／low／moderate／high／critical／total 皆 0 |
| OSV 交叉核對 | 與 CI 同版、校驗過的 OSV Scanner v2.7.1，以 `--all-vulns` 掃描 frontend lock 的 255 packages，exit 0、無 findings |

## 本次本機品質檢查

Node.js 24.22.3／npm 11.19.1。以下均本次實跑，不能代替另一工作區的歷史驗收。

| 命令 | 結果 |
| --- | --- |
| `npm --prefix frontend run lint` | PASS |
| `npm --prefix frontend run typecheck` | PASS |
| `npm --prefix frontend test` | PASS；41 files、1,159 tests，無略過 |
| `npm --prefix frontend run build` | PASS |
| `npm --prefix frontend run build:showcase` | PASS；獨立展示 31 modules、7 files |
| `node tests/showcase/assert-build-separation.mjs --baseline <既有本機正常建置hash清單>` | PASS；正常 5 檔 byte-identical，展示／正常產品入口隔離 |

原始本機輸出與本次 SHA-256 清單保留於受限工件；不把私有交付原文、客戶資訊或機密納入公開 Git。這份本次安全修正清單不是舊工作區原始 SHA-256 清單。

## 舊工作區證據：未恢復、不可補造 PASS

本次已查核指定的兩個歷史 commit、目標 repo 的本機物件庫／refs／reflog／unreachable objects，以及相關工作區檔名。指定提交與 `05_testing/evidence/lg-prd-verify-002/commands.md`、原始輸出、歷史 SHA-256 清單均未恢復；遠端目標 repo 的 exact-commit 查詢亦無可取得紀錄。這僅說明本次可存取環境的結果，不表示外部舊工作區或備份不存在。

原申報 **25 PASS／5 NOT RUN** 的逐項明細及原始支持資料仍為 **UNVERIFIED／待補**，本次沒有重跑或重新判定這 30 項。不得將未執行、未取回或未核對的項目標為 PASS；本次 1,159 項前端測試及 GitHub CI 也不能替代那份歷史證據。LG-PRD-001 深度原始碼／契約驗證及交付簽核仍依[原基線](../08_development/lg-prd-delivery.md)保留未完成事項。

## PR 與後續 gate

- 本修正提交至 [PR #34](https://github.com/xk2022/xk-app-logistics/pull/34)，原交付基線文件原樣保留。必要四項為 Frontend quality、Backend verify、Dependency and secret checks、Compose and browser smoke；全部成功後才合併，並確認精確 main CI。
- 精確 source／merge SHA、各輪 CI Run ID／attempt／實際數字與證據缺口，由 PR #34 的最終收據記錄，不以本機成功冒稱遠端成功。
- 之後將 [PR #35](https://github.com/xk2022/xk-app-logistics/pull/35) 同步至新 main，逐位元保留其新增政策與主管權限文件，維持草稿／未核准政策的拒絕狀態；不在本任務合併或啟用其政策。
- 遵循公司規範 snapshot `d8accb21f8e1be1f6ce88c7c1c5cc6c8a3e06d11`；既有系統漸進導入，本次不擴大為目錄重構或部署工作。
