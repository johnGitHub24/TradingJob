package com.trading.job.application;

import com.trading.job.config.JobProperties;
import com.trading.job.domain.FailedCommandStatus;
import com.trading.job.dto.CreateOrderRequest;
import com.trading.job.infrastructure.entity.FailedCommandEntity;
import com.trading.job.infrastructure.repository.FailedCommandRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 【職責】JOB-C 商業邏輯：撈取到期 PENDING 指令，經 {@link OrderReplayPort} 重放；處理成功／風控終態／退避／DEAD。
 * <p>【技巧】Port／Adapter：業務只依賴 {@link OrderReplayPort}；生產走 REST、測試走進程內實作。
 * <p>【概念】風控拒絕是「業務終態」不是「再試一次」；暫態失敗才用 attempts × backoff 延後 nextRetryAt。
 * <p>【邊界】不負責 cron；不負責 Engine HTTP 細節（由 client 實作）。
 */
@Service
@Slf4j
public class FailedCommandService {

    private final FailedCommandRepository failedCommandRepository;
    private final OrderReplayPort orderReplayPort;
    private final JobProperties jobProperties;

    public FailedCommandService(FailedCommandRepository failedCommandRepository,
                                OrderReplayPort orderReplayPort,
                                JobProperties jobProperties) {
        this.failedCommandRepository = failedCommandRepository;
        this.orderReplayPort = orderReplayPort;
        this.jobProperties = jobProperties;
    }

    /**
     * 【職責】批次重試到期的 PENDING 失敗指令。
     * <p>【技巧】依狀態與 {@code nextRetryAt ≤ now} 分頁撈取；每筆先 {@link #claim} 搶撿取權（條件式 UPDATE＋租約），
     * 搶到才重放；區分 {@link RiskRejectedException}、{@link OrderAlreadyProcessedException} 與一般 Exception。
     * <br>刻意<strong>不</strong>包外層 {@code @Transactional}：撿取（claim）與結果寫回各自短交易立即 commit，
     * 其他節點才看得到「這筆有人在處理」；也避免下游 HTTP 呼叫期間長時間佔住 DB 交易。
     * <p>【概念】多節點（或排程＋手動 API）同時跑 JOB-C 時，「先 SELECT 再處理」會讓同一筆被重放多次（CONC-001）；
     * claim 只有一個節點會拿到 1。
     * <br>風控拒絕標 SUCCEEDED（結案、不再重試）但回傳的 succeeded 計數不含它——「真正重放成功」與「終態結案」分開。
     * <br>下游回 409（同一冪等鍵已下過單）＝已成功：標 SUCCEEDED 並計入 succeeded（IDEM-001）。
     * <br>超過 maxAttempts 標 DEAD，避免無限重試打爆下游。
     *
     * @return 成功重放（含下游已處理；不含風控終態結案）筆數
     */
    public int retryFailedCommands() {
        JobProperties.Retry config = jobProperties.getRetry();
        OffsetDateTime now = OffsetDateTime.now();

        List<FailedCommandEntity> due = failedCommandRepository.findByStatusAndNextRetryAtLessThanEqual(
                FailedCommandStatus.PENDING, now, PageRequest.of(0, config.getBatchSize()));

        int succeeded = 0;
        for (FailedCommandEntity entity : due) {
            // ----- 1) 搶撿取權：搶不到＝別的節點正在處理，略過且不寫回（避免覆寫對方結果） -----
            if (!claim(entity, now, config)) {
                log.debug("JOB-C command commandId={} claimed by another node, skip", entity.getCommandId());
                continue;
            }
            // ----- 2) 重放並依例外類型決定終態 -----
            try {
                orderReplayPort.placeOrder(toRequest(entity), entity.getClientOrderId());
                entity.setStatus(FailedCommandStatus.SUCCEEDED);
                entity.setFailureReason(null);
                succeeded++;
            } catch (OrderAlreadyProcessedException ex) {
                // 冪等：下游已有這張單（先前那次其實成功、只是沒收到回應）→ 視為成功，不退避、不進 DEAD
                entity.setStatus(FailedCommandStatus.SUCCEEDED);
                entity.setFailureReason("Already processed: " + ex.getErrorCode());
                succeeded++;
            } catch (RiskRejectedException ex) {
                entity.setStatus(FailedCommandStatus.SUCCEEDED);
                entity.setFailureReason("Risk rejected: " + ex.getErrorCode());
            } catch (Exception ex) {
                entity.setFailureReason(truncate(ex.getMessage()));
                if (entity.getAttempts() >= config.getMaxAttempts()) {
                    entity.setStatus(FailedCommandStatus.DEAD);
                    log.error("JOB-C command commandId={} moved to DEAD after {} attempts",
                            entity.getCommandId(), entity.getAttempts());
                } else {
                    entity.setNextRetryAt(now.plusSeconds(config.getBackoffSeconds() * entity.getAttempts()));
                }
            }
            // ----- 3) 寫回結果（獨立短交易；本節點持有租約，不會與其他節點互蓋） -----
            failedCommandRepository.save(entity);
        }

        if (!due.isEmpty()) {
            log.info("JOB-C processed {} failed commands, {} succeeded", due.size(), succeeded);
        }
        return succeeded;
    }

