package com.tomato.order;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, Long> {

    Optional<Order> findByCustomerIdAndIdempotencyKey(Long customerId, String idempotencyKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") Long id);

    @Query("select count(o) from Order o where o.riderId = :riderId and o.status not in ('DELIVERED', 'CANCELLED')")
    long countActiveByRiderId(@Param("riderId") Long riderId);

    @Query("select o from Order o where o.riderId = :riderId and o.status not in ('DELIVERED', 'CANCELLED')")
    List<Order> findActiveByRiderId(@Param("riderId") Long riderId);
}
