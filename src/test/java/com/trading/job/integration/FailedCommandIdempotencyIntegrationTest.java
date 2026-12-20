package com.trading.job.integration;

import com.trading.job.application.FailedCommandService;
import com.trading.job.application.OrderReplayPort;
import com.trading.job.client.EngineOrderReplayClient;
import com.trading.job.config.EngineClientProperties;
import com.trading.job.domain.FailedCommandStatus;
import com.trading.job.infrastructure.entity.FailedCommandEntity;
import com.trading.job.infrastructure.repository.FailedCommandRepository;
import com.trading.job.support.FakeEngineServer;
import com.trading.job.support.JobTestFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【職責】Idempotency 情境（EOS {@code testing.md} §風險情境測試）：重放時下游 Engine 回 409（該 clientOrderId 已下過單），
 * 驗證 JOB-C 視為成功結案，而不是退避重試、最後誤判 DEAD。
 * <p>【技巧】用 {@link FakeEngineServer}（JDK HttpServer）＋真的 {@link EngineOrderReplayClient}（RestClient）走真 HTTP，
 * 以 {@code @Primary} 蓋掉 test profile 的進程內 Adapter；DB 用真 H2，斷言指令列的終態。
 * <p>【概念】Engine 以 {@code Idempotency-Key}＝clientOrderId 去重；第一次其實已成功、只是 Job 沒收到回應（逾時）時，
 * 重放必然拿到 409。409＝「已處理」，正確語意是 SUCCEEDED；當失敗只會白打下游並在 DEAD 佇列製造假警報。
 * <p>【成對】單元層 {@code FailedCommandServiceTest} 的 IDEM-001（Port 拋 {@code OrderAlreadyProcessedException} → SUCCEEDED）。
 */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
@Import(FailedCommandIdempotencyIntegrationTest.FakeEngineConfig.class)
class FailedCommandIdempotencyIntegrationTest {

    @Autowired
    private FailedCommandService failedCommandService;

    @Autowired
    private FailedCommandRepository failedCommandRepository;

    @Autowired
    private FakeEngineServer fakeEngine;

    @BeforeEach
    void clean() {
        failedCommandRepository.deleteAll();
        fakeEngine.reset();
    }

    @Test
    @DisplayName("IDEM-001 重放時 Engine 回 409 DUPLICATE_ORDER → 視為成功：SUCCEEDED、不退避、不進 DEAD")
    void engine409_treatedAsSucceeded() {
        JsonNode fx = JobTestFixtures.load("retry", "IDEM-001");
        JsonNode engine = fx.get("engineResponse");
        fakeEngine.respondWith(engine.get("status").asInt(), engine.get("body").toString());
        FailedCommandEntity saved = failedCommandRepository.save(JobTestFixtures.duePendingCommand(fx.get("command")));

        int succeeded = failedCommandService.retryFailedCommands();

        // Then①：真的打到 Engine 一次，且帶冪等鍵
        assertThat(fakeEngine.idempotencyKeys()).containsExactly(fx.get("command").get("clientOrderId").asText());
        // Then②：視為成功結案
        assertThat(succeeded).isEqualTo(fx.get("expectedSucceededCount").asInt());
        FailedCommandEntity after = failedCommandRepository.findById(saved.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(FailedCommandStatus.valueOf(fx.get("expectedStatus").asText()));
        assertThat(after.getAttempts()).isEqualTo(fx.get("expectedAttempts").asInt());
        assertThat(after.getFailureReason()).contains(fx.get("expectedFailureReasonContains").asText());

        // Then③：再跑一次 JOB-C 不會再撈到它（不再打 Engine）
        failedCommandService.retryFailedCommands();
        assertThat(fakeEngine.idempotencyKeys()).hasSize(1);
    }

    /**
     * 【職責】提供假 Engine 與指向它的真 REST Adapter。
     * <p>【技巧】{@code @Primary} 讓 {@link FailedCommandService} 注入這個 Adapter，而非 test profile 的進程內實作。
     */
    @TestConfiguration
    static class FakeEngineConfig {

        @Bean(destroyMethod = "close")
        FakeEngineServer fakeEngineServer() {
            return FakeEngineServer.start();
        }

        @Bean
        @Primary
        OrderReplayPort engineOrderReplayClient(FakeEngineServer fakeEngineServer) {
            EngineClientProperties props = new EngineClientProperties();
            props.setBaseUrl(fakeEngineServer.baseUrl());
            return new EngineOrderReplayClient(props);
        }
    }
}
