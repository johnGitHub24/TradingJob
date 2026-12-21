package com.trading.job.application;

import java.util.Optional;
import java.util.function.Supplier;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;

/**
 * 【職責】單元測試用：把 Mock 的 {@link JobLockService} 設成「一定搶到鎖」或「鎖在別的節點手上」。
 * <p>【技巧】一律用 {@code doAnswer}／{@code doReturn} 形式：覆寫既有 stub 時不會真的呼叫 Mock（避免 Supplier 為 null）；
 * <br>{@code lenient}：個別案例改成搶不到鎖時，預設 stub 沒被用到也不算 strict stubs 違規。
 * <p>【概念】Service 單元測試只關心業務規則；鎖的真實互斥由 {@code JobLockServiceTest}（單元）與
 * <br>{@code JobMutualExclusionIntegrationTest}（真 DB）驗證。
 */
final class JobLockTestSupport {

    private JobLockTestSupport() {
    }

    /** 任何 Job 名稱都搶到鎖：直接執行傳入的 Job 本體並包成 {@link Optional}。 */
    static void lockAlwaysAcquired(JobLockService jobLockService) {
        lenient().doAnswer(inv -> {
            Supplier<?> work = inv.getArgument(1);
            return Optional.ofNullable(work.get());
        }).when(jobLockService).runExclusively(anyString(), any());
    }

    /** 鎖由其他節點持有：不執行 Job 本體，回 {@link Optional#empty()}。 */
    static void lockHeldElsewhere(JobLockService jobLockService) {
        doReturn(Optional.empty()).when(jobLockService).runExclusively(anyString(), any());
    }
}