    /**
     * 【職責】查詢失敗指令（供 API 列表）；筆數上限取 batchSize 與 100 的較大值。
     * <p>【技巧】{@code readOnly} 交易；{@code status == null} 時用 {@code findAll(PageRequest)}。
     * <p>【概念】列表一定要有上限，避免把整張 DLQ 一次吐給前端。
     *
     * @param status 狀態過濾；{@code null} 表示不限狀態
     * @return 失敗指令實體列表
     */
    @Transactional(readOnly = true)
    public List<FailedCommandEntity> findByStatus(FailedCommandStatus status) {
        int limit = Math.max(jobProperties.getRetry().getBatchSize(), 100);
        if (status == null) {
            return failedCommandRepository.findAll(PageRequest.of(0, limit)).getContent();
        }
        return failedCommandRepository.findByStatus(status, PageRequest.of(0, limit));
    }

    /**
     * 【職責】以條件式 UPDATE 搶一筆指令的撿取權；搶到時同步記憶體中的 attempts／nextRetryAt（CONC-001）。
     * <p>【技巧】CAS 條件用「撈到當下的 attempts」當版本號；DB 端回傳 1 才算搶到。
     * 鎖競爭被 DB 判為併發衝突（{@link ConcurrencyFailureException}）時，同樣視為「別人搶走」。
     * <p>【概念】租約（leaseUntil＝now＋leaseSeconds）期間其他節點撈不到這筆；節點當機時租約到期自動重新可撿。
     * attempts 在搶到時就 +1：即使重放途中當機，這次嘗試也算數，不會因反覆當機而永遠不進 DEAD。
     */
    private boolean claim(FailedCommandEntity entity, OffsetDateTime now, JobProperties.Retry config) {
        int expectedAttempts = entity.getAttempts();
        OffsetDateTime leaseUntil = now.plusSeconds(config.getLeaseSeconds());
        int updated;
        try {
            updated = failedCommandRepository.claimForRetry(
                    entity.getId(), expectedAttempts, now, leaseUntil, FailedCommandStatus.PENDING);
        } catch (ConcurrencyFailureException ex) {
            return false;
        }
        if (updated != 1) {
            return false;
        }
        entity.setAttempts(expectedAttempts + 1);
        entity.setNextRetryAt(leaseUntil);
        return true;
    }

    private CreateOrderRequest toRequest(FailedCommandEntity entity) {
        CreateOrderRequest request = new CreateOrderRequest();
        request.setClientOrderId(entity.getClientOrderId());
        request.setSymbol(entity.getSymbol());
        request.setSide(entity.getSide());
        request.setQuantity(entity.getQuantity());
        request.setPrice(entity.getPrice());
        return request;
    }

    private String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() > 512 ? value.substring(0, 512) : value;
    }
}
