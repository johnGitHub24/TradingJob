package com.trading.job.application;

import com.trading.job.config.JobProperties;
import com.trading.job.domain.OrderEventType;
import com.trading.job.domain.OrderSide;
import com.trading.job.domain.OrderStatus;
import com.trading.job.infrastructure.entity.OrderEntity;
import com.trading.job.infrastructure.repository.OrderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 【職責】{@link StaleOrderCancellationService} 單元測試：覆蓋 JOB-A 取消、空結果、批次、狀態過濾與 Engine 併發略過（CONC-005）。
 * <p>【技巧】Mockito {@code @ExtendWith}；ArgumentCaptor 驗證查詢／條件式取消的狀態集合。
 * <p>【概念】不碰真實 DB，專注「取消規則與副作用（條件式取消／事件）」是否正確；條件式 UPDATE 的原子性只在真 DB 成立（整合層）。
 * <p>【技巧驗證】僅掃描 NEW／PARTIALLY_FILLED；空結果不寫庫；條件式取消回 0 不寫事件、不計數。
 */
@ExtendWith(MockitoExtension.class)
class StaleOrderCancellationServiceTest {

    @Mock
    private OrderRepository orderRepository;

    @Mock
    private OrderEventService orderEventService;

    @Mock
    private JobLockService jobLockService;

    private final JobProperties jobProperties = new JobProperties();

    private StaleOrderCancellationService service;

    @BeforeEach
    void setUp() {
        service = new StaleOrderCancellationService(orderRepository, orderEventService, jobProperties, jobLockService);
        JobLockTestSupport.lockAlwaysAcquired(jobLockService);
    }

    /**
     * CONC-002 單元層（與 {@code JobMutualExclusionIntegrationTest} 成對）：
     * <br>Given: 另一節點持有 JOB-A 租約（runExclusively 回 empty）；When: cancelStaleOrders；Then: 0、不查詢不寫庫。
     */
    @Test
    void CONC_002_lockHeldByOtherNode_skipsWithoutTouchingOrders() {
        JobLockTestSupport.lockHeldElsewhere(jobLockService);

        int cancelled = service.cancelStaleOrders();

        assertThat(cancelled).isZero();
        verify(jobLockService).runExclusively(eq(StaleOrderCancellationService.JOB_NAME), any());
        verifyNoInteractions(orderRepository, orderEventService);
    }

    /**
     * CONC-005 單元層（與 {@code StaleOrderEngineRaceIntegrationTest} 成對）：
     * <br>Given: 2 張候選逾時單，其中 1 號在讀取後已被 Engine 成交（條件式取消回 0），2 號仍可取消（回 1）；
     * <br>When: cancelStaleOrders；Then: 回 1、只替 2 號寫 CANCELLED 事件、不整筆 save（不覆寫 Engine 欄位）、無例外。
     */
    @Test
    void CONC_005_engineChangedOrderAfterRead_skipsItWithoutEventAndKeepsOthers() {
        when(orderRepository.findByStatusInAndCreatedAtBefore(any(Collection.class), any(), any()))
                .thenReturn(List.of(order(1L, OrderStatus.NEW), order(2L, OrderStatus.NEW)));
        when(orderRepository.cancelIfStillCancellable(eq(1L), any(), eq(OrderStatus.CANCELLED), any(), any()))
                .thenReturn(0);
        when(orderRepository.cancelIfStillCancellable(eq(2L), any(), eq(OrderStatus.CANCELLED), any(), any()))
                .thenReturn(1);

        int cancelled = service.cancelStaleOrders();

        assertThat(cancelled).isEqualTo(1);
        verify(orderEventService, never()).log(eq(1L), any(), any(), any(), any());
        verify(orderEventService).log(eq(2L), eq(OrderEventType.CANCELLED), isNull(), any(), isNull());
        verify(orderRepository, never()).save(any());
    }

    private OrderEntity order(long id, OrderStatus status) {
        OrderEntity o = new OrderEntity();
        o.setId(id);
        o.setSymbol("BTCUSDT");
        o.setSide(OrderSide.BUY);
        o.setQuantity(new BigDecimal("1"));
        o.setPrice(new BigDecimal("65000"));
        o.setStatus(status);
        return o;
    }

