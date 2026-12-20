package com.trading.job.infrastructure.repository;

import com.trading.job.domain.FailedCommandStatus;
import com.trading.job.infrastructure.entity.FailedCommandEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;

/**
 * 【職責】失敗指令 DLQ 持久化存取：查詢／寫入／批次刪除，不含商業規則。
 * <p>【技巧】衍生查詢（到期重試）+ {@code @Modifying} 終態清理。
 * <p>【概念】「誰該重試」用 status + nextRetryAt 表達；清理條件由 Service 傳入終態集合。
 */
public interface FailedCommandRepository extends JpaRepository<FailedCommandEntity, Long> {

    /**
     * 【職責】JOB-C：撈取到期可重試的指令（狀態 + nextRetryAt ≤ now）。
     * <p>【技巧】{@code LessThanEqual} + {@link Pageable}。
     * <p>【概念】未到期列不會被撈到，等同排程退避。
     */
    List<FailedCommandEntity> findByStatusAndNextRetryAtLessThanEqual(
            FailedCommandStatus status, OffsetDateTime now, Pageable pageable);

    /**
     * 【職責】JOB-C 撿取權（claim）：條件式 UPDATE 搶下一筆到期指令，回傳 1＝搶到、0＝別的節點已搶走（CONC-001）。
     * <p>【技巧】CAS：{@code WHERE status=PENDING AND attempts=:expectedAttempts AND nextRetryAt<=:now}；
     * 成功時 attempts+1 並把 nextRetryAt 推到 {@code leaseUntil}（租約），其他節點再撈就不算「到期」。
     * 自帶 {@code @Transactional}：呼叫端不開外層交易，UPDATE 立即 commit，撿取權對其他節點立刻可見。
     * <p>【概念】等價於 {@code SELECT ... FOR UPDATE SKIP LOCKED} 的效果，但只靠一句 UPDATE 回傳筆數，H2／PostgreSQL 皆適用；
     * 節點當機時租約到期自動釋放（類似 SQS visibility timeout），不需要人工解鎖。
     *
     * @return 更新筆數（0 或 1）
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional
    @Query("UPDATE FailedCommandEntity f SET f.attempts = f.attempts + 1, f.nextRetryAt = :leaseUntil, f.updatedAt = :now "
            + "WHERE f.id = :id AND f.status = :pending AND f.attempts = :expectedAttempts AND f.nextRetryAt <= :now")
    int claimForRetry(@Param("id") Long id,
                      @Param("expectedAttempts") int expectedAttempts,
                      @Param("now") OffsetDateTime now,
                      @Param("leaseUntil") OffsetDateTime leaseUntil,
                      @Param("pending") FailedCommandStatus pending);

    /**
     * 【職責】依狀態分頁查詢（API 列表）。
     * <p>【技巧】衍生查詢 + Pageable。
     * <p>【概念】列表必帶上限，避免一次載入整張 DLQ。
     */
    List<FailedCommandEntity> findByStatus(FailedCommandStatus status, Pageable pageable);

    /**
     * 【職責】JOB-D：刪除指定終態且更新時間早於 cutoff 的指令。
     * <p>【技巧】JPQL {@code IN :statuses AND updatedAt < :cutoff}。
     * <p>【概念】PENDING 不在 statuses 內就不會被刪，保護重試佇列。
     *
     * @return 刪除筆數
     */
    @Modifying
    @Query("DELETE FROM FailedCommandEntity f WHERE f.status IN :statuses AND f.updatedAt < :cutoff")
    int deleteByStatusInAndUpdatedAtBefore(
            @Param("statuses") Collection<FailedCommandStatus> statuses,
            @Param("cutoff") OffsetDateTime cutoff);
}
