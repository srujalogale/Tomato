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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final OfferRepository offerRepository;
    private final DispatchJobRepository jobRepository;
    private final OrderRepository orderRepository;
    private final UserRepository userRepository;
    private final RiderLocationService locationService;
    private final double radiusKm;
    private final long offerTimeoutSeconds;
    private final long retryDelaySeconds;

    public DispatchService(
            OfferRepository offerRepository,
            DispatchJobRepository jobRepository,
            OrderRepository orderRepository,
            UserRepository userRepository,
            RiderLocationService locationService,
            @Value("${app.dispatch.radius-km:5.0}") double radiusKm,
            @Value("${app.dispatch.offer-timeout-seconds:30}") long offerTimeoutSeconds,
            @Value("${app.dispatch.retry-delay-seconds:2}") long retryDelaySeconds
    ) {
        this.offerRepository = offerRepository;
        this.jobRepository = jobRepository;
        this.orderRepository = orderRepository;
        this.userRepository = userRepository;
        this.locationService = locationService;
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
     * Marks OPEN offers whose DB expires_at has passed as EXPIRED, and re-enqueues dispatch
     * if the order is still READY and unassigned.
     */
    @Transactional
    public int expireOffers() {
        List<Offer> expired = offerRepository.findExpiredOpenForUpdate();
        int count = 0;
        for (Offer offer : expired) {
            offer.expire();
            offerRepository.save(offer);
            count++;

            Order order = orderRepository.findById(offer.getOrderId()).orElse(null);
            if (order != null && order.getStatus() == OrderStatus.READY && order.getRiderId() == null) {
                enqueueDispatchJob(order.getId());
            }
        }
        return count;
    }

    /**
     * Claims and processes ONE pending dispatch job using FOR UPDATE SKIP LOCKED.
     * Returns true if a job was claimed (so the caller can loop until the queue is drained).
     */
    @Transactional
    public boolean processNextJob() {
        Optional<DispatchJob> claimed = jobRepository.claimNextPendingJob();
        if (claimed.isEmpty()) {
            return false;
        }
        DispatchJob job = claimed.get();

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

        for (Long riderId : candidates) {
            if (alreadyOffered.contains(riderId)) {
                continue;
            }
            User rider = userRepository.findById(riderId).orElse(null);
            if (rider == null || rider.getRole() != Role.RIDER || rider.getCapacity() == null) {
                continue;
            }
            long activeOrders = orderRepository.countActiveByRiderId(riderId);
            if (activeOrders >= rider.getCapacity()) {
                continue;
            }

            try {
                Instant expiresAt = offerRepository.dbTimePlusSeconds(offerTimeoutSeconds).toInstant();
                offerRepository.saveAndFlush(new Offer(order.getId(), riderId, expiresAt));
                job.markDone();
                jobRepository.save(job);
                return true;
            } catch (DataIntegrityViolationException ex) {
                // Another worker already created the single open offer (or offered this rider).
                log.debug("Offer race for order {}: {}", order.getId(), ex.getMessage());
                if (offerRepository.countOpenUnexpiredByOrderId(order.getId()) > 0) {
                    job.markDone();
                    jobRepository.save(job);
                    return true;
                }
            }
        }

        // No eligible rider right now -> re-queue and retry. Never drop the order.
        retryLater(job, "No eligible online rider within " + radiusKm + " km");
        return true;
    }

    @Transactional(readOnly = true)
    public RiderOffersResponse getOpenOffersForRider(Long riderId) {
        List<RiderOffersResponse.OfferItem> items = offerRepository.findOpenUnexpiredByRiderId(riderId).stream()
                .map(o -> new RiderOffersResponse.OfferItem(o.getId(), o.getOrderId()))
                .toList();
        return new RiderOffersResponse(items);
    }

    /**
     * Accepts an offer in ONE transaction:
     * 1. Look up (order_id, rider_id) without caching the Offer entity.
     * 2. Lock the ORDER row first.
     * 3. Lock the RIDER row second (always order -> rider to prevent deadlocks).
     * 4. Lock and load the fresh Offer row, then check expiry using MySQL DB time.
     * 5. Verify offer OPEN & not expired, order READY & unassigned, rider active orders < capacity.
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

        // Lock ORDER row FIRST.
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found"));

        // Lock RIDER row SECOND (consistent lock ordering avoids deadlocks).
        User rider = userRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> ApiException.notFound("Rider not found"));

        // Lock and read fresh OFFER state (no stale L1 cache).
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

        jobRepository.markPendingJobsDoneForOrder(orderId);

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
}
