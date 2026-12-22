# Testing and Verification — TradingJob

> 衝突以 [TradingJob-SPEC.md](../TradingJob-SPEC.md) 為準。  
> 規範：EngineeringOS `knowledge/testing.md`

## Check command

```powershell
.\gradlew.bat check
```

（需 JDK 21；與 CI 同一入口。）

## Test layers

| Layer | Location | Tag | 說明 |
|-------|----------|-----|------|
| 單元 | `src/test/.../application`、`api`、`config` | — | Service Mock／Controller／SchedulingConfig |
| 整合 | `src/test/.../integration` | `@Tag("integration")` | JOB-A~D + H2 |

## Minimum case types

| Type | Coverage |
|------|----------|
| Happy Path | JOB-A~D Service／整合；手動 API |
| Error / edge | 重試上限、空批次、Scheduler pool 設定 |

## Key classes

| Test | 對應 |
|------|------|
| `StaleOrderCancellationServiceTest` | JOB-A |
| `PnlSnapshotServiceTest` | JOB-B |
| `FailedCommandServiceTest` | JOB-C（含 CONC-001／IDEM-001 單元層） |
| `FailedCommandConcurrencyIntegrationTest` | CONC-001（兩節點同時重放） |
| `FailedCommandIdempotencyIntegrationTest` | IDEM-001（Engine 409＝已處理） |
| `DataCleanupServiceTest` | JOB-D |
| `JobMutualExclusionIntegrationTest` | CONC-002／003／004（JOB-A／B／D 兩節點同時跑） |
| `StaleOrderEngineRaceIntegrationTest` | CONC-005（JOB-A 讀完逾時單後 Engine 成交） |
| `JobLockServiceTest` | LOCK-001～004（`job_lock` 搶鎖／釋放順序） |
| `JobControllerTest` | 手動觸發 API |
| `SchedulingConfigTest` | ThreadPoolTaskScheduler |
| `*JobIntegrationTest` | 端到端 Job |

## 風險情境測試（EOS `testing.md` §風險情境測試）

本倉是排程服務：沒有餘額扣減，但 JOB-C 會把 `failed_commands` **重放成下單**（`OrderReplayPort` → Engine，帶 `Idempotency-Key`＝clientOrderId），而且每個 Job 都能被排程與手動 API（`POST /api/v1/jobs/*`）同時觸發，所以「重跑／重放只生效一次」是本倉的冪等重點。

