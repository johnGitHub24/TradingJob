# TradingJob Specification

> **Authority contract.** Conflicts resolve to this file.  
> EOS docs standard: EngineeringOS `eos-minimal/knowledge/documentation.md` @ 0.1.10

## 0. Document map

| File | Role |
|------|------|
| This file | Master spec (authority) |
| [README.md](README.md) | Entry |
| [CLAUDE.md](CLAUDE.md) | Thin AI rules |
| [docs/architecture.md](docs/architecture.md) | Layers / modules / runtime |
| [docs/testing.md](docs/testing.md) | Test layers / DoD |
| [docs/testing.md](docs/testing.md) | Commands / Gradle tasks |
| [docs/資料庫設計.md](docs/資料庫設計.md) | Tables / Entity map |
| [docs/驗證設計.md](docs/驗證設計.md) | Business rules（no JWT） |
| [docs/architecture.md](docs/architecture.md) | JOB-A~D flows |
| [docs/Task用法.md](docs/Task用法.md) | `@Scheduled` + ThreadPoolTaskScheduler |

## 1. Scope

- **Purpose:** 交易後台排程服務 — 逾時取消、PnL 快照、失敗指令重試、資料清理；並提供手動觸發／查詢 API。
- **Stack:** Java 21 · Spring Boot 3.2 · Spring Data JPA · `@EnableScheduling` + `ThreadPoolTaskScheduler` · OpenAPI
- **DB:** PostgreSQL（預設，可與 Engine 共用）· H2（`dev` / `test`）
- **Ports:** `8083`（預設）· `8084`（`dev` profile）
- **Non-goals:** 不實作撮合引擎；不取代 TradingCRUD 的訂單 CRUD UI；本機 H2 不假設 Engine 已啟動

## 2. Architecture

See [docs/architecture.md](docs/architecture.md).  
排程規則遵循 EOS：Job 只呼叫 Service；`pool-size ≥ 2`。

## 3. API / Contract

| Method | Path | Job | 說明 |
|--------|------|-----|------|
| POST | `/api/v1/jobs/stale-order-cancellation` | JOB-A | 取消逾時未成交訂單 |
| POST | `/api/v1/jobs/pnl-snapshot` | JOB-B | 寫入當日 PnL／持倉快照 |
| POST | `/api/v1/jobs/failed-command-retry` | JOB-C | 重試到期失敗指令 |
| POST | `/api/v1/jobs/cleanup` | JOB-D | 清理過期事件／終態失敗指令 |
| GET | `/api/v1/pnl-snapshots?date=` | — | 查詢快照（預設今日） |
| GET | `/api/v1/failed-commands?status=` | — | 查詢失敗指令 DLQ |
| GET | `/actuator/health` | — | 健康檢查 |

回應：`JobRunResponse`（job 代碼、影響筆數、說明）。OpenAPI：啟動後 `/swagger-ui.html`（若已啟用）。

### JOB-C 重放語意（對下游 Engine `POST /api/v1/orders`，帶 `Idempotency-Key`＝clientOrderId）

| Engine 回應 | JOB-C 結果 | 計入 `failed-command-retry` 影響筆數 |
|-------------|------------|----------------------------------------|
| 2xx | `SUCCEEDED` | 是 |
| **409**（同一冪等鍵已下過單，如 `DUPLICATE_ORDER`） | `SUCCEEDED`，`failureReason`＝`Already processed: <errorCode>`；不退避、不進 DEAD（IDEM-001） | 是 |
| 422（風控拒絕） | `SUCCEEDED`（結案），`failureReason`＝`Risk rejected: <errorCode>` | 否 |
| 其他 4xx／5xx／連線錯誤 | 仍 `PENDING`，`next_retry_at` 退避；達 `max-attempts` → `DEAD` | 否 |

多節點（或排程＋手動 API）同時執行 JOB-C 時，每筆指令以條件式 UPDATE 搶撿取權（租約 `trading.job.retry.lease-seconds`，預設 120 秒），同一筆只會被一個節點重放（CONC-001）。

### JOB-A／B／D 多節點互斥

同一時間只有一個節點執行 JOB-A／B／D：`job_lock` 表一 Job 一列，以條件式 UPDATE 搶租約（`trading.job.lock.lease-seconds`，預設 600 秒，env `JOB_LOCK_LEASE_SECONDS`），Job 在獨立交易內執行、commit 後釋放；搶不到鎖的節點本次略過，影響筆數回 0（CONC-002～004）。JOB-B 另以 `pnl_snapshots (snapshot_date, symbol)` 唯一約束當最後防線（JOB-PNL-004）。

### JOB-A 與 Engine 併發寫同一張單

`job_lock` 只擋 JOB-A 自己的多節點；Engine 不經租約、隨時可能成交。JOB-A 取消改用條件式 UPDATE（`WHERE id=? AND status IN ('NEW','PARTIALLY_FILLED')`），只寫 `status`／`reject_reason`／`updated_at`：讀到候選後若 Engine 已把單改成 FILLED（或其他終態）並 commit，該單略過、不寫 `CANCELLED` 事件、**不計入**影響筆數，同批其他單照常取消；若 Engine 只是部分成交（PARTIALLY_FILLED），仍取消剩餘量，`filled_quantity` 保留 Engine 的值（CONC-005）。

反方向由 Engine 負責：APIGatewayMQ `engine` 的成交／取消／JOB-A 也改為比對目前狀態的條件式 UPDATE（APIGatewayMQ `8c7b8ac`，CONC-004～006），JOB-A 先取消的單，Engine 補成交回 422 `ORDER_NOT_FILLABLE`，不會復活、也不動持倉。兩邊皆未用 `@Version`：共用 `orders` 表時，一方的條件式 UPDATE 不會遞增另一方的版本欄。

### Cron（預設，可用環境變數覆寫）

| Job | Cron | 設定鍵 |
|-----|------|--------|
| JOB-A | `0 */5 * * * *` | `trading.job.stale-order.cron` |
| JOB-B | `0 0 0 * * *` | `trading.job.pnl-snapshot.cron` |
| JOB-C | `0 * * * * *` | `trading.job.retry.cron` |
| JOB-D | `0 30 0 * * *` | `trading.job.cleanup.cron` |

Scheduler pool：`trading.job.scheduler.pool-size`（預設 4）。Job 互斥租約：`trading.job.lock.lease-seconds`（預設 600）。

## 4. Test DoD

- [x] `.\scripts\check.ps1` 全綠（JDK 21 → unit + `@Tag("integration")`）
- [x] 各公開 Job Service ≥1 單元；Controller WebMvc 單元 + API 整合（Happy + ≥1 錯誤）
- [x] 整合測試覆蓋 JOB-A~D 主路徑；Case ID 與單元層成對
- [x] 本機 Demo 僅 Gradle `bootRun`（:8084／`dev`／H2）；**勿**用 `*Application` 綠箭
- [ ] 正式環境連 PostgreSQL／Engine 的 smoke（部署時另驗）

## 5. Changelog

| Date | Note |
|------|------|
| 2026-07-10 | EOS skeleton |
| 2026-07-10 | 依實作補齊 SPEC／架構／測試／DB／流程（EOS 0.1.10） |
| 2026-08-13 | 成對 Case ID；check.ps1 閘門；bootRun-only Demo |
