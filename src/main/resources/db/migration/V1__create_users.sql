CREATE TABLE users (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    name          VARCHAR(120) NOT NULL,
    email         VARCHAR(180) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    role          VARCHAR(20)  NOT NULL,
    capacity      INT          NULL,
    lat           DOUBLE       NULL,
    lng           DOUBLE       NULL,
    created_at    TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT uk_users_email UNIQUE (email),
    CONSTRAINT chk_users_role CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    CONSTRAINT chk_users_rider_capacity CHECK (
        (role = 'RIDER' AND capacity IS NOT NULL AND capacity >= 1)
        OR (role <> 'RIDER' AND capacity IS NULL)
    ),
    CONSTRAINT chk_users_lat CHECK (lat IS NULL OR (lat >= -90 AND lat <= 90)),
    CONSTRAINT chk_users_lng CHECK (lng IS NULL OR (lng >= -180 AND lng <= 180))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