| 種類 | Case | 測試類別 | 驗證 | 層 |
|------|------|----------|------|----|
| Concurrency | CONC-001 | `FailedCommandConcurrencyIntegrationTest`、`FailedCommandServiceTest` | 同一筆到期失敗指令被 2 個節點（執行緒）同時跑 JOB-C 撿到 → `placeOrder` 只呼叫 1 次、`orders` 只 1 張、指令 `SUCCEEDED`、`attempts=1`、兩條都無例外。整合層以 Spy 在 `placeOrder` 設會合點，確保修前兩條必定同時進入。單元層：`claimForRetry` 回 0 → 不重放、不 `save`（不覆寫對方結果） | 成對（條件式 UPDATE 互斥 integration-only） |
| Idempotency | JOB-PNL-003 | `PnlSnapshotServiceTest`、`PnlSnapshotJobIntegrationTest` | 同日重跑 PnL 快照 → 第二次寫 0 筆、當日仍只 1 列 | 成對 |
| Idempotency | JOB-RETRY-001 | `FailedCommandServiceTest`、`FailedCommandRetryJobIntegrationTest` | 到期失敗指令重放成功 → 標 SUCCEEDED（之後不會再被撈出重放） | 成對 |
| Idempotency | JOB-RETRY-002／003 | `FailedCommandServiceTest`、`FailedCommandRetryFailureIntegrationTest` | 重放暫時失敗 → 仍 PENDING 並退避；超過上限 → DEAD，不無限重試 | 成對 |
| Idempotency | JOB-RETRY-004 | `FailedCommandServiceTest`、`FailedCommandRetryFailureIntegrationTest` | 風控 422（`RiskRejectedException`）→ `SUCCEEDED` 結案、failureReason 含 errorCode、不計入成功數、不建單；再跑不會再撈出 | 成對 |
| Idempotency | JOB-RETRY-005 | `FailedCommandServiceTest`、`FailedCommandRetryJobIntegrationTest` | 未到期（`next_retry_at` 在未來）不重放、仍 PENDING | 成對 |
| Idempotency | IDEM-001 | `FailedCommandIdempotencyIntegrationTest`、`FailedCommandServiceTest` | 重放時 Engine 回 **409 `DUPLICATE_ORDER`**（同一 clientOrderId 先前已成功）→ `SUCCEEDED`、計入成功數、`failureReason`＝`Already processed: DUPLICATE_ORDER`；指令 attempts=2 也不會被推進 DEAD；再跑 JOB-C 不再打 Engine。整合層用 JDK `HttpServer` 假 Engine＋真 `EngineOrderReplayClient` 走真 HTTP，並驗證帶 `Idempotency-Key`。單元層：Port 拋 `OrderAlreadyProcessedException` → 同結果 | 成對 |
| Concurrency | CONC-002 | `JobMutualExclusionIntegrationTest`、`StaleOrderCancellationServiceTest` | 2 個節點同時跑 JOB-A（2 張逾時單）→ 兩條合計只取消 2 張、每張只有 1 筆 `CANCELLED` 事件、兩條都無例外。整合層以 Spy 在寫 `CANCELLED` 事件處設會合點，修前兩條必定都進到取消段。單元層：鎖被別的節點持有 → 回 0、完全不碰 Repository | 成對（`job_lock` 互斥 integration-only） |
| Concurrency | CONC-003 | `JobMutualExclusionIntegrationTest`、`PnlSnapshotServiceTest` | 2 個節點同時跑 JOB-B（2 個 symbol）→ 合計寫 2 筆、每個 symbol 當日只 1 列（同日併發重跑，補 JOB-PNL-003 的併發面）。會合點在「查當日是否已有快照」之後 | 成對 |
| Concurrency | CONC-004 | `JobMutualExclusionIntegrationTest`、`DataCleanupServiceTest` | 2 個節點同時跑 JOB-D（3 筆過期事件）→ `deleteByCreatedAtBefore` 只被呼叫 1 次、合計刪 3 筆。會合點在 DELETE 之前 | 成對 |
| Concurrency | CONC-005 | `StaleOrderEngineRaceIntegrationTest`、`StaleOrderCancellationServiceTest` | JOB-A 已讀到 2 張逾時 NEW 單後，Engine（另一條連線）把 A 全部成交（FILLED）、B 部分成交 0.4（PARTIALLY_FILLED）並 commit，JOB-A 才繼續 → 回報取消 1 張、無例外；A 維持 FILLED、`filled_quantity`=1、無 `CANCELLED` 事件；B 剩餘量取消（CANCELLED）、`filled_quantity`=0.4 保留、1 筆 `CANCELLED` 事件。整合層以 Spy 在候選查詢回傳後同步跑 Engine 寫入，時序固定、修前必紅。單元層：條件式取消回 0 → 不寫事件、不計數、不 `save`，同批另一張照常取消 | 成對（條件式 UPDATE 原子性 integration-only） |
| Concurrency | LOCK-001～004 | `JobLockServiceTest` | 001：租約過期 → UPDATE 搶到，順序為搶鎖 → 交易 commit → 釋放；002：列不存在 → INSERT 持有並執行；003：持有中／INSERT 撞主鍵 → 回 empty、不執行、不開交易、不釋放；004：Job 丟例外 → rollback 後仍釋放、例外往外拋 | unit-layer-only（整合面由 CONC-002～004 覆蓋） |
| Idempotency | JOB-PNL-004 | `PnlSnapshotJobIntegrationTest` | 同日同 symbol 寫第二列 → DB 唯一約束 `uk_pnl_snapshots_date_symbol` 拒絕（`DataIntegrityViolationException`），當日仍只 1 列；租約失效時的最後防線 | integration-only（約束只存在於 DB） |
| Kafka | — | — | **N/A**：無 Kafka 依賴、無 `@KafkaListener`（失敗指令來源是共用 DB 的 `failed_commands` 表） | — |
| Security | — | — | **N/A**：無 Spring Security／認證授權（手動 Job API 為本機教學用，規格未要求身分；正式環境應加保護） | — |

**Fixture（`docs/test-data/`）**

| Case | 檔案 | 內容 |
|------|------|------|
| CONC-001 | `retry/CONC-001.json` | 執行緒數、會合等待毫秒、指令內容（專用 clientOrderId）、預期呼叫數／單數／終態 |
| IDEM-001 | `retry/IDEM-001.json` | 指令內容（attempts=2）、假 Engine 回應（409＋body）、預期終態與 failureReason |
| CONC-002 | `jobs/CONC-002.json` | 執行緒數、會合等待毫秒、逾時單（ageDays=2）、預期總取消數／每張 CANCELLED 事件數 |
| CONC-003 | `jobs/CONC-003.json` | 執行緒數、會合等待毫秒、持倉（BTCUSDT／ETHUSDT）、預期總寫入數／每 symbol 列數 |
| CONC-004 | `jobs/CONC-004.json` | 執行緒數、會合等待毫秒、過期事件數與天數、預期 DELETE 呼叫數／總刪除數 |
| CONC-005 | `jobs/CONC-005.json` | 逾時單（ageDays=2）、Engine 寫入的狀態與已成交量、每張單預期狀態／已成交量／CANCELLED 事件數、預期總取消數 |

