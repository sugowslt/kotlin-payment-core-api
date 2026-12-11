CREATE TABLE payment_cancellation_settlements (
    cancellation_id BIGINT NOT NULL PRIMARY KEY,
    payment_id BIGINT NOT NULL,
    requested_at_epoch_ms BIGINT NOT NULL,
    gross_amount DECIMAL(18, 2) NOT NULL,
    settlement_amount DECIMAL(18, 2) NOT NULL,
    CONSTRAINT fk_payment_cancellation_settlement FOREIGN KEY (cancellation_id) REFERENCES payment_cancellations (id)
);

CREATE INDEX idx_payment_cancellation_settlements_time ON payment_cancellation_settlements (requested_at_epoch_ms);
