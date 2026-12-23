CREATE TABLE offers (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    order_id      BIGINT       NOT NULL,
    rider_id      BIGINT       NOT NULL,
    status        VARCHAR(20)  NOT NULL,
    expires_at    TIMESTAMP(6) NOT NULL,
    created_at    TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at    TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    open_order_id BIGINT       GENERATED ALWAYS AS (IF(status = 'OPEN', order_id, NULL)) STORED,
    PRIMARY KEY (id),
    CONSTRAINT fk_offers_order FOREIGN KEY (order_id) REFERENCES orders (id),
    CONSTRAINT fk_offers_rider FOREIGN KEY (rider_id) REFERENCES users (id),
    CONSTRAINT chk_offers_status CHECK (status IN ('OPEN', 'ACCEPTED', 'EXPIRED', 'REJECTED')),
    CONSTRAINT uk_offers_order_rider UNIQUE (order_id, rider_id),
    CONSTRAINT uk_offers_single_open_order UNIQUE (open_order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_offers_rider_open ON offers (rider_id, status, expires_at);
CREATE INDEX idx_offers_expiry ON offers (status, expires_at);

CREATE TABLE dispatch_jobs (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    order_id   BIGINT       NOT NULL,
    status     VARCHAR(20)  NOT NULL,
    attempts   INT          NOT NULL DEFAULT 0,
    run_after  TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    locked_at  TIMESTAMP(6) NULL,
    last_error VARCHAR(255) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT fk_dispatch_jobs_order FOREIGN KEY (order_id) REFERENCES orders (id),
    CONSTRAINT chk_dispatch_jobs_status CHECK (status IN ('PENDING', 'DONE', 'CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_dispatch_jobs_poll ON dispatch_jobs (status, run_after);
