package com.tomato.dispatch;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "dispatch_jobs")
public class DispatchJob {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_id", nullable = false)
    private Long orderId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private DispatchJobStatus status;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "run_after", nullable = false)
    private Instant runAfter;

    @Column(name = "locked_at")
    private Instant lockedAt;

    @Column(name = "last_error", length = 255)
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected DispatchJob() {
    }

    public DispatchJob(Long orderId, Instant runAfter) {
        Instant now = Instant.now();
        this.orderId = orderId;
        this.status = DispatchJobStatus.PENDING;
        this.attempts = 0;
        this.runAfter = runAfter;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public void markDone() {
        this.status = DispatchJobStatus.DONE;
        this.updatedAt = Instant.now();
    }

    public void retryAt(Instant nextRunAfter, String reason) {
        this.attempts += 1;
        this.runAfter = nextRunAfter;
        this.lastError = reason != null && reason.length() > 255 ? reason.substring(0, 255) : reason;
        this.updatedAt = Instant.now();
    }

    public Long getId() {
        return id;
    }

    public Long getOrderId() {
        return orderId;
    }

    public DispatchJobStatus getStatus() {
        return status;
    }

    public int getAttempts() {
        return attempts;
    }

    public Instant getRunAfter() {
        return runAfter;
    }

    public Instant getLockedAt() {
        return lockedAt;
    }

    public String getLastError() {
        return lastError;
    }
}
