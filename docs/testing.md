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
| Idempotency | — | — | **待辦**：JOB-PNL-003 併發重跑（同日兩節點同時寫快照）未測；JOB-A／B／D 的多節點互斥未在本批處理 | — |
| Kafka | — | — | **N/A**：無 Kafka 依賴、無 `@KafkaListener`（失敗指令來源是共用 DB 的 `failed_commands` 表） | — |
| Security | — | — | **N/A**：無 Spring Security／認證授權（手動 Job API 為本機教學用，規格未要求身分；正式環境應加保護） | — |

**Fixture（`docs/test-data/`）**

| Case | 檔案 | 內容 |
|------|------|------|
| CONC-001 | `retry/CONC-001.json` | 執行緒數、會合等待毫秒、指令內容（專用 clientOrderId）、預期呼叫數／單數／終態 |
| IDEM-001 | `retry/IDEM-001.json` | 指令內容（attempts=2）、假 Engine 回應（409＋body）、預期終態與 failureReason |

> JOB-RETRY-004 成對已對齊（2026-12-20）：原整合層 `SKIP_FUTURE_notDueCommandIsSkipped` 改編號為 **JOB-RETRY-005**（並補單元）；JOB-RETRY-004＝風控終態，整合層補 `FailedCommandRetryFailureIntegrationTest#JOB_RETRY_004_RISK_REJECT_terminalNoRetry`。

### 這批測試抓到並修掉的真 bug

| Case | 修前症狀 | 根因 | 修法 |
|------|----------|------|------|
| CONC-001 | 兩個節點同時跑 JOB-C：兩條都呼叫 `placeOrder`；第二條撞 `orders.client_order_id` 唯一索引，整個交易 `UnexpectedRollbackException`。生產環境第二次會打到 Engine 而回 409，被當失敗退避，且用舊狀態把已 `SUCCEEDED` 的列覆寫回 `PENDING` | 「先 SELECT 到期列 → 逐筆處理 → save」沒有撿取權；整批包在同一個 `@Transactional`，處理中的狀態對其他節點不可見 | 新增 `FailedCommandRepository#claimForRetry`（條件式 UPDATE 當 CAS，attempts+1、`next_retry_at` 推到租約到期），回 1 才重放；`retryFailedCommands` 拿掉外層交易，撿取與寫回各自 commit；新增 `trading.job.retry.lease-seconds`（預設 120）。驗證：暫時忽略 claim 結果，CONC-001 立即轉紅（`placeOrder` 被呼叫 2 次） |
| IDEM-001 | Engine 回 409（已處理）時，成功數 0、指令被退避；attempts 已 2 的指令直接被判 **DEAD**（實際上單早就下成功） | `EngineOrderReplayClient` 只特判 422，409 落入「其他錯誤」丟 `RuntimeException` | 新增 `OrderAlreadyProcessedException`；client 對 409 解析 errorCode 後拋出；Service 視為成功（`SUCCEEDED`、計入成功數、failureReason 留痕）。驗證：暫時拿掉 409 對應，IDEM-001 立即轉紅 |

## DoD

- [x] Unit tests green
- [x] Integration tests green
- [x] Check command matches CI
- [x] 公開 Job API 有 Happy Path 覆蓋

詳見 [測試與CI.md](測試與CI.md)。
