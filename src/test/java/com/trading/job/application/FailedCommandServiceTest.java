package com.trading.job.application;

import com.trading.job.config.JobProperties;
import com.trading.job.domain.FailedCommandStatus;
import com.trading.job.domain.OrderSide;
import com.trading.job.infrastructure.entity.FailedCommandEntity;
import com.trading.job.infrastructure.repository.FailedCommandRepository;
import com.trading.job.support.JobTestFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【職責】{@link FailedCommandService} 單元測試：覆蓋 JOB-C 成功重放、退避、DEAD、風控終態、撿取權、下游已處理。
 * <p>【技巧】Mock {@link OrderReplayPort}；{@code doThrow} 模擬暫態／風控／已處理例外；
 * {@code claimForRetry} 回 1＝本節點搶到撿取權、回 0＝被別的節點搶走。
 * <p>【概念】用例外類型區分「再試」「結案（拒絕）」「結案（已成功）」；計數 succeeded 不含風控結案。
 * <p>【技巧驗證】maxAttempts→DEAD；RiskRejectedException→SUCCEEDED；OrderAlreadyProcessedException→SUCCEEDED 且計數；claim=0→不重放。
 */
@ExtendWith(MockitoExtension.class)
class FailedCommandServiceTest {

    @Mock
    private FailedCommandRepository failedCommandRepository;

    @Mock
    private OrderReplayPort orderReplayPort;

    private final JobProperties jobProperties = new JobProperties();

    private FailedCommandService service;

    @BeforeEach
    void setUp() {
        service = new FailedCommandService(failedCommandRepository, orderReplayPort, jobProperties);
    }

    private FailedCommandEntity pending(int attempts) {
        FailedCommandEntity e = new FailedCommandEntity();
        e.setCommandId("cmd-1");
        e.setClientOrderId("coid-1");
        e.setSymbol("BTCUSDT");
        e.setSide(OrderSide.BUY);
        e.setQuantity(new BigDecimal("0.5"));
        e.setPrice(new BigDecimal("65000"));
        e.setAttempts(attempts);
        e.setStatus(FailedCommandStatus.PENDING);
        e.setNextRetryAt(OffsetDateTime.now().minusSeconds(1));
        return e;
    }

    /** Given：撈到這些到期指令，且本節點都搶得到撿取權。 */
    private void dueAndClaimed(FailedCommandEntity... entities) {
        when(failedCommandRepository.findByStatusAndNextRetryAtLessThanEqual(
                eq(FailedCommandStatus.PENDING), any(), any())).thenReturn(List.of(entities));
        when(failedCommandRepository.claimForRetry(any(), anyInt(), any(), any(), eq(FailedCommandStatus.PENDING)))
                .thenReturn(1);
    }

    /**
     * CASE-JOB-RETRY-001：重放成功標記 SUCCEEDED。
     * <br>Given: 一筆到期 PENDING；When: retryFailedCommands；Then: SUCCEEDED、attempts+1、呼叫 placeOrder。
     */
    @Test
    void JOB_RETRY_001_SUCCESS_replaysAndMarksSucceeded() {
        FailedCommandEntity entity = pending(0);
        dueAndClaimed(entity);

        int succeeded = service.retryFailedCommands();

        assertThat(succeeded).isEqualTo(1);
        assertThat(entity.getStatus()).isEqualTo(FailedCommandStatus.SUCCEEDED);
        assertThat(entity.getAttempts()).isEqualTo(1);
        verify(orderReplayPort).placeOrder(any(), eq("coid-1"));
        verify(failedCommandRepository).save(entity);
    }

    /**
     * CASE-JOB-RETRY-002：暫態失敗維持 PENDING 並排程下次重試。
     * <br>Given: placeOrder 拋 RuntimeException；When: retry；Then: PENDING、nextRetryAt 延後、failureReason 記錄。
     */
    @Test
    void JOB_RETRY_002_BACKOFF_transientFailure_staysPendingAndReschedules() {
        FailedCommandEntity entity = pending(0);
        dueAndClaimed(entity);
        doThrow(new RuntimeException("db down")).when(orderReplayPort).placeOrder(any(), any());

        int succeeded = service.retryFailedCommands();

        assertThat(succeeded).isZero();
        assertThat(entity.getStatus()).isEqualTo(FailedCommandStatus.PENDING);
        assertThat(entity.getAttempts()).isEqualTo(1);
        assertThat(entity.getNextRetryAt()).isAfter(OffsetDateTime.now());
        assertThat(entity.getFailureReason()).contains("db down");
    }

    /**
     * CASE-JOB-RETRY-003：達 maxAttempts 轉 DEAD。
     * <br>Given: attempts 已為 2 且重放再失敗；When: retry；Then: status=DEAD、attempts=3。
     */
    @Test
    void JOB_RETRY_003_DEAD_exceedsMaxAttempts_movesToDead() {
        FailedCommandEntity entity = pending(2);
        dueAndClaimed(entity);
        doThrow(new RuntimeException("still failing")).when(orderReplayPort).placeOrder(any(), any());

        int succeeded = service.retryFailedCommands();

        assertThat(succeeded).isZero();
        assertThat(entity.getAttempts()).isEqualTo(3);
        assertThat(entity.getStatus()).isEqualTo(FailedCommandStatus.DEAD);
    }

