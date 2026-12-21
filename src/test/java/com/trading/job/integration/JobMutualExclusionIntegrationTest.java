package com.trading.job.integration;

import com.trading.job.application.DataCleanupService;
import com.trading.job.application.OrderEventService;
import com.trading.job.application.PnlSnapshotService;
import com.trading.job.application.StaleOrderCancellationService;
import com.trading.job.domain.OrderEventType;
import com.trading.job.domain.OrderSide;
import com.trading.job.domain.OrderStatus;
import com.trading.job.infrastructure.entity.OrderEntity;
import com.trading.job.infrastructure.entity.OrderEventEntity;
import com.trading.job.infrastructure.entity.PositionEntity;
import com.trading.job.infrastructure.repository.FailedCommandRepository;
import com.trading.job.infrastructure.repository.OrderEventRepository;
import com.trading.job.infrastructure.repository.OrderRepository;
import com.trading.job.infrastructure.repository.PnlSnapshotRepository;
import com.trading.job.infrastructure.repository.PositionRepository;
import com.trading.job.support.ConcurrentRunner;
import com.trading.job.support.JobTestFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 【職責】JOB-A／B／D 多節點互斥的風險情境（EOS {@code testing.md} §風險情境測試）：
 * <br>兩個節點（執行緒）同一瞬間觸發同一個 Job，結果必須等同只跑一次。
 * <p>【技巧】{@link ConcurrentRunner} 起跑槍讓 2 條執行緒同時呼叫 Service；{@link MockitoSpyBean} 在各 Job
 * <br>「讀完、還沒寫」的位置設會合點（先到者最多等 {@code rendezvousMillis} 讓另一條也進來）：
 * <br>修前兩條必定同時處於 Job 內部（必紅）；修後只有搶到 {@code job_lock} 的那條會到（等滿後照常完成）。
 * <br>JOB-A 會合點＝寫 CANCELLED 事件；JOB-B＝查完「當日是否已快照」之後；JOB-D＝執行事件 DELETE 之前。
 * <p>【概念】{@code @Scheduled} 只保證「單一 JVM 內」不重疊；多節點部署（或排程＋手動 API）時，
 * <br>每個節點都會在同一個 cron 秒觸發。互斥要靠共用 DB 的租約，只在真 DB＋真併發下成立，故為整合主證；
 * <br>Spy 會改變 Spring context，獨立一個類別。
 */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
class JobMutualExclusionIntegrationTest {

    @MockitoSpyBean
    private OrderEventService orderEventService;

    @MockitoSpyBean
    private PnlSnapshotRepository pnlSnapshotRepository;

    @MockitoSpyBean
    private OrderEventRepository orderEventRepository;

    @Autowired
    private StaleOrderCancellationService staleOrderCancellationService;
    @Autowired
    private PnlSnapshotService pnlSnapshotService;
    @Autowired
    private DataCleanupService dataCleanupService;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private PositionRepository positionRepository;
    @Autowired
    private FailedCommandRepository failedCommandRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void clean() {
        orderEventRepository.deleteAll();
        orderRepository.deleteAll();
        pnlSnapshotRepository.deleteAll();
        positionRepository.deleteAll();
        failedCommandRepository.deleteAll();
    }

