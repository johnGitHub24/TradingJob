package com.trading.job.integration;

import com.trading.job.application.StaleOrderCancellationService;
import com.trading.job.domain.OrderEventType;
import com.trading.job.domain.OrderSide;
import com.trading.job.domain.OrderStatus;
import com.trading.job.infrastructure.entity.OrderEntity;
import com.trading.job.infrastructure.repository.OrderEventRepository;
import com.trading.job.infrastructure.repository.OrderRepository;
import com.trading.job.support.JobTestFixtures;
import org.assertj.core.api.SoftAssertions;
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

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * 【職責】CONC-005：JOB-A（逾時取消）與 Engine（成交）同時寫同一張訂單，驗證 JOB-A 不會覆寫 Engine 已提交的結果（lost update）。
 * <p>【技巧】{@link MockitoSpyBean} 包住 {@link OrderRepository}：JOB-A 的候選查詢回傳之後（已把單讀成 NEW、交易未結束），
 * <br>在<strong>另一條執行緒、另一條連線</strong>以 {@link JdbcTemplate} 模擬 Engine 成交並 autocommit，等它完成才讓 JOB-A 繼續。
 * <br>時序固定為「JOB-A 讀 → Engine 寫並 commit → JOB-A 寫」，不靠起跑槍碰運氣，修前必紅。
 * <p>【概念】{@code job_lock}（CONC-002）只擋「兩個 JOB-A 節點」，擋不住 Engine 這個不經租約的寫入者；
 * <br>保護要落在寫入本身：條件式 UPDATE 以最新已提交狀態判斷是否仍可取消。Spy 會改變 context，故獨立一個類別。
 * <p>【成對】單元層 {@code StaleOrderCancellationServiceTest#CONC_005_*}：條件式取消回 0 → 不寫事件、不計數、不影響同批其他單。
 */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
class StaleOrderEngineRaceIntegrationTest {

    @MockitoSpyBean
    private OrderRepository orderRepository;

    @Autowired
    private OrderEventRepository orderEventRepository;

    @Autowired
    private StaleOrderCancellationService staleOrderCancellationService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void clean() {
        orderEventRepository.deleteAll();
        orderRepository.deleteAll();
    }

    /**
     * Given 2 筆逾時 NEW 單；JOB-A 讀完候選後，Engine 把第 1 張全部成交（FILLED）、第 2 張部分成交 0.4（PARTIALLY_FILLED）並 commit
     * <br>When JOB-A 繼續執行取消
     * <br>Then 無例外、回報取消 1 張；FILLED 單維持 FILLED 且無 CANCELLED 事件；部分成交單剩餘量取消、已成交量 0.4 保留
     */
    @Test
    @DisplayName("CONC-005 JOB-A 讀完逾時單後 Engine 成交並 commit → 不覆寫 FILLED、保留已成交量、只取消仍可取消的單")
    void engineFillsBetweenReadAndCancel_jobADoesNotOverwrite() throws Exception {
        JsonNode fx = JobTestFixtures.load("jobs", "CONC-005");
        Map<Long, JsonNode> orders = new LinkedHashMap<>();
        for (JsonNode o : fx.get("staleOrders")) {
            OrderEntity saved = orderRepository.save(order(o));
            jdbcTemplate.update("UPDATE orders SET created_at = ? WHERE id = ?",
                    OffsetDateTime.now().minusDays(o.get("ageDays").asLong()), saved.getId());
            orders.put(saved.getId(), o);
        }

        // Given：JOB-A 讀完候選之後，Engine 在別的連線成交並 commit，完成後 JOB-A 才往下走
        doAnswer(inv -> {
            Object candidates = callOriginal(inv);
            CompletableFuture.runAsync(() -> orders.forEach((id, o) -> jdbcTemplate.update(
                    "UPDATE orders SET status = ?, filled_quantity = ? WHERE id = ?",
                    o.get("engineStatus").asText(), o.get("engineFilledQuantity").decimalValue(), id)))
                    .get(10, TimeUnit.SECONDS);
            return candidates;
        }).when(orderRepository).findByStatusInAndCreatedAtBefore(any(), any(), any());

        // When
        int cancelled = staleOrderCancellationService.cancelStaleOrders();

        // Then：soft assertions 一次列出所有差異（回報數＋每張單的狀態／已成交量／事件數），紅燈時看得到完整症狀
        SoftAssertions softly = new SoftAssertions();
        // ①回報數只算真的取消成功的單
        softly.assertThat(cancelled).as("cancelled count").isEqualTo(fx.get("expectedTotalCancelled").asInt());
        // ②DB 終態以 Engine 已提交的結果為準；事件只寫給真的被取消的單
        orders.forEach((id, o) -> {
            String label = o.get("clientOrderId").asText();
            OrderEntity after = orderRepository.findById(id).orElseThrow();
            softly.assertThat(after.getStatus()).as("status of %s", label)
                    .isEqualTo(OrderStatus.valueOf(o.get("expectedStatus").asText()));
            softly.assertThat(after.getFilledQuantity()).as("filledQuantity of %s", label)
                    .isEqualByComparingTo(o.get("expectedFilledQuantity").decimalValue());
            long cancelEvents = orderEventRepository.findByOrderIdOrderByCreatedAtAsc(id).stream()
                    .filter(e -> e.getEvent() == OrderEventType.CANCELLED).count();
            softly.assertThat(cancelEvents).as("CANCELLED events of %s", label)
                    .isEqualTo(o.get("expectedCancelledEvents").asLong());
        });
        softly.assertAll();
    }

    /**
     * Spring Data repository 是介面的 JDK 代理，Mockito 的 {@code callRealMethod} 會因「抽象方法」失敗；
     * 改走 spy 建立時的預設 Answer（轉呼叫被包住的原始代理），讓查詢與交易攔截照常執行。
     */
    private static Object callOriginal(InvocationOnMock inv) throws Throwable {
        return Mockito.mockingDetails(inv.getMock()).getMockCreationSettings().getDefaultAnswer().answer(inv);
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
}