> JOB-RETRY-004 成對已對齊（2026-12-20）：原整合層 `SKIP_FUTURE_notDueCommandIsSkipped` 改編號為 **JOB-RETRY-005**（並補單元）；JOB-RETRY-004＝風控終態，整合層補 `FailedCommandRetryFailureIntegrationTest#JOB_RETRY_004_RISK_REJECT_terminalNoRetry`。

### 這批測試抓到並修掉的真 bug

| Case | 修前症狀 | 根因 | 修法 |
|------|----------|------|------|
| CONC-001 | 兩個節點同時跑 JOB-C：兩條都呼叫 `placeOrder`；第二條撞 `orders.client_order_id` 唯一索引，整個交易 `UnexpectedRollbackException`。生產環境第二次會打到 Engine 而回 409，被當失敗退避，且用舊狀態把已 `SUCCEEDED` 的列覆寫回 `PENDING` | 「先 SELECT 到期列 → 逐筆處理 → save」沒有撿取權；整批包在同一個 `@Transactional`，處理中的狀態對其他節點不可見 | 新增 `FailedCommandRepository#claimForRetry`（條件式 UPDATE 當 CAS，attempts+1、`next_retry_at` 推到租約到期），回 1 才重放；`retryFailedCommands` 拿掉外層交易，撿取與寫回各自 commit；新增 `trading.job.retry.lease-seconds`（預設 120）。驗證：暫時忽略 claim 結果，CONC-001 立即轉紅（`placeOrder` 被呼叫 2 次） |
| IDEM-001 | Engine 回 409（已處理）時，成功數 0、指令被退避；attempts 已 2 的指令直接被判 **DEAD**（實際上單早就下成功） | `EngineOrderReplayClient` 只特判 422，409 落入「其他錯誤」丟 `RuntimeException` | 新增 `OrderAlreadyProcessedException`；client 對 409 解析 errorCode 後拋出；Service 視為成功（`SUCCEEDED`、計入成功數、failureReason 留痕）。驗證：暫時拿掉 409 對應，IDEM-001 立即轉紅 |
| CONC-002 | 兩個節點同時跑 JOB-A：2 張逾時單被取消 **4 次**（每張 2 筆 `CANCELLED` 事件），回報數加總 4 | JOB-A／B／D 只靠單機 `ThreadPoolTaskScheduler`，跨節點沒有任何互斥；「SELECT → 處理 → save」在兩個交易裡各做一遍 | 新增 `job_lock` 表＋`JobLockService.runExclusively`：條件式 UPDATE 搶租約（列不存在時 INSERT，撞主鍵＝別人先搶到），Job 在獨立交易執行、**commit 後才釋放**；搶不到＝本次略過回 0。新增 `trading.job.lock.lease-seconds`（預設 600） |
| CONC-003 | 兩個節點同時跑 JOB-B：每個 symbol 當日寫出 **2 列**快照（共 4 列） | 同上；「先查當日有沒有」的冪等檢查在兩邊都看到「沒有」 | 同上 `job_lock`；另見 JOB-PNL-004 |
| CONC-004 | 兩個節點同時跑 JOB-D：`deleteByCreatedAtBefore` 被呼叫 **2 次**（`TooManyActualInvocations`） | 同上 | 同上 `job_lock` |
| JOB-PNL-004 | 同日同 symbol 直接寫第二列不會失敗 | `pnl_snapshots` 沒有 `(snapshot_date, symbol)` 唯一約束，冪等只靠應用層查詢 | `PnlSnapshotEntity` 加 `uk_pnl_snapshots_date_symbol`；既有 PostgreSQL 先清重複列再加約束（SQL 見 `docs/資料庫設計.md`） |
| CONC-005 | JOB-A 讀完逾時單後 Engine 才成交並 commit：回報取消 **2** 張（應為 1）；已 FILLED 的單被蓋回 **CANCELLED**、多寫 1 筆 `CANCELLED` 事件；兩張單的 `filled_quantity` 都被歸零（1→0、0.4→0） | JOB-A「讀 → 改狀態 → `save`」：`job_lock` 只擋 JOB-A 多節點，擋不住 Engine；Hibernate 預設整列 UPDATE，用讀取當下的舊值覆寫 status 與 `filled_quantity`（lost update） | 新增 `OrderRepository#cancelIfStillCancellable`（`UPDATE ... WHERE id=? AND status IN (NEW, PARTIALLY_FILLED)`，只寫 status／reject_reason／updated_at），回 1 才寫 `CANCELLED` 事件並計數，回 0 略過且不丟例外；不改 schema。部分成交單仍取消剩餘量、保留已成交量。驗證：修前 CONC-005 整合層 5 項斷言失敗（如上）、單元層回報 2≠1；修後兩層皆綠 |

## DoD

- [x] Unit tests green
- [x] Integration tests green
- [x] Check command matches CI
- [x] 公開 Job API 有 Happy Path 覆蓋

詳見 [測試與CI.md](測試與CI.md)。
