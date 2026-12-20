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
| `FailedCommandServiceTest` | JOB-C |
| `DataCleanupServiceTest` | JOB-D |
| `JobControllerTest` | 手動觸發 API |
| `SchedulingConfigTest` | ThreadPoolTaskScheduler |
| `*JobIntegrationTest` | 端到端 Job |

## 風險情境測試（EOS `testing.md` §風險情境測試）

本倉是排程服務：沒有餘額扣減，但 JOB-C 會把 `failed_commands` **重放成下單**（`OrderReplayPort` → Engine，帶 `Idempotency-Key`＝clientOrderId），而且每個 Job 都能被排程與手動 API（`POST /api/v1/jobs/*`）同時觸發，所以「重跑／重放只生效一次」是本倉的冪等重點。

| 種類 | Case | 測試類別 | 驗證 | 層 |
|------|------|----------|------|----|
| Concurrency | — | — | **N/A**：無餘額／庫存／額度扣減或凍結；Job 的併發重跑屬冪等問題，見下方 Idempotency 缺口 | — |
| Idempotency | JOB-PNL-003 | `PnlSnapshotServiceTest`、`PnlSnapshotJobIntegrationTest` | 同日重跑 PnL 快照 → 第二次寫 0 筆、當日仍只 1 列 | 成對 |
| Idempotency | JOB-RETRY-001 | `FailedCommandServiceTest`、`FailedCommandRetryJobIntegrationTest` | 到期失敗指令重放成功 → 標 SUCCEEDED（之後不會再被撈出重放） | 成對 |
| Idempotency | JOB-RETRY-002／003 | `FailedCommandServiceTest`、`FailedCommandRetryFailureIntegrationTest` | 重放暫時失敗 → 仍 PENDING 並退避；超過上限 → DEAD，不無限重試 | 成對 |
| Idempotency | — | — | **缺口（待補）**：①同一筆失敗指令被排程與手動 API **同時**重放（無鎖、無 PROCESSING 狀態），未驗證只下單一次；②重放時 Engine 已有該 clientOrderId（回 409 `DUPLICATE_ORDER`）目前會被當一般例外退避到 DEAD，沒有測試定義「已存在＝視為成功」的契約；③JOB-PNL-003 未測併發重跑 | — |
| Kafka | — | — | **N/A**：無 Kafka 依賴、無 `@KafkaListener`（失敗指令來源是共用 DB 的 `failed_commands` 表） | — |
| Security | — | — | **N/A**：無 Spring Security／認證授權（手動 Job API 為本機教學用，規格未要求身分；正式環境應加保護） | — |

> 註：`JOB-RETRY-004` 的單元（`RISK_REJECT_terminalNoRetry`）與整合（`SKIP_FUTURE_notDueCommandIsSkipped`）描述的是**不同契約**，屬既有成對漂移，待另行對齊。

## DoD

- [x] Unit tests green
- [x] Integration tests green
- [x] Check command matches CI
- [x] 公開 Job API 有 Happy Path 覆蓋

詳見 [測試與CI.md](測試與CI.md)。
