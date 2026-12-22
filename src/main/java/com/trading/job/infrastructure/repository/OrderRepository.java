package com.trading.job.infrastructure.repository;

import com.trading.job.domain.OrderStatus;
import com.trading.job.infrastructure.entity.OrderEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 【職責】訂單持久化存取：查詢／寫入，不含商業規則。
 * <p>【技巧】Spring Data JPA 方法命名查詢 + {@link Pageable} 批次；JOB-A 取消走 {@code @Modifying} 條件式 UPDATE。
 * <p>【概念】Repository 只回答「資料怎麼存取」；逾時門檻與可取消狀態由 Service 決定後傳入。
 */
public interface OrderRepository extends JpaRepository<OrderEntity, Long> {

    /**
     * 【職責】依客戶端訂單號查詢（冪等／重放驗證）。
     * <p>【技巧】衍生查詢 {@code findByClientOrderId}。
     * <p>【概念】clientOrderId 是跨系統對帳鍵，不是資料庫 surrogate id。
     */
    Optional<OrderEntity> findByClientOrderId(String clientOrderId);

    /**
     * 【職責】JOB-A：找出指定狀態且建立時間早於 cutoff 的訂單（分頁批次）。
     * <p>【技巧】{@code StatusIn + CreatedAtBefore + Pageable}。
     * <p>【概念】條件下推到 SQL，避免全表載入再過濾；Pageable 限制單次處理量。
     * <br>這裡讀到的狀態只是「候選」：真正取消時要以 {@link #cancelIfStillCancellable} 再比對一次（CONC-005）。
     */
    List<OrderEntity> findByStatusInAndCreatedAtBefore(
            Collection<OrderStatus> statuses, OffsetDateTime cutoff, Pageable pageable);

    /**
     * 【職責】JOB-A：只在訂單「此刻仍是可取消狀態」時改成 CANCELLED，回傳 1＝已取消、0＝已被別的寫入者（Engine）改走。
     * <p>【技巧】條件式 UPDATE 當 CAS：{@code WHERE id=:id AND status IN :cancellable}；只寫 status／rejectReason／updatedAt，
     * <br>不碰 {@code filled_quantity} 等 Engine 擁有的欄位（整筆 {@code save} 會用讀取當下的舊值覆寫全部欄位）。
     * <br>JPQL UPDATE 不觸發 {@code @UpdateTimestamp}，故 updatedAt 由呼叫端傳入。
     * <br>{@code clearAutomatically}：更新後清掉持久化上下文，避免同交易後續讀到快取裡的舊狀態。
     * <p>【概念】「讀 → 改 → save」在讀與寫之間沒有任何保護：Engine 在中間成交並 commit，save 會把 FILLED 蓋回 CANCELLED（lost update）。
     * <br>改成一句 UPDATE 後，判斷與寫入在 DB 內原子完成：H2／PostgreSQL 的 READ COMMITTED 下，UPDATE 會等待對方的列鎖，
     * <br>並以<strong>最新已提交</strong>的狀態重新評估 WHERE；狀態已是 FILLED 就更新 0 筆。不需要改 schema（不加 {@code @Version}）。
     *
     * @param id          訂單 ID
     * @param cancellable 允許被取消的狀態集合（由 Service 決定）
     * @param cancelled   目標狀態（CANCELLED）
     * @param reason      取消原因（寫入 reject_reason）
     * @param now         更新時間
     * @return 更新筆數（0 或 1）
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE OrderEntity o SET o.status = :cancelled, o.rejectReason = :reason, o.updatedAt = :now "
            + "WHERE o.id = :id AND o.status IN :cancellable")
    int cancelIfStillCancellable(@Param("id") Long id,
                                 @Param("cancellable") Collection<OrderStatus> cancellable,
                                 @Param("cancelled") OrderStatus cancelled,
                                 @Param("reason") String reason,
                                 @Param("now") OffsetDateTime now);
}