    /**
     * CASE-JOB-STALE-001：逾時訂單標記 CANCELLED 並寫事件。
     * <br>Given: 一筆 NEW 逾時單；When: cancelStaleOrders；Then: 條件式取消（只允許 NEW／PARTIALLY_FILLED → CANCELLED、原因含 timed out）
     * <br>+ CANCELLED 事件；不整筆 save。
     */
    @Test
    void JOB_STALE_001_CANCEL_marksStaleOrdersCancelledAndLogsEvent() {
        OrderEntity stale = order(1L, OrderStatus.NEW);
        when(orderRepository.findByStatusInAndCreatedAtBefore(any(Collection.class), any(), any()))
                .thenReturn(List.of(stale));
        when(orderRepository.cancelIfStillCancellable(any(), any(), any(), any(), any())).thenReturn(1);

        int cancelled = service.cancelStaleOrders();

        assertThat(cancelled).isEqualTo(1);
        ArgumentCaptor<Collection<OrderStatus>> allowed = ArgumentCaptor.forClass(Collection.class);
        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(orderRepository).cancelIfStillCancellable(eq(1L), allowed.capture(), eq(OrderStatus.CANCELLED),
                reason.capture(), any());
        assertThat(allowed.getValue()).containsExactlyInAnyOrder(OrderStatus.NEW, OrderStatus.PARTIALLY_FILLED);
        assertThat(reason.getValue()).contains("timed out");
        verify(orderRepository, never()).save(any());
        verify(orderEventService).log(eq(1L), eq(OrderEventType.CANCELLED), isNull(), any(), isNull());
    }

    /**
     * CASE-JOB-STALE-002：無逾時單回傳 0 且不寫庫。
     * <br>Given: 查詢空列表；When: cancelStaleOrders；Then: 0、不 save、不 log。
     */
    @Test
    void JOB_STALE_002_EMPTY_noStaleOrders_returnsZero() {
        when(orderRepository.findByStatusInAndCreatedAtBefore(any(Collection.class), any(), any()))
                .thenReturn(List.of());

        int cancelled = service.cancelStaleOrders();

        assertThat(cancelled).isZero();
        verify(orderRepository, never()).cancelIfStillCancellable(any(), any(), any(), any(), any());
        verify(orderRepository, never()).save(any());
        verify(orderEventService, never()).log(anyLong(), any(), any(), any(), any());
    }

    /**
     * CASE-JOB-STALE-003：批次取消多筆。
     * <br>Given: NEW + PARTIALLY_FILLED 各一（條件式取消皆回 1）；When: cancel；Then: 回傳 2、條件式取消兩次、事件兩筆。
     */
    @Test
    void JOB_STALE_003_MULTI_cancelsAllReturnedOrders() {
        when(orderRepository.findByStatusInAndCreatedAtBefore(any(Collection.class), any(), any()))
                .thenReturn(List.of(order(1L, OrderStatus.NEW), order(2L, OrderStatus.PARTIALLY_FILLED)));
        when(orderRepository.cancelIfStillCancellable(any(), any(), any(), any(), any())).thenReturn(1);

        int cancelled = service.cancelStaleOrders();

        assertThat(cancelled).isEqualTo(2);
        verify(orderRepository, times(2)).cancelIfStillCancellable(any(), any(), eq(OrderStatus.CANCELLED), any(), any());
        verify(orderEventService, times(2)).log(any(), eq(OrderEventType.CANCELLED), isNull(), any(), isNull());
    }

    /**
     * CASE-JOB-STALE-004：查詢僅掃描可取消狀態。
     * <br>Given: 任意呼叫；When: cancelStaleOrders；Then: 狀態集合為 NEW、PARTIALLY_FILLED。
     */
    @Test
    void JOB_STALE_004_onlyScansCancellableStatuses() {
        ArgumentCaptor<Collection<OrderStatus>> captor = ArgumentCaptor.forClass(Collection.class);
        when(orderRepository.findByStatusInAndCreatedAtBefore(captor.capture(), any(), any()))
                .thenReturn(List.of());

        service.cancelStaleOrders();

        assertThat(captor.getValue())
                .containsExactlyInAnyOrder(OrderStatus.NEW, OrderStatus.PARTIALLY_FILLED);
    }
}
