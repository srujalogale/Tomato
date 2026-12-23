package com.tomato.dispatch;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface OfferRepository extends JpaRepository<Offer, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Offer o where o.id = :id")
    Optional<Offer> findByIdForUpdate(@Param("id") Long id);

    @Query(value = """
            SELECT * FROM offers
            WHERE rider_id = :riderId
              AND status = 'OPEN'
              AND expires_at > NOW(6)
            ORDER BY created_at ASC, id ASC
            """, nativeQuery = true)
    List<Offer> findOpenUnexpiredByRiderId(@Param("riderId") Long riderId);

    @Query(value = """
            SELECT id, order_id, rider_id FROM offers
            WHERE status = 'OPEN'
              AND expires_at <= NOW(6)
            ORDER BY expires_at ASC, id ASC
            LIMIT 50
            """, nativeQuery = true)
    List<Object[]> findExpiredOpenOfferRefs();

    @Query(value = """
            SELECT COUNT(*) FROM offers
            WHERE order_id = :orderId
              AND status = 'OPEN'
              AND expires_at > NOW(6)
            """, nativeQuery = true)
    long countOpenUnexpiredByOrderId(@Param("orderId") Long orderId);

    @Query(value = """
            SELECT COUNT(*) FROM offers
            WHERE rider_id = :riderId
              AND status = 'OPEN'
              AND expires_at > NOW(6)
            """, nativeQuery = true)
    long countOpenUnexpiredByRiderId(@Param("riderId") Long riderId);

    @Query(value = "SELECT CASE WHEN expires_at <= NOW(6) THEN 1 ELSE 0 END FROM offers WHERE id = :offerId", nativeQuery = true)
    Integer isExpiredInDb(@Param("offerId") Long offerId);

    @Query("select o.riderId from Offer o where o.orderId = :orderId")
    Set<Long> findRiderIdsByOrderId(@Param("orderId") Long orderId);

    List<Offer> findByOrderIdOrderByCreatedAtAsc(Long orderId);

    @Query(value = "SELECT order_id, rider_id FROM offers WHERE id = :offerId", nativeQuery = true)
    List<Object[]> findOfferRefs(@Param("offerId") Long offerId);

    @Query(value = "SELECT DATE_ADD(NOW(6), INTERVAL :seconds SECOND)", nativeQuery = true)
    Timestamp dbTimePlusSeconds(@Param("seconds") long seconds);
}
