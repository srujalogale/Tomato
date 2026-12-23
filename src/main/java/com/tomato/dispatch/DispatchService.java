package com.tomato.dispatch;

import com.tomato.auth.Role;
import com.tomato.auth.User;
import com.tomato.auth.UserRepository;
import com.tomato.common.error.ApiException;
import com.tomato.dispatch.dto.RiderOffersResponse;
import com.tomato.order.Order;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import com.tomato.rider.RiderLocationService;
import com.tomato.tracking.TrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Lock order invariant across ALL transactions (worker, expiry job, accept):
 *   ORDER row -> RIDER (users) row -> OFFER row
 * Keeping every path in this exact order prevents InnoDB deadlocks.
 */
@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final OfferRepository offerRepository;
    private final DispatchJobRepository jobRepository;
    private final OrderRepository orderRepository;
    private final UserRepository userRepository;
    private final RiderLocationService locationService;
    private final TrackingService trackingService;
    private final TransactionTemplate newReadCommittedTx;
    private final double radiusKm;
    private final long offerTimeoutSeconds;
    private final long retryDelaySeconds;

    public DispatchService(
            OfferRepository offerRepository,
            DispatchJobRepository jobRepository,
            OrderRepository orderRepository,
            UserRepository userRepository,
            RiderLocationService locationService,
            TrackingService trackingService,
            PlatformTransactionManager transactionManager,
            @Value("${app.dispatch.radius-km:5.0}") double radiusKm,
            @Value("${app.dispatch.offer-timeout-seconds:30}") long offerTimeoutSeconds,
            @Value("${app.dispatch.retry-delay-seconds:2}") long retryDelaySeconds
    ) {
        this.offerRepository = offerRepository;
        this.jobRepository = jobRepository;
        this.orderRepository = orderRepository;
        this.userRepository = userRepository;
        this.locationService = locationService;
        this.trackingService = trackingService;
        this.newReadCommittedTx = new TransactionTemplate(transactionManager);
        this.newReadCommittedTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.newReadCommittedTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.radiusKm = radiusKm;
        this.offerTimeoutSeconds = offerTimeoutSeconds;
        this.retryDelaySeconds = retryDelaySeconds;
    }

    /**
     * Enqueues a dispatch job using MySQL DB time. Called inside the READY transition transaction.
     */
    public void enqueueDispatchJob(Long orderId) {
        Instant runAfter = offerRepository.dbTimePlusSeconds(0).toInstant();
        jobRepository.save(new DispatchJob(orderId, runAfter));
    }

    /**
     * Scans expired OPEN offer IDs with a non-locking projection, then expires each one
     * in its own transaction locking strictly: ORDER -> RIDER -> OFFER.
     */
    public int expireOffers() {
        List<Object[]> refs = offerRepository.findExpiredOpenOfferRefs();
        int expiredCount = 0;
        for (Object[] row : refs) {
            Long offerId = ((Number) row[0]).longValue();
            Long orderId = ((Number) row[1]).longValue();
            Long riderId = ((Number) row[2]).longValue();
            Boolean expired = newReadCommittedTx.execute(status -> expireSingleOffer(offerId, orderId, riderId));
            if (Boolean.TRUE.equals(expired)) {
                expiredCount++;
            }
        }
        return expiredCount;
    }

    private boolean expireSingleOffer(Long offerId, Long orderId, Long riderId) {
        // 1. Lock ORDER row first.
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        // 2. Lock RIDER row second.
        userRepository.findByIdForUpdate(riderId);
        // 3. Lock OFFER row third (fresh from MySQL — no prior entity load).
        Offer offer = offerRepository.findByIdForUpdate(offerId).orElse(null);
        if (offer == null || offer.getStatus() != OfferStatus.OPEN) {
            return false;
        }
        Integer expiredFlag = offerRepository.isExpiredInDb(offerId);
        if (expiredFlag == null || expiredFlag != 1) {
            return false;
        }

        offer.expire();
        offerRepository.save(offer);

        if (order != null && order.getStatus() == OrderStatus.READY && order.getRiderId() == null) {
            enqueueDispatchJob(order.getId());
        }
        return true;
    }

    /**
     * Claims and processes ONE pending dispatch job using FOR UPDATE SKIP LOCKED.
     * Lock order: dispatch_jobs (disjoint queue table) -> ORDER -> RIDER (single chosen) -> OFFER (insert).
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean processNextJob() {
        Optional<DispatchJob> claimed = jobRepository.claimNextPendingJob();
        if (claimed.isEmpty()) {
            return false;
        }
        DispatchJob job = claimed.get();

        // 1. Lock ORDER row first.
        Order order = orderRepository.findByIdForUpdate(job.getOrderId()).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            job.markDone();
            jobRepository.save(job);
            return true;
        }

        // Never create a second open offer for the same order.
        if (offerRepository.countOpenUnexpiredByOrderId(order.getId()) > 0) {
            job.markDone();
            jobRepository.save(job);
            return true;
        }

        User restaurant = userRepository.findById(order.getRestaurantId()).orElse(null);
        if (restaurant == null || restaurant.getLat() == null || restaurant.getLng() == null) {
            retryLater(job, "Restaurant location missing");
            return true;
        }

        List<Long> candidates = locationService.findNearestOnlineRiders(
                restaurant.getLat(),
                restaurant.getLng(),
                radiusKm
        );
        Set<Long> alreadyOffered = offerRepository.findRiderIdsByOrderId(order.getId());

        // Pick the nearest candidate that currently looks free (non-locking scan).
        Long chosenRiderId = null;
        for (Long riderId : candidates) {
            if (alreadyOffered.contains(riderId)) {
                continue;
            }
            User candidate = userRepository.findById(riderId).orElse(null);
            if (candidate == null || candidate.getRole() != Role.RIDER || candidate.getCapacity() == null) {
                continue;
            }
            long committedLoad = orderRepository.countActiveByRiderId(riderId)
                    + offerRepository.countOpenUnexpiredByRiderId(riderId);
            if (committedLoad < candidate.getCapacity()) {
                chosenRiderId = riderId;
                break;
            }
        }

        if (chosenRiderId == null) {
            // No eligible rider right now -> re-queue and retry. Never drop the order.
            retryLater(job, "No eligible online rider within " + radiusKm + " km");
            return true;
        }

        // 2. Lock only the single chosen RIDER row (prevents multi-rider lock-order cycles).
        User lockedRider = userRepository.findByIdForUpdate(chosenRiderId).orElse(null);
        if (lockedRider == null || lockedRider.getRole() != Role.RIDER || lockedRider.getCapacity() == null) {
            retryImmediately(job, "Chosen rider no longer valid");
            return true;
        }

        // Re-check active orders + open unexpired offers after acquiring the rider lock.
        long lockedLoad = orderRepository.countActiveByRiderId(chosenRiderId)
                + offerRepository.countOpenUnexpiredByRiderId(chosenRiderId);
        if (lockedLoad >= lockedRider.getCapacity()) {
            retryImmediately(job, "Chosen rider filled up before offer creation");
            return true;
        }

        // 3. Create OFFER row (enforces single open offer via uk_offers_single_open_order).
        try {
            Instant expiresAt = offerRepository.dbTimePlusSeconds(offerTimeoutSeconds).toInstant();
            offerRepository.saveAndFlush(new Offer(order.getId(), chosenRiderId, expiresAt));
            job.markDone();
            jobRepository.save(job);
            return true;
        } catch (DataIntegrityViolationException ex) {
            log.debug("Offer race for order {}: {}", order.getId(), ex.getMessage());
            if (offerRepository.countOpenUnexpiredByOrderId(order.getId()) > 0) {
                job.markDone();
                jobRepository.save(job);
            } else {
                retryImmediately(job, "Offer insert race; retrying");
            }
            return true;
        }
    }

    @Transactional(readOnly = true)
    public RiderOffersResponse getOpenOffersForRider(Long riderId) {
        List<RiderOffersResponse.OfferItem> items = offerRepository.findOpenUnexpiredByRiderId(riderId).stream()
                .map(o -> new RiderOffersResponse.OfferItem(o.getId(), o.getOrderId()))
                .toList();
        return new RiderOffersResponse(items);
    }

    /**
     * Accepts an offer in ONE transaction with strict lock order:
     * 1. Look up (order_id, rider_id) with a non-caching projection.
     * 2. Lock ORDER row first.
     * 3. Lock RIDER row second.
     * 4. Lock OFFER row third (fresh from MySQL) and check expiry using MySQL DB time.
     * 5. Verify offer OPEN & unexpired, order READY & unassigned, rider active orders < capacity.
     * 6. Assign rider, mark offer ACCEPTED, and close pending dispatch jobs for the order.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> acceptOffer(Long riderId, Long offerId) {
        List<Object[]> refs = offerRepository.findOfferRefs(offerId);
        if (refs.isEmpty()) {
            throw ApiException.notFound("Offer not found");
        }
        Long orderId = ((Number) refs.get(0)[0]).longValue();
        Long offerRiderId = ((Number) refs.get(0)[1]).longValue();
        if (!offerRiderId.equals(riderId)) {
            throw ApiException.forbidden("Offer does not belong to this rider");
        }

        // 1. Lock ORDER row FIRST.
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found"));

        // 2. Lock RIDER row SECOND.
        User rider = userRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> ApiException.notFound("Rider not found"));

        // 3. Lock and read fresh OFFER row THIRD (no stale L1 cache).
        Offer offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> ApiException.notFound("Offer not found"));

        if (offer.getStatus() == OfferStatus.EXPIRED) {
            throw new ApiException(HttpStatus.GONE, "OFFER_EXPIRED", "Offer has expired");
        }
        if (offer.getStatus() != OfferStatus.OPEN) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_OPEN", "Offer is no longer open");
        }

        Integer expiredFlag = offerRepository.isExpiredInDb(offerId);
        if (expiredFlag != null && expiredFlag == 1) {
            // Even if the expiry scheduler has not run yet, reject using MySQL clock.
            throw new ApiException(HttpStatus.GONE, "OFFER_EXPIRED", "Offer has expired");
        }

        if (order.getStatus() != OrderStatus.READY) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_READY", "Order is not ready for pickup");
        }
        if (order.getRiderId() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED", "Order is already assigned to a rider");
        }

        if (rider.getRole() != Role.RIDER || rider.getCapacity() == null) {
            throw ApiException.forbidden("User is not a valid rider");
        }
        long activeOrders = orderRepository.countActiveByRiderId(riderId);
        if (activeOrders >= rider.getCapacity()) {
            throw new ApiException(HttpStatus.CONFLICT, "CAPACITY_EXCEEDED", "Rider is at full capacity");
        }

        order.assignRider(riderId);
        orderRepository.save(order);

        offer.accept();
        offerRepository.save(offer);

        // Pending dispatch_jobs for this order are left for the worker to mark DONE
        // when it sees order.getRiderId() != null, avoiding cross-table lock cycles.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                trackingService.publishStatusUpdate(orderId);
            }
        });

        return Map.of(
                "offer_id", offer.getId(),
                "order_id", order.getId(),
                "rider_id", riderId,
                "status", offer.getStatus().name()
        );
    }

    private void retryLater(DispatchJob job, String reason) {
        Instant nextRun = offerRepository.dbTimePlusSeconds(retryDelaySeconds).toInstant();
        job.retryAt(nextRun, reason);
        jobRepository.save(job);
    }

    private void retryImmediately(DispatchJob job, String reason) {
        Instant nextRun = offerRepository.dbTimePlusSeconds(0).toInstant();
        job.retryAt(nextRun, reason);
        jobRepository.save(job);
    }
}
