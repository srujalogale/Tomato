ALTER TABLE order_events
    ADD COLUMN delay_reason VARCHAR(32) NULL,
    ADD COLUMN note         VARCHAR(255) NULL;
