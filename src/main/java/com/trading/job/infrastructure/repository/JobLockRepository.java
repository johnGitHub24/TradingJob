package com.trading.job.infrastructure.repository;

import com.trading.job.infrastructure.entity.JobLockEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;

/**
 * 【職責】{@code job_lock} 租約的原子操作：搶鎖（UPDATE／INSERT）與釋放，不含「搶不到怎麼辦」的決策。
 * <p>【技巧】三個方法都是單句 SQL＋{@code REQUIRES_NEW}：不論呼叫端有沒有交易都立即 commit，
 * <br>鎖狀態對其他節點立刻可見；回傳影響列數（1＝成功、0＝條件不符）。
 * <p>【概念】條件式 UPDATE 當 CAS：只有「租約已過期」的列會被改成本節點持有，兩個節點同時 UPDATE 只會有一個拿到 1。
 * <br>H2／PostgreSQL 皆適用，效果等價 {@code SELECT ... FOR UPDATE SKIP LOCKED}，不必引入 ShedLock 等新依賴。
 */
public interface JobLockRepository extends JpaRepository<JobLockEntity, String> {

    /**
     * 【職責】租約已過期時改由 {@code owner} 持有到 {@code until}。
     * <p>【技巧】{@code WHERE job_name = :jobName AND locked_until <= :now}；持有中的列條件不符 → 回 0。
     * <p>【概念】列不存在也回 0，由呼叫端改走 {@link #insertLock} 搶第一次。
     * @return 1＝搶到；0＝別的節點持有中或列尚不存在
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query("UPDATE JobLockEntity l SET l.lockedBy = :owner, l.lockedAt = :now, l.lockedUntil = :until "
            + "WHERE l.jobName = :jobName AND l.lockedUntil <= :now")
    int acquireIfExpired(@Param("jobName") String jobName,
                         @Param("owner") String owner,
                         @Param("now") OffsetDateTime now,
                         @Param("until") OffsetDateTime until);

    /**
     * 【職責】Job 第一次執行時建立鎖列並直接持有。
     * <p>【技巧】原生 INSERT（不走 {@code save}，避免 merge 先 SELECT 再寫的競態）；主鍵衝突丟
     * <br>{@link org.springframework.dao.DataIntegrityViolationException}＝另一節點先建好列並持有。
     * @return 1＝建立並持有
     */
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query(value = "INSERT INTO job_lock (job_name, locked_by, locked_at, locked_until) "
            + "VALUES (:jobName, :owner, :now, :until)", nativeQuery = true)
    int insertLock(@Param("jobName") String jobName,
                   @Param("owner") String owner,
                   @Param("now") OffsetDateTime now,
                   @Param("until") OffsetDateTime until);

    /**
     * 【職責】Job 跑完（交易已 commit）後釋放租約，讓下一次觸發（任一節點）可立即取得。
     * <p>【技巧】條件含 {@code locked_by = :owner}：租約若已過期被別人接手，不會誤放別人的鎖。
     * @return 1＝已釋放；0＝鎖已不屬於本節點
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query("UPDATE JobLockEntity l SET l.lockedUntil = :now WHERE l.jobName = :jobName AND l.lockedBy = :owner")
    int release(@Param("jobName") String jobName,
                @Param("owner") String owner,
                @Param("now") OffsetDateTime now);
}
