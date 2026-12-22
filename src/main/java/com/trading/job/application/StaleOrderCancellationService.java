package com.trading.job.application;

import com.trading.job.config.JobProperties;
import com.trading.job.domain.OrderEventType;
import com.trading.job.domain.OrderStatus;
import com.trading.job.infrastructure.entity.OrderEntity;
import com.trading.job.infrastructure.repository.OrderRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 【職責】JOB-A 商業邏輯：取消逾時仍為 NEW／PARTIALLY_FILLED 的訂單，並寫入 CANCELLED 審計事件。
 * <p>【技巧】{@link JobLockService} 取得 {@code job_lock} 租約並開交易 + Repository 分頁查詢（{@link PageRequest}）
 * <br>+ 逐筆條件式取消（{@link OrderRepository#cancelIfStillCancellable}）+ {@link OrderEventService} 寫事件。
 * <p>【概念】「逾時」用 createdAt 與 timeoutSeconds 算 cutoff，而不是靠記憶體計時器；批次上限避免一次鎖太多列。
 * <br>多節點同時觸發時，兩邊都會撈到同一批 NEW 單而各取消一次、各寫一筆 CANCELLED 事件（CONC-002）；租約讓同時間只有一個節點在跑。
 * <br>租約擋不住 Engine（另一個寫 {@code orders} 的服務）：讀完候選後 Engine 才成交，舊做法「改狀態 → save」會把 FILLED 蓋回
 * <br>CANCELLED、已成交量歸零（CONC-005）。所以取消改成條件式 UPDATE，只在 DB 最新狀態仍可取消時生效。
 * <br>PARTIALLY_FILLED 仍可取消（取消的是剩餘未成交量），已成交量由 Engine 擁有，JOB-A 不寫該欄位。
 * <p>【邊界】不負責 cron 觸發；不取消 FILLED／REJECTED／CANCELLED 等終態；不改 {@code filled_quantity}。
 */
@Service
@Slf4j
public class StaleOrderCancellationService {

    /** {@code job_lock.job_name}。 */
    public static final String JOB_NAME = "JOB-A";

    private static final List<OrderStatus> CANCELLABLE =
            List.of(OrderStatus.NEW, OrderStatus.PARTIALLY_FILLED);

    private final OrderRepository orderRepository;
    private final OrderEventService orderEventService;
    private final JobProperties jobProperties;
    private final JobLockService jobLockService;

    public StaleOrderCancellationService(OrderRepository orderRepository,
                                         OrderEventService orderEventService,
                                         JobProperties jobProperties,
                                         JobLockService jobLockService) {
        this.orderRepository = orderRepository;
        this.orderEventService = orderEventService;
        this.jobProperties = jobProperties;
        this.jobLockService = jobLockService;
    }

    /**
     * 【職責】取消建立時間早於 timeout 門檻的可取消訂單，並記錄事件。
     * <p>【技巧】{@code OffsetDateTime.now().minusSeconds} 算 cutoff；{@code findByStatusInAndCreatedAtBefore} 批次撈取；
     * <br>整段在 {@link JobLockService#runExclusively} 內執行（交易由它開、commit 後才釋放鎖），故本方法不標 {@code @Transactional}。
     * <p>【概念】狀態過濾放在查詢條件，比撈全表再 if 過濾更省；事件與狀態變更同交易，避免「已取消但無審計」。
     *
     * @return 本次實際取消筆數（讀取後被 Engine 改走而略過的不計）；其他節點正在跑（搶不到鎖）時回 0
     */
    public int cancelStaleOrders() {
        return jobLockService.runExclusively(JOB_NAME, this::cancelStaleOrdersLocked).orElse(0);
    }

    /**
     * 【職責】持有 {@code job_lock} 時的取消本體：撈候選 → 逐筆條件式取消 → 只替真的取消成功的單寫事件。
     * <p>【技巧】步驟分段見方法內註解；逐筆呼叫 {@link OrderRepository#cancelIfStillCancellable}，回 0 就跳過該單。
     * <p>【概念】候選清單只是「讀取當下」的快照；Engine 不經 {@code job_lock}，隨時可能在讀與寫之間把單成交（CONC-005）。
     * <br>回 0 是正常競態結果（對方先贏）而非錯誤：不丟例外，同批其他單照常取消、整批交易照常 commit。
     */
    private int cancelStaleOrdersLocked() {
        JobProperties.StaleOrder config = jobProperties.getStaleOrder();
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime cutoff = now.minusSeconds(config.getTimeoutSeconds());
        String reason = "Auto-cancelled: order timed out after " + config.getTimeoutSeconds() + "s";

        // ----- 1) 撈候選：狀態與逾時門檻下推到 SQL，批次上限避免一次處理太多列 -----
        List<OrderEntity> staleOrders = orderRepository.findByStatusInAndCreatedAtBefore(
                CANCELLABLE, cutoff, PageRequest.of(0, config.getBatchSize()));

        int cancelled = 0;
        int skipped = 0;
        for (OrderEntity order : staleOrders) {
            // ----- 2) 條件式取消：DB 以最新已提交狀態再判一次，已被 Engine 成交／改走就更新 0 筆 -----
            if (orderRepository.cancelIfStillCancellable(
                    order.getId(), CANCELLABLE, OrderStatus.CANCELLED, reason, now) == 0) {
                skipped++;
                continue;
            }
            // ----- 3) 事件只寫給真的取消成功的單，與狀態變更同交易 -----
            orderEventService.log(order.getId(), OrderEventType.CANCELLED, null,
                    "Stale order timeout", null);
            cancelled++;
        }

        if (!staleOrders.isEmpty()) {
            log.info("JOB-A cancelled {} stale orders, skipped {} changed concurrently (cutoff={})",
                    cancelled, skipped, cutoff);
        }
        return cancelled;
    }
}
