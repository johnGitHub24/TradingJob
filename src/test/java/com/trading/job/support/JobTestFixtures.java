package com.trading.job.support;

import com.trading.job.domain.FailedCommandStatus;
import com.trading.job.domain.OrderSide;
import com.trading.job.infrastructure.entity.FailedCommandEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.OffsetDateTime;

/**
 * 【職責】從 {@code docs/test-data/{domain}/{caseId}.json} 載入風險情境測試素材，並組出失敗指令實體。
 * <p>【技巧】路徑相對專案根（Gradle 測試工作目錄）；單元與整合層共用同一份 JSON（EOS {@code testing.md} §Fixture）。
 * <p>【概念】Case ID 與檔名對齊：執行緒數、指令內容、下游回應改 JSON 即可，不動測試程式；
 * 每案用專用 {@code clientOrderId}，避免與其他案例的資料互相干擾。
 */
public final class JobTestFixtures {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JobTestFixtures() {
    }

    /**
     * 【職責】載入指定 domain 與 Case ID 的 JSON 樹。
     *
     * @param domain 子目錄（如 retry）
     * @param caseId 不含副檔名的案例檔名（如 CONC-001）
     */
    public static JsonNode load(String domain, String caseId) {
        Path path = Paths.get("docs", "test-data", domain, caseId + ".json");
        try {
            return MAPPER.readTree(Files.readString(path));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot load fixture: " + domain + "/" + caseId, e);
        }
    }

    /**
     * 【職責】依 fixture 的 {@code command} 節點組出一筆「已到期」的 PENDING 失敗指令（尚未落庫）。
     * <p>【技巧】{@code nextRetryAt} 一律設為現在減 5 秒，確保會被 JOB-C 撈到。
     */
    public static FailedCommandEntity duePendingCommand(JsonNode command) {
        FailedCommandEntity e = new FailedCommandEntity();
        e.setCommandId(command.get("commandId").asText());
        e.setClientOrderId(command.get("clientOrderId").asText());
        e.setSymbol(command.get("symbol").asText());
        e.setSide(OrderSide.valueOf(command.get("side").asText()));
        e.setQuantity(command.get("quantity").decimalValue());
        e.setPrice(command.get("price").decimalValue());
        e.setFailureReason(command.path("failureReason").asText(null));
        e.setAttempts(command.get("attempts").asInt());
        e.setStatus(FailedCommandStatus.PENDING);
        e.setNextRetryAt(OffsetDateTime.now().minusSeconds(5));
        return e;
    }
}
