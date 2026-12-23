CREATE TABLE orders (
    id              BIGINT         NOT NULL AUTO_INCREMENT,
    customer_id     BIGINT         NOT NULL,
    restaurant_id   BIGINT         NOT NULL,
    rider_id        BIGINT         NULL,
    idempotency_key VARCHAR(128)   NOT NULL,
    status          VARCHAR(20)    NOT NULL,
    payment_status  VARCHAR(20)    NOT NULL,
    total           DECIMAL(10, 2) NOT NULL,
    items_json      TEXT           NOT NULL,
    delivery_lat    DOUBLE         NULL,
    delivery_lng    DOUBLE         NULL,
    paid_at         TIMESTAMP(6)   NULL,
    created_at      TIMESTAMP(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at      TIMESTAMP(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT uk_orders_customer_idempotency UNIQUE (customer_id, idempotency_key),
    CONSTRAINT fk_orders_customer FOREIGN KEY (customer_id) REFERENCES users (id),
    CONSTRAINT fk_orders_restaurant FOREIGN KEY (restaurant_id) REFERENCES users (id),
    CONSTRAINT fk_orders_rider FOREIGN KEY (rider_id) REFERENCES users (id),
    CONSTRAINT chk_orders_status CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    CONSTRAINT chk_orders_payment_status CHECK (payment_status IN ('PENDING', 'PAID')),
    CONSTRAINT chk_orders_total CHECK (total >= 0),
    CONSTRAINT chk_orders_delivery_lat CHECK (delivery_lat IS NULL OR (delivery_lat >= -90 AND delivery_lat <= 90)),
    CONSTRAINT chk_orders_delivery_lng CHECK (delivery_lng IS NULL OR (delivery_lng >= -180 AND delivery_lng <= 180))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_orders_status ON orders (status);
CREATE INDEX idx_orders_restaurant_id ON orders (restaurant_id);
CREATE INDEX idx_orders_rider_id ON orders (rider_id);

CREATE TABLE payment_events (
    id          BIGINT         NOT NULL AUTO_INCREMENT,
    event_id    VARCHAR(128)   NOT NULL,
    order_id    BIGINT         NOT NULL,
    event_type  VARCHAR(64)    NOT NULL,
    amount      DECIMAL(10, 2) NOT NULL,
    received_at TIMESTAMP(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT uk_payment_events_event_id UNIQUE (event_id),
    CONSTRAINT fk_payment_events_order FOREIGN KEY (order_id) REFERENCES orders (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE order_events (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    order_id    BIGINT       NOT NULL,
    from_status VARCHAR(20)  NULL,
    to_status   VARCHAR(20)  NOT NULL,
    actor_id    BIGINT       NOT NULL,
    actor_role  VARCHAR(20)  NOT NULL,
    created_at  TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT fk_order_events_order FOREIGN KEY (order_id) REFERENCES orders (id),
    CONSTRAINT fk_order_events_actor FOREIGN KEY (actor_id) REFERENCES users (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_order_events_order_id ON order_events (order_id);
