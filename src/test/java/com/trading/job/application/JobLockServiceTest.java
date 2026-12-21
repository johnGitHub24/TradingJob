package com.trading.job.application;

import com.trading.job.config.JobProperties;
import com.trading.job.infrastructure.repository.JobLockRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【職責】{@link JobLockService} 單元測試：搶鎖分支（接手過期列／首次 INSERT／被別人持有）與「commit 後才釋放」順序。
 * <p>【技巧】Mock {@link JobLockRepository} 回傳筆數模擬 DB 判定；Mock {@link PlatformTransactionManager}
 * <br>讓 {@code TransactionTemplate} 的 commit／rollback 可被 {@link InOrder} 觀察。
 * <p>【概念】互斥真正成立靠 DB（{@code JobMutualExclusionIntegrationTest}）；這裡守住決策邏輯與順序：
 * <br>搶不到就不執行；執行完（不論成功失敗）一定釋放；釋放一定在交易結束之後。
 */
@ExtendWith(MockitoExtension.class)
class JobLockServiceTest {

    private static final String JOB = "JOB-X";

    @Mock
    private JobLockRepository jobLockRepository;

    @Mock
    private PlatformTransactionManager transactionManager;

    private JobLockService service;

    @BeforeEach
    void setUp() {
        service = new JobLockService(jobLockRepository, new JobProperties(), transactionManager);
    }

    /**
     * CASE-LOCK-001：鎖列存在且租約已過期 → 條件式 UPDATE 回 1 → 執行 Job；交易 commit 之後才釋放。
     */
    @Test
    void LOCK_001_expiredLease_acquiredRunsWorkThenReleasesAfterCommit() {
        when(jobLockRepository.acquireIfExpired(eq(JOB), anyString(), any(), any())).thenReturn(1);

        Optional<Integer> result = service.runExclusively(JOB, () -> 7);

        assertThat(result).contains(7);
        InOrder order = inOrder(jobLockRepository, transactionManager);
        order.verify(jobLockRepository).acquireIfExpired(eq(JOB), eq(service.owner()), any(), any());
        order.verify(transactionManager).commit(any());
        order.verify(jobLockRepository).release(eq(JOB), eq(service.owner()), any());
        verify(jobLockRepository, never()).insertLock(anyString(), anyString(), any(), any());
    }

    /**
     * CASE-LOCK-002：鎖列尚不存在 → UPDATE 回 0、existsById=false → INSERT 建列並持有 → 執行 Job。
     */
    @Test
    void LOCK_002_firstRun_insertsLockRowAndRunsWork() {
        when(jobLockRepository.acquireIfExpired(eq(JOB), anyString(), any(), any())).thenReturn(0);
        when(jobLockRepository.existsById(JOB)).thenReturn(false);
        when(jobLockRepository.insertLock(eq(JOB), anyString(), any(), any())).thenReturn(1);

        Optional<String> result = service.runExclusively(JOB, () -> "ran");

        assertThat(result).contains("ran");
        verify(jobLockRepository).release(eq(JOB), eq(service.owner()), any());
    }

    /**
     * CASE-LOCK-003：另一節點持有中（UPDATE 回 0、列存在），或兩節點同時首次 INSERT 撞主鍵
     * → 回 empty、不執行 Job、不釋放（鎖不是自己的）。
     */
    @Test
    void LOCK_003_heldByOtherNode_skipsWorkAndDoesNotRelease() {
        when(jobLockRepository.acquireIfExpired(eq(JOB), anyString(), any(), any())).thenReturn(0);
        when(jobLockRepository.existsById(JOB)).thenReturn(true);
        AtomicInteger runs = new AtomicInteger();

        assertThat(service.runExclusively(JOB, runs::incrementAndGet)).isEmpty();

        when(jobLockRepository.existsById(JOB)).thenReturn(false);
        when(jobLockRepository.insertLock(eq(JOB), anyString(), any(), any()))
                .thenThrow(new DataIntegrityViolationException("duplicate job_name"));

        assertThat(service.runExclusively(JOB, runs::incrementAndGet)).isEmpty();
        assertThat(runs).hasValue(0);
        verify(jobLockRepository, never()).release(anyString(), anyString(), any());
        verify(transactionManager, never()).getTransaction(any());
    }

    /**
     * CASE-LOCK-004：Job 本體丟例外 → 交易 rollback、例外原樣外拋，鎖仍在 rollback 之後釋放（不卡到租約到期）。
     */
    @Test
    void LOCK_004_workThrows_rollsBackAndStillReleases() {
        when(jobLockRepository.acquireIfExpired(eq(JOB), anyString(), any(), any())).thenReturn(1);

        assertThatThrownBy(() -> service.runExclusively(JOB, () -> {
            throw new IllegalStateException("job failed");
        })).isInstanceOf(IllegalStateException.class).hasMessage("job failed");

        InOrder order = inOrder(transactionManager, jobLockRepository);
        order.verify(transactionManager).rollback(any());
        order.verify(jobLockRepository).release(eq(JOB), eq(service.owner()), any());
        verify(transactionManager, never()).commit(any());
    }
}