    /**
     * CASE-JOB-RETRY-004：風控拒絕視為終態，標記 SUCCEEDED 不再重試。
     * <br>Given: placeOrder 拋 RiskRejectedException；When: retry；Then: SUCCEEDED + failureReason 含 errorCode、不計入 succeeded。
     */
    @Test
    void JOB_RETRY_004_RISK_REJECT_terminalNoRetry() {
        FailedCommandEntity entity = pending(0);
        dueAndClaimed(entity);
        doThrow(new RiskRejectedException("RISK_POSITION_LIMIT", "R001", "limit"))
                .when(orderReplayPort).placeOrder(any(), any());

        int succeeded = service.retryFailedCommands();

        assertThat(succeeded).isZero();
        assertThat(entity.getStatus()).isEqualTo(FailedCommandStatus.SUCCEEDED);
        assertThat(entity.getFailureReason()).contains("RISK_POSITION_LIMIT");
    }

    /**
     * CASE-JOB-RETRY-005：未到期指令不重放。
     * <br>Given: Repository 依 nextRetryAt ≤ now 撈不到任何指令（全部未到期）；When: retry；Then: 0、不搶撿取權、不呼叫 placeOrder。
     */
    @Test
    void JOB_RETRY_005_SKIP_FUTURE_notDueCommandIsSkipped() {
        when(failedCommandRepository.findByStatusAndNextRetryAtLessThanEqual(
                eq(FailedCommandStatus.PENDING), any(), any())).thenReturn(List.of());

        int succeeded = service.retryFailedCommands();

        assertThat(succeeded).isZero();
        verify(failedCommandRepository, never()).claimForRetry(any(), anyInt(), any(), any(), any());
        verify(orderReplayPort, never()).placeOrder(any(), any());
    }

    /**
     * CASE-CONC-001：撿取權被別的節點搶走 → 不重放、不寫回。
     * <br>Given: 撈到 CONC-001 的到期指令，但 claimForRetry 回 0（另一節點已搶到）；
     * When: retry；Then: 不呼叫 placeOrder、不 save（不覆寫對方結果）、記憶體中的 attempts 不變。
     */
    @Test
    void CONC_001_claimLost_skipsWithoutReplayOrWrite() {
        JsonNode fx = JobTestFixtures.load("retry", "CONC-001");
        FailedCommandEntity entity = JobTestFixtures.duePendingCommand(fx.get("command"));
        when(failedCommandRepository.findByStatusAndNextRetryAtLessThanEqual(
                eq(FailedCommandStatus.PENDING), any(), any())).thenReturn(List.of(entity));
        when(failedCommandRepository.claimForRetry(any(), eq(entity.getAttempts()), any(), any(),
                eq(FailedCommandStatus.PENDING))).thenReturn(0);

        int succeeded = service.retryFailedCommands();

        assertThat(succeeded).isZero();
        assertThat(entity.getAttempts()).isEqualTo(fx.get("command").get("attempts").asInt());
        verify(orderReplayPort, never()).placeOrder(any(), any());
        verify(failedCommandRepository, never()).save(any());
    }

    /**
     * CASE-IDEM-001：下游回 409（同一冪等鍵已下過單）視為成功。
     * <br>Given: IDEM-001 指令（attempts=2，再失敗就會 DEAD），placeOrder 拋 OrderAlreadyProcessedException；
     * When: retry；Then: SUCCEEDED、計入 succeeded、failureReason 留下 errorCode、不退避也不 DEAD。
     */
    @Test
    void IDEM_001_engineAlreadyProcessed_treatedAsSucceeded() {
        JsonNode fx = JobTestFixtures.load("retry", "IDEM-001");
        FailedCommandEntity entity = JobTestFixtures.duePendingCommand(fx.get("command"));
        dueAndClaimed(entity);
        String code = fx.get("engineResponse").get("body").get("errorCode").asText();
        doThrow(new OrderAlreadyProcessedException(code, "clientOrderId already exists"))
                .when(orderReplayPort).placeOrder(any(), eq(entity.getClientOrderId()));

        int succeeded = service.retryFailedCommands();

        assertThat(succeeded).isEqualTo(fx.get("expectedSucceededCount").asInt());
        assertThat(entity.getStatus()).isEqualTo(FailedCommandStatus.valueOf(fx.get("expectedStatus").asText()));
        assertThat(entity.getAttempts()).isEqualTo(fx.get("expectedAttempts").asInt());
        assertThat(entity.getFailureReason()).contains(fx.get("expectedFailureReasonContains").asText());
        verify(failedCommandRepository).save(entity);
    }

    /**
     * CASE-JOB-API-006：失敗指令列表可回空陣列。
     * <br>Given: Repository 分頁回空；When: findByStatus(null)；Then: 空列表。
     */
    @Test
    void JOB_API_006_findByStatus_null_returnsEmptyList() {
        when(failedCommandRepository.findAll(any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(org.springframework.data.domain.Page.empty());

        assertThat(service.findByStatus(null)).isEmpty();
    }
}
