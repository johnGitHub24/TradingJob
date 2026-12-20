package com.trading.job.integration;

import com.trading.job.application.FailedCommandService;
import com.trading.job.application.OrderReplayPort;
import com.trading.job.domain.FailedCommandStatus;
import com.trading.job.infrastructure.entity.FailedCommandEntity;
import com.trading.job.infrastructure.repository.FailedCommandRepository;
import com.trading.job.infrastructure.repository.OrderEventRepository;
import com.trading.job.infrastructure.repository.OrderRepository;
import com.trading.job.support.ConcurrentRunner;
import com.trading.job.support.JobTestFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;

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
 * 【職責】Concurrency 情境（EOS {@code testing.md} §風險情境測試）：同一筆到期失敗指令被兩個排程節點同時撿到，
 * 驗證只重放一次、只建一張單、終態一致（不被另一條覆寫回 PENDING／DEAD）。
 * <p>【技巧】{@link ConcurrentRunner} 起跑槍讓 2 條執行緒同時呼叫 {@code retryFailedCommands}（等同兩個節點的 cron 同秒觸發）；
 * {@code @MockitoSpyBean} 包住進程內重放 Adapter：數呼叫次數，並在 {@code placeOrder} 內設「會合點」——
 * 先到者最多等 {@code rendezvousMillis} 讓另一條也進來。修前兩條都會到（必紅），修後只有一條到（等滿後照常完成）。
 * <p>【概念】「先 SELECT 到期列再逐筆處理」沒有撿取權（claim）：兩個節點撈到同一列，就會各下一次單；
 * 生產環境第二次會打到 Engine 的 Idempotency-Key 而回 409，再被當失敗退避，甚至把已成功的列覆寫回 PENDING。
 * <p>【成對】單元層 {@code FailedCommandServiceTest} 的 CONC-001 驗證「搶不到撿取權就不重放、不寫回」；
 * 條件式 UPDATE 的互斥只在真 DB 成立。Spy 會改變 context，故獨立一個類別。
 */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
class FailedCommandConcurrencyIntegrationTest {

    @MockitoSpyBean
    private OrderReplayPort orderReplayPort;

    @Autowired
    private FailedCommandService failedCommandService;

    @Autowired
    private FailedCommandRepository failedCommandRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private OrderEventRepository orderEventRepository;

    @BeforeEach
    void clean() {
        failedCommandRepository.deleteAll();
        orderEventRepository.deleteAll();
        orderRepository.deleteAll();
    }

    @Test
    @DisplayName("CONC-001 同一筆失敗指令被 2 個節點同時撿到 → 只重放一次、一張單、SUCCEEDED、attempts=1")
    void sameCommandPickedByTwoNodes_replayedOnce() throws Exception {
        JsonNode fx = JobTestFixtures.load("retry", "CONC-001");
        int threads = fx.get("threads").asInt();
        String clientOrderId = fx.get("command").get("clientOrderId").asText();
        FailedCommandEntity saved = failedCommandRepository.save(JobTestFixtures.duePendingCommand(fx.get("command")));

        // Given：重放時的會合點——修前兩條都會進到這裡
        CountDownLatch rendezvous = new CountDownLatch(threads);
        long waitMillis = fx.get("rendezvousMillis").asLong();
        doAnswer(inv -> {
            rendezvous.countDown();
            rendezvous.await(waitMillis, TimeUnit.MILLISECONDS);
            return inv.callRealMethod();
        }).when(orderReplayPort).placeOrder(any(), any());

        // When：兩個節點同時跑 JOB-C
        List<String> results = ConcurrentRunner.run(threads, i -> () -> {
            try {
                return "OK:" + failedCommandService.retryFailedCommands();
            } catch (Exception ex) {
                return "EX:" + ex.getClass().getSimpleName();
            }
        });

        // Then①：兩條都正常結束，合計只有一條真的重放成功
        assertThat(results).allMatch(r -> r.startsWith("OK:"), "不應有例外，實際：" + results);
        int totalSucceeded = results.stream().mapToInt(r -> Integer.parseInt(r.substring(3))).sum();
        assertThat(totalSucceeded).isEqualTo(fx.get("expectedReplayCalls").asInt());
        verify(orderReplayPort, times(fx.get("expectedReplayCalls").asInt())).placeOrder(any(), eq(clientOrderId));

        // Then②：DB 終態——只有一張單、指令 SUCCEEDED、attempts 只加一次
        long orders = orderRepository.findAll().stream()
                .filter(o -> clientOrderId.equals(o.getClientOrderId())).count();
        assertThat(orders).isEqualTo(fx.get("expectedOrders").asLong());
        FailedCommandEntity after = failedCommandRepository.findById(saved.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(FailedCommandStatus.valueOf(fx.get("expectedStatus").asText()));
        assertThat(after.getAttempts()).isEqualTo(fx.get("expectedAttempts").asInt());
    }
}
