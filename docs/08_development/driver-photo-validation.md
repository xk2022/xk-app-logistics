# 司機照片驗證與私有物件工程邊界

LG-PRD-005 工程設計；正式儲存 Provider、照片讀取權、法律保留及備份生命週期尚未核准，正常入口維持拒絕。本文件不批准客戶政策、外部資源、管理員照片權限或刪除操作。

## 原始內容與範圍

`tms.driver.photo.DriverPhotoValidator` 接受原始二進位串流及單一標準 media type：`image/png` 或 `image/jpeg`。不信任 Content-Length、檔名、副檔名、客戶端尺寸或客戶端雜湊。每張最多 **5 × 1024 × 1024 bytes**，寬、高各自最多 **4096**；上限包含邊界。串流最多消耗上限加一個 byte，用以區分恰好上限與超限，不先讀完整任意長度輸入。

格式驗證後回傳 `DriverPhotoContent`，保存逐 byte 相同的原檔、實際 media type、解碼尺寸及原始 bytes 的 SHA-256。沒有轉檔、壓縮、裁切、EXIF 重寫或用新檔取代原檔。陣列於建構及存取時防禦性複製，descriptor 的 SHA 必須符合其擁有的 bytes；格式及尺寸應由 validator 產生，不把任意建構的 descriptor 當成外部授權。

- PNG 先檢查新規則的單邊尺寸，再重用未修改的舊嚴格 PNG primitive，核對 signature、chunk bounds／order／CRC、IEND、實際解碼及尺寸。另驗證完整 zlib 結束及實際 scanline 長度，包含 Adam7；拒絕 IDAT 內 zlib 之後的隱藏尾隨 bytes 或額外解碼列。只接受單張靜態 PNG，動畫 chunks 維持拒絕。
- JPEG 核對 SOI、segment bounds、受支援的 sequential／progressive SOF、SOS／entropy marker 與唯一完整 EOI；拒絕截斷、串接多圖、EOI 之後資料及不可完整解碼內容。尺寸在配置 decoded image 前先檢查；JDK ImageIO 必須完整解碼成功且沒有修復警告，結果尺寸必須相同。未受目前 decoder 支援的 JPEG 編碼拒絕，不假稱所有 JPEG 變體均可解碼。
- 這是有限格式與完整性驗證，不是惡意程式掃描、法律真實性、照片拍攝時間、現場安全或業務完成的證明。

每階段最多 **5張** 的原子計數、出發／抵達各至少一張、照片選取集合及 task／driver／Generation／execution version／purpose 綁定由執行領域與資料庫交易處理。此 helper 不把可解析圖片當成派工授權，也不擅增異常照片的必填張數。舊 v1 PNG／1MiB／總像素語意及 V1～V17 不變。

## 儲存與讀取

`DriverPhotoStorage` 是獨立 durable private object port，與舊「同一 DB transaction」的 `EvidenceStorage` 明確區分。沒有一般 Provider bean、檔案系統／bytea fallback、環境變數開關、公共 URL、signed URL 或刪除 API。

`putOnce` 必須把 idempotency digest 與 assignment、task、driver、Generation、execution version、purpose、實際內容 SHA 及原始 bytes 一次性綁定。相同 intent 回傳同一不可變物件；相同識別改變內容或範圍必須拒絕，不能覆寫。成功回傳前應完成 provider durability 及實際 readback；這不表示外部物件與後續 DB metadata 具有跨系統 ACID。

資料庫失敗可能留下 durable staged object。`inspect`／`quarantine` 只供受控維運對帳，不提供 driver 直接呼叫或刪除。單純「DB metadata 暫不存在」也可能是尚未提交的交易，不能據此自動清除。回滾後的 quarantine 亦須考量同 intent 重試競態；若為 append-only 操作標記，不可改寫 bytes，也不能取代目前 DB metadata／授權判定。撤派後仍有 DB metadata 的照片是歷史證據，不因目前派工失效就變成孤兒。

照片讀取必須先由領域重新驗證本人有效綁定、Generation、照片範圍及已核准讀權。storage mode 或能取得 object reference 本身不是讀取授權。`readVerified` 再核對實際回傳 bytes 的長度、SHA、格式與解碼尺寸；不符時回完整性錯誤，不回傳可疑內容。HTTP 層另須 private/no-store/nosniff，不能把原始認證值、內部 provider path 或客戶端重送 key 放入 UI、回應或 log。

預設 `DriverPhotoStorage.unavailable()` 為 `UNCONFIRMED`，寫入、讀取、stat、列舉及 quarantine 全部拒絕。正向 filesystem adapter 僅可存在隔離測試 classpath／合成資料範圍，不得進入正常 JAR。

## 保存與刪除

`DriverPhotoRetention` 僅接受呼叫者提供的實際結案日期，計算三個曆年的最早審查日期；不使用上傳、出發、抵達或司機提交時間冒充結案，也不自訂客戶時區。閏日、時區及法律日期換算仍需正式核准，因此這個資訊日期不是刪除期限或刪除許可。

沒有結案、未滿最低期間、法律保留未知／有效、備份生命週期未核准、欠缺刪除核准時，皆須保存。即使資訊性最低期間已過且測試呼叫者傳入核准布林值，`deletionAllowed` 仍為 false；目前沒有可執行的刪除能力、排程或正式刪除核准人。不得自動清理客戶證據或備份。

## 驗證狀態

新增純單元案例涵蓋 JPEG／PNG、恰好5MiB與加一、4096單邊與加一、Adam7／progressive、CRC／EOI／尾隨／IDAT不完整內容、串流中斷及實際上限、原始 SHA／防禦性陣列、private read tampering、預設 Provider 拒絕與保存限制。實際 PASS／FAIL 以受控原始 JUnit／命令／Exit Code 為準，不能把本設計說明或尚未執行的案例列為 PASS。
