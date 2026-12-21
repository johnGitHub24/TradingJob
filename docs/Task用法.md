# Spring Boot Cron / Task 用法（TradingJob）

## 核心概念

| 元件 | 角色 |
|------|------|
| `@EnableScheduling` | 開啟排程掃描 |
| `@Scheduled(cron = "...")` | 宣告 cron 任務（JOB-A~D） |
| `TaskScheduler` | 實際執行任務的排程器 |
| `ThreadPoolTaskScheduler` | 執行緒池版 TaskScheduler（本專案採用） |
| `SchedulingConfigurer` | 把自訂 TaskScheduler 掛到 Spring |

預設若不自訂，Spring 使用**單執行緒** scheduler，長任務會堵住其他 cron。

## 本專案設定

```yaml
trading.job.scheduler:
  pool-size: 4
  thread-name-prefix: trading-job-
```

實作：`SchedulingConfig` 建立 `ThreadPoolTaskScheduler` Bean，並在 `configureTasks` 註冊。

Job 類別（例：`DataCleanupJob`）只呼叫 Service，不碰 Repository —— 符合 EOS 分層。

## 多節點互斥（`job_lock`）

`ThreadPoolTaskScheduler` 只管**單一 JVM**：同一個 `@Scheduled` 不會自己跟自己重疊，但部署兩個節點時，兩邊會在同一個 cron 秒各跑一次。

| Job | 互斥方式 | 設定鍵 |
|-----|----------|--------|
| JOB-A／B／D | `JobLockService.runExclusively`：`job_lock` 一 Job 一列，條件式 UPDATE 搶租約 → 獨立交易執行 → commit 後釋放；搶不到＝本次略過（回 0） | `trading.job.lock.lease-seconds`（預設 600，env `JOB_LOCK_LEASE_SECONDS`） |
| JOB-B（加碼） | `pnl_snapshots (snapshot_date, symbol)` 唯一約束：租約失效時的最後防線 | — |
| JOB-C | 逐筆 `claimForRetry`（粒度是單筆指令，多節點可分工） | `trading.job.retry.lease-seconds`（預設 120） |

```yaml
trading.job.lock:
  lease-seconds: 600   # 正常結束會主動釋放；只在持有節點當機時決定多久後別人能接手，須大於單次 Job 最長執行時間
```

排程與手動 API（`POST /api/v1/jobs/*`）走同一個 Service，所以同一節點「排程＋手動」同時觸發也會被擋下一份。

## 手動觸發（驗證用）

排程以外，可用 HTTP 立即跑一次：

```http
POST /api/v1/jobs/stale-order-cancellation
POST /api/v1/jobs/pnl-snapshot
POST /api/v1/jobs/failed-command-retry
POST /api/v1/jobs/cleanup
```

## 本機跑通

```powershell
.\gradlew.bat check
.\gradlew.bat bootRun --args='--spring.profiles.active=dev'
# health: http://localhost:8084/actuator/health
```
