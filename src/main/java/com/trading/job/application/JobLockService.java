package com.trading.job.application;

import com.trading.job.config.JobProperties;
import com.trading.job.infrastructure.repository.JobLockRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 【職責】讓 JOB-A／B／D 在多節點部署下「同一時間只有一個節點在跑」：搶 {@code job_lock} 租約 → 在獨立交易內執行 → commit 後釋放。
 * <p>【技巧】搶鎖＝{@link JobLockRepository#acquireIfExpired}（條件式 UPDATE），列不存在時退回 {@link JobLockRepository#insertLock}；
 * <br>Job 本體交給 {@link TransactionTemplate}（{@code REQUIRES_NEW}）執行，<strong>交易 commit 之後</strong>才在 finally 釋放。
 * <p>【概念】釋放若發生在 commit 之前，下一個節點可能在「已拿到鎖、但還讀得到舊資料」的空窗重做一次（例如再取消同一張單）；
 * <br>所以呼叫端的 Job 方法本身<strong>不可</strong>再標 {@code @Transactional}，交易邊界一律由這裡決定。
 * <br>租約（{@code trading.job.lock.lease-seconds}）只在節點當機、沒機會釋放時才會用到：到期後任一節點可接手。
 * <p>【邊界】不決定 Job 業務；搶不到鎖回 {@link Optional#empty()}，由呼叫端決定「略過」的回傳值。JOB-C 用逐筆 claim，不經此類。
 */
@Service
@Slf4j
public class JobLockService {

    private final JobLockRepository jobLockRepository;
    private final JobProperties jobProperties;
    private final TransactionTemplate jobTransaction;
    private final String owner;

    /**
     * 建構子注入鎖存取、租約設定與交易管理器。
     * <p>{@code owner}＝主機名＋程序內隨機尾碼：同主機多個程序也能區分，釋放時只放自己的鎖。
     */
    public JobLockService(JobLockRepository jobLockRepository,
                          JobProperties jobProperties,
                          PlatformTransactionManager transactionManager) {
        this.jobLockRepository = jobLockRepository;
        this.jobProperties = jobProperties;
        this.jobTransaction = new TransactionTemplate(transactionManager);
        this.jobTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.owner = resolveHost() + ":" + UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * 【職責】取得 {@code jobName} 的租約後，在獨立交易內執行 {@code work}；搶不到就不執行。
     * <p>【技巧】步驟：① 搶鎖（立即 commit）② {@code REQUIRES_NEW} 交易跑 work ③ finally 釋放（work 的交易已結束）。
     * <br>work 丟例外時交易回滾、鎖照樣釋放，例外原樣往外拋。
     * <p>【概念】回傳 {@link Optional}：empty＝別的節點正在跑（本次略過，不是錯誤）；有值＝本節點實際執行的結果。
     * @param jobName Job 識別（{@code job_lock.job_name}）
     * @param work    Job 本體；在交易內執行，不可自行再開外層交易
     * @param <T>     Job 結果型別
     * @return 本節點執行的結果；搶不到鎖時為 empty
     */
    public <T> Optional<T> runExclusively(String jobName, Supplier<T> work) {
        OffsetDateTime now = OffsetDateTime.now();
        // ----- 1) 搶租約：搶不到＝其他節點（或同節點另一個觸發）正在跑 -----
        if (!tryAcquire(jobName, now)) {
            log.info("{} skipped: lock held by another node", jobName);
            return Optional.empty();
        }
        try {
            // ----- 2) 在獨立交易內執行 Job；execute 回傳時交易已 commit -----
            return Optional.ofNullable(jobTransaction.execute(status -> work.get()));
        } finally {
            // ----- 3) commit（或 rollback）之後才釋放，下一次觸發看到的一定是已提交的結果 -----
            release(jobName);
        }
    }

    /** 目前節點在鎖表上的身分（log／測試觀察用）。 */
    public String owner() {
        return owner;
    }

    /**
     * 先嘗試接手過期的鎖列；列不存在則 INSERT 搶第一次。
     * 主鍵衝突／併發更新衝突都代表「別人先搶到」，回 false。
     */
    private boolean tryAcquire(String jobName, OffsetDateTime now) {
        OffsetDateTime until = now.plusSeconds(jobProperties.getLock().getLeaseSeconds());
        try {
            if (jobLockRepository.acquireIfExpired(jobName, owner, now, until) == 1) {
                return true;
            }
            if (jobLockRepository.existsById(jobName)) {
                return false;
            }
            return jobLockRepository.insertLock(jobName, owner, now, until) == 1;
        } catch (DataIntegrityViolationException | ConcurrencyFailureException ex) {
            return false;
        }
    }

    /** 釋放失敗只記 log：最壞情況是等租約到期，不影響本次已 commit 的結果。 */
    private void release(String jobName) {
        try {
            jobLockRepository.release(jobName, owner, OffsetDateTime.now());
        } catch (RuntimeException ex) {
            log.warn("{} lock release failed (will expire by lease): {}", jobName, ex.getMessage());
        }
    }

    private static String resolveHost() {
        String host = System.getenv("HOSTNAME");
        if (host == null || host.isBlank()) {
            host = System.getenv("COMPUTERNAME");
        }
        return host == null || host.isBlank() ? "node" : host;
    }
}
