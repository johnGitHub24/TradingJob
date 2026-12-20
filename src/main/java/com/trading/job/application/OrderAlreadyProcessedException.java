package com.trading.job.application;

/**
 * 【職責】表示下游 Engine 已處理過同一冪等鍵（clientOrderId）的下單：JOB-C 應視為成功結案。
 * <p>【技巧】自訂 {@link RuntimeException}，攜帶 errorCode（如 {@code DUPLICATE_ORDER}）供寫入 failureReason 留痕。
 * <p>【概念】冪等語意：第一次下單其實成功、只是 Job 沒收到回應（逾時／斷線）時，重放必然拿到 409。
 * 409＝「已經做過了」，不是「失敗再試」；當失敗只會白打下游、最後在 DEAD 佇列製造假警報（IDEM-001）。
 * <p>【邊界】不負責 HTTP 狀態碼對應（由 client 在收到 409 時拋出本例外）。
 */
public class OrderAlreadyProcessedException extends RuntimeException {

    private final String errorCode;

    /**
     * 【職責】建立「已處理」例外。
     *
     * @param errorCode 下游錯誤代碼（如 DUPLICATE_ORDER）
     * @param detail    人類可讀說明
     */
    public OrderAlreadyProcessedException(String errorCode, String detail) {
        super(detail);
        this.errorCode = errorCode;
    }

    /** 下游回傳的錯誤代碼。 */
    public String getErrorCode() {
        return errorCode;
    }
}
