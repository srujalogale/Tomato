package com.tomato.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Background worker that expires timed-out offers and processes dispatch jobs using
 * MySQL FOR UPDATE SKIP LOCKED. Dispatch never runs inside an HTTP request.
 */
@Component
@ConditionalOnProperty(name = "app.dispatch.scheduler-enabled", havingValue = "true", matchIfMissing = true)
public class DispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);
    private static final int MAX_JOBS_PER_TICK = 100;

    private final DispatchService dispatchService;

    public DispatchWorker(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @Scheduled(fixedDelayString = "${app.dispatch.poll-interval-ms:500}")
    public void tick() {
        try {
            dispatchService.expireOffers();
            for (int i = 0; i < MAX_JOBS_PER_TICK; i++) {
                boolean processed = dispatchService.processNextJob();
                if (!processed) {
                    break;
                }
            }
        } catch (Exception ex) {
            log.error("Dispatch worker tick failed", ex);
        }
    }
}
