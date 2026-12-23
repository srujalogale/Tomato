package com.tomato.dispatch;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface DispatchJobRepository extends JpaRepository<DispatchJob, Long> {

    @Query(value = """
            SELECT * FROM dispatch_jobs
            WHERE status = 'PENDING'
              AND run_after <= NOW(6)
            ORDER BY run_after ASC, id ASC
            LIMIT 1
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<DispatchJob> claimNextPendingJob();

    @Modifying
    @Query(value = """
            UPDATE dispatch_jobs
            SET status = 'DONE', updated_at = NOW(6)
            WHERE order_id = :orderId AND status = 'PENDING'
            """, nativeQuery = true)
    void markPendingJobsDoneForOrder(@Param("orderId") Long orderId);

    long countByOrderIdAndStatus(Long orderId, DispatchJobStatus status);
}