    /**
     * Given 2 筆逾時 NEW 訂單；寫 CANCELLED 事件處設會合點
     * <br>When 2 個節點同時跑 JOB-A
     * <br>Then 兩條都無例外；合計取消 2 筆；每張單只 1 筆 CANCELLED 事件、狀態 CANCELLED
     */
    @Test
    @DisplayName("CONC-002 JOB-A 兩節點同時逾時取消 → 每張單只取消一次、只 1 筆 CANCELLED 事件")
    void staleOrderCancellation_twoNodes_cancelsOnce() throws Exception {
        JsonNode fx = JobTestFixtures.load("jobs", "CONC-002");
        int threads = fx.get("threads").asInt();
        List<Long> orderIds = new ArrayList<>();
        for (JsonNode o : fx.get("staleOrders")) {
            OrderEntity saved = orderRepository.save(order(o));
            jdbcTemplate.update("UPDATE orders SET created_at = ? WHERE id = ?",
                    OffsetDateTime.now().minusDays(o.get("ageDays").asLong()), saved.getId());
            orderIds.add(saved.getId());
        }
        CountDownLatch rendezvous = new CountDownLatch(threads);
        long waitMillis = fx.get("rendezvousMillis").asLong();
        doAnswer(inv -> {
            rendezvous.countDown();
            rendezvous.await(waitMillis, TimeUnit.MILLISECONDS);
            return inv.callRealMethod();
        }).when(orderEventService).log(any(), eq(OrderEventType.CANCELLED), any(), any(), any());

        List<String> results = ConcurrentRunner.run(threads, i -> () -> {
            try {
                return "OK:" + staleOrderCancellationService.cancelStaleOrders();
            } catch (Exception ex) {
                return "EX:" + ex.getClass().getSimpleName();
            }
        });

        assertThat(results).allMatch(r -> r.startsWith("OK:"), "不應有例外，實際：" + results);
        assertThat(sumOk(results)).isEqualTo(fx.get("expectedTotalCancelled").asInt());
        for (Long id : orderIds) {
            assertThat(orderRepository.findById(id).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
            long cancelEvents = orderEventRepository.findByOrderIdOrderByCreatedAtAsc(id).stream()
                    .filter(e -> e.getEvent() == OrderEventType.CANCELLED).count();
            assertThat(cancelEvents).isEqualTo(fx.get("expectedCancelledEventsPerOrder").asLong());
        }
    }

    /**
     * Given 2 筆持倉；查完「當日是否已快照」後設會合點
     * <br>When 2 個節點同時跑 JOB-B
     * <br>Then 兩條都無例外；合計寫 2 列；每個（今日, 標的）只 1 列
     */
    @Test
    @DisplayName("CONC-003 JOB-B 兩節點同時寫 PnL 快照 → 同日同標的只 1 列")
    void pnlSnapshot_twoNodes_writesOncePerSymbol() throws Exception {
        JsonNode fx = JobTestFixtures.load("jobs", "CONC-003");
        int threads = fx.get("threads").asInt();
        List<String> symbols = new ArrayList<>();
        for (JsonNode p : fx.get("positions")) {
            positionRepository.save(position(p));
            symbols.add(p.get("symbol").asText());
        }
        CountDownLatch rendezvous = new CountDownLatch(threads);
        long waitMillis = fx.get("rendezvousMillis").asLong();
        doAnswer(inv -> {
            Object result = callOriginal(inv);
            rendezvous.countDown();
            rendezvous.await(waitMillis, TimeUnit.MILLISECONDS);
            return result;
        }).when(pnlSnapshotRepository).findBySnapshotDateAndSymbol(any(), any());

        List<String> results = ConcurrentRunner.run(threads, i -> () -> {
            try {
                return "OK:" + pnlSnapshotService.captureSnapshot();
            } catch (Exception ex) {
                return "EX:" + ex.getClass().getSimpleName();
            }
        });

        assertThat(results).allMatch(r -> r.startsWith("OK:"), "不應有例外，實際：" + results);
        assertThat(sumOk(results)).isEqualTo(fx.get("expectedTotalWritten").asInt());
        for (String symbol : symbols) {
            assertThat(pnlSnapshotRepository.findBySnapshotDateAndSymbol(LocalDate.now(), symbol))
                    .hasSize(fx.get("expectedRowsPerSymbol").asInt());
        }
    }

    /**
     * Given 3 筆過期訂單事件；事件 DELETE 執行前設會合點
     * <br>When 2 個節點同時跑 JOB-D
     * <br>Then 兩條都無例外；DELETE 只執行 1 次；合計刪 3 筆、表內不剩過期事件
     */
    @Test
    @DisplayName("CONC-004 JOB-D 兩節點同時清理 → 刪除只執行一次、刪除筆數不重複計")
    void cleanup_twoNodes_deletesOnce() throws Exception {
        JsonNode fx = JobTestFixtures.load("jobs", "CONC-004");
        int threads = fx.get("threads").asInt();
        for (int i = 0; i < fx.get("expiredEvents").asInt(); i++) {
            OrderEventEntity e = new OrderEventEntity();
            e.setOrderId(1000L + i);
            e.setEvent(OrderEventType.RECEIVED);
            OrderEventEntity saved = orderEventRepository.save(e);
            jdbcTemplate.update("UPDATE order_events SET created_at = ? WHERE id = ?",
                    OffsetDateTime.now().minusDays(fx.get("expiredAgeDays").asLong()), saved.getId());
        }
        CountDownLatch rendezvous = new CountDownLatch(threads);
        long waitMillis = fx.get("rendezvousMillis").asLong();
        doAnswer(inv -> {
            rendezvous.countDown();
            rendezvous.await(waitMillis, TimeUnit.MILLISECONDS);
            return callOriginal(inv);
        }).when(orderEventRepository).deleteByCreatedAtBefore(any());

        List<String> results = ConcurrentRunner.run(threads, i -> () -> {
            try {
                return "OK:" + dataCleanupService.cleanup().deletedOrderEvents();
            } catch (Exception ex) {
                return "EX:" + ex.getClass().getSimpleName();
            }
        });

        assertThat(results).allMatch(r -> r.startsWith("OK:"), "不應有例外，實際：" + results);
        verify(orderEventRepository, times(fx.get("expectedDeleteCalls").asInt())).deleteByCreatedAtBefore(any());
        assertThat(sumOk(results)).isEqualTo(fx.get("expectedTotalDeletedEvents").asInt());
        assertThat(orderEventRepository.count()).isZero();
    }

    /**
     * Spring Data repository 是介面的 JDK 代理，Mockito 的 {@code callRealMethod} 會因「抽象方法」失敗；
     * 改走 spy 建立時的預設 Answer（轉呼叫被包住的原始代理），讓 JPQL／交易攔截照常執行。
     */
    private static Object callOriginal(InvocationOnMock inv) throws Throwable {
        return Mockito.mockingDetails(inv.getMock()).getMockCreationSettings().getDefaultAnswer().answer(inv);
    }

    private static int sumOk(List<String> results) {
        return results.stream().mapToInt(r -> Integer.parseInt(r.substring(3))).sum();
    }

    private static OrderEntity order(JsonNode o) {
        OrderEntity e = new OrderEntity();
        e.setClientOrderId(o.get("clientOrderId").asText());
        e.setSymbol(o.get("symbol").asText());
        e.setSide(OrderSide.valueOf(o.get("side").asText()));
        e.setQuantity(o.get("quantity").decimalValue());
        e.setPrice(o.get("price").decimalValue());
        e.setStatus(OrderStatus.NEW);
        return e;
    }

    private static PositionEntity position(JsonNode p) {
        PositionEntity e = new PositionEntity();
        e.setSymbol(p.get("symbol").asText());
        e.setQuantity(p.get("quantity").decimalValue());
        e.setAvgPrice(p.get("avgPrice").decimalValue());
        e.setMarkPrice(p.get("markPrice").decimalValue());
        e.setUnrealizedPnl(p.get("unrealizedPnl").decimalValue());
        return e;
    }
}
