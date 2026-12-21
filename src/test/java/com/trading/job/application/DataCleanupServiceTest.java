package com.trading.job.application;

import com.trading.job.config.JobProperties;
import com.trading.job.domain.FailedCommandStatus;
import com.trading.job.infrastructure.repository.FailedCommandRepository;
import com.trading.job.infrastructure.repository.OrderEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.Collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 【職責】{@link DataCleanupService} 單元測試：覆蓋 JOB-D 刪除筆數回傳與終態過濾邊界。
 * <p>【技巧】Mock 兩個 Repository 的 delete 回傳值；Captor 驗證狀態集合。
 * <p>【概念】清理政策「只刪終態」必須在呼叫參數上可觀測，避免誤刪 PENDING。
 * <p>【技巧驗證】CleanupResult 分項；statuses 僅 SUCCEEDED／DEAD。
 */
@ExtendWith(MockitoExtension.class)
class DataCleanupServiceTest {

    @Mock
    private OrderEventRepository orderEventRepository;

    @Mock
    private FailedCommandRepository failedCommandRepository;

    @Mock
    private JobLockService jobLockService;

    private final JobProperties jobProperties = new JobProperties();

    private DataCleanupService service;

    @BeforeEach
    void setUp() {
        service = new DataCleanupService(orderEventRepository, failedCommandRepository, jobProperties, jobLockService);
        JobLockTestSupport.lockAlwaysAcquired(jobLockService);
    }

    /**
     * CONC-004 單元層（與 {@code JobMutualExclusionIntegrationTest} 成對）：
     * <br>Given: 另一節點持有 JOB-D 租約；When: cleanup；Then: CleanupResult(0,0)、不執行任何 DELETE。
     */
    @Test
    void CONC_004_lockHeldByOtherNode_skipsWithoutDeleting() {
        JobLockTestSupport.lockHeldElsewhere(jobLockService);

        DataCleanupService.CleanupResult result = service.cleanup();

        assertThat(result.deletedOrderEvents()).isZero();
        assertThat(result.deletedFailedCommands()).isZero();
        verify(jobLockService).runExclusively(eq(DataCleanupService.JOB_NAME), any());
        verifyNoInteractions(orderEventRepository, failedCommandRepository);
    }

    /**
     * CASE-JOB-CLEAN-001：清理回傳事件與失敗指令刪除筆數。
     * <br>Given: Repository 分別回 7、3；When: cleanup；Then: CleanupResult(7,3)。
     */
    @Test
    void JOB_CLEAN_001_EVENTS_deletesExpiredEventsAndCommands() {
        when(orderEventRepository.deleteByCreatedAtBefore(any())).thenReturn(7);
        when(failedCommandRepository.deleteByStatusInAndUpdatedAtBefore(any(), any())).thenReturn(3);

        DataCleanupService.CleanupResult result = service.cleanup();

        assertThat(result.deletedOrderEvents()).isEqualTo(7);
        assertThat(result.deletedFailedCommands()).isEqualTo(3);
    }

    /**
     * CASE-JOB-CLEAN-002：僅清除終態失敗指令（SUCCEEDED／DEAD）。
     * <br>Given: 任意 cleanup；When: 呼叫刪除；Then: 傳入狀態集合僅含 SUCCEEDED、DEAD。
     */
    @Test
    void JOB_CLEAN_002_onlyPurgesTerminalFailedCommands() {
        when(orderEventRepository.deleteByCreatedAtBefore(any())).thenReturn(0);
        ArgumentCaptor<Collection<FailedCommandStatus>> captor = ArgumentCaptor.forClass(Collection.class);
        when(failedCommandRepository.deleteByStatusInAndUpdatedAtBefore(captor.capture(), any(OffsetDateTime.class)))
                .thenReturn(0);

        service.cleanup();

        assertThat(captor.getValue())
                .containsExactlyInAnyOrder(FailedCommandStatus.SUCCEEDED, FailedCommandStatus.DEAD);
    }

    /**
     * CASE-JOB-CLEAN-003：清除過期終態失敗指令、保留 PENDING。
     * <br>Given: Repository 回報刪 2 筆失敗指令；When: cleanup；Then: deletedFailedCommands=2 且傳入狀態不含 PENDING。
     */
    @Test
    void JOB_CLEAN_003_FAILED_COMMANDS_purgesTerminalKeepsPendingOutOfFilter() {
        when(orderEventRepository.deleteByCreatedAtBefore(any())).thenReturn(0);
        ArgumentCaptor<Collection<FailedCommandStatus>> captor = ArgumentCaptor.forClass(Collection.class);
        when(failedCommandRepository.deleteByStatusInAndUpdatedAtBefore(captor.capture(), any(OffsetDateTime.class)))
                .thenReturn(2);

        DataCleanupService.CleanupResult result = service.cleanup();

        assertThat(result.deletedFailedCommands()).isEqualTo(2);
        assertThat(captor.getValue()).doesNotContain(FailedCommandStatus.PENDING);
        assertThat(captor.getValue())
                .containsExactlyInAnyOrder(FailedCommandStatus.SUCCEEDED, FailedCommandStatus.DEAD);
    }
}
