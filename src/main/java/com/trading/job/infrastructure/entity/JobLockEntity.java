package com.trading.job.infrastructure.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.OffsetDateTime;

/**
 * 【職責】Job 層級的分散式租約鎖（{@code job_lock}）：一個 Job 一列，記錄目前由哪個節點持有、持有到何時。
 * <p>【技巧】主鍵＝{@code job_name}（如 {@code JOB-A}）；取得／釋放都走條件式 UPDATE（見 {@code JobLockRepository}），
 * <br>列不存在時以 INSERT 搶第一次，主鍵衝突即代表別的節點先搶到。
 * <p>【概念】{@code @Scheduled} 只保證單一 JVM 內不重疊；多節點部署時每個節點都會在同一個 cron 秒觸發。
 * <br>以共用 DB 的一列當「誰在跑」的唯一事實：{@code locked_until > now} 代表有人持有；
 * <br>持有者當機時租約到期即自動釋放，不需人工解鎖（與 JOB-C {@code claimForRetry} 的租約同一思路，只是粒度是整個 Job）。
 * <p>【邊界】只存鎖狀態，不含 Job 業務欄位；getter／setter 併入類別說明。
 */
@Getter
@Setter
@Entity
@Table(name = "job_lock")
public class JobLockEntity {

    @Id
    @Column(name = "job_name", length = 64)
    private String jobName;

    @Column(name = "locked_by", nullable = false, length = 128)
    private String lockedBy;

    @Column(name = "locked_at", nullable = false)
    private OffsetDateTime lockedAt;

    @Column(name = "locked_until", nullable = false)
    private OffsetDateTime lockedUntil;
}
