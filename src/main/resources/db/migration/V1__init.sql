CREATE TABLE products (
    id         BINARY(16)     NOT NULL PRIMARY KEY,
    seller_id  BINARY(16)     NOT NULL,
    name       VARCHAR(200)   NOT NULL,
    price      DECIMAL(12,2)  NOT NULL,
    on_sale    BIT(1)         NOT NULL
);

CREATE TABLE product_variants (
    id               BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    product_id       BINARY(16)  NOT NULL,
    stock            INT         NOT NULL,
    additional_price INT         NOT NULL,
    CONSTRAINT fk_variants_product FOREIGN KEY (product_id) REFERENCES products (id)
);

CREATE TABLE orders (
    id              BINARY(16)     NOT NULL PRIMARY KEY,
    buyer_id        BINARY(16)     NOT NULL,
    seller_id       BINARY(16)     NOT NULL,
    status          VARCHAR(20)    NOT NULL,
    total_amount    DECIMAL(14,2)  NOT NULL,
    payment_key     VARCHAR(200)   NULL,
    tracking_number VARCHAR(100)   NULL,
    shipped_at      DATETIME(6)    NULL,
    delivered_at    DATETIME(6)    NULL,
    created_at      DATETIME(6)    NOT NULL,
    updated_at      DATETIME(6)    NOT NULL,
    -- 여러 판매자의 주문이 한 결제에 묶일 수 있어 UNIQUE가 아니다.
    KEY idx_orders_payment_key (payment_key)
);

CREATE TABLE order_items (
    id           BIGINT         NOT NULL AUTO_INCREMENT PRIMARY KEY,
    order_id     BINARY(16)     NOT NULL,
    product_id   BINARY(16)     NULL,
    variant_id   BIGINT         NULL,
    product_name VARCHAR(200)   NOT NULL,
    unit_price   DECIMAL(12,2)  NOT NULL,
    quantity     INT            NOT NULL,
    CONSTRAINT fk_order_items_order FOREIGN KEY (order_id) REFERENCES orders (id)
);

-- 결제 준비 시점 스냅샷
CREATE TABLE pending_checkouts (
    toss_order_id VARCHAR(100) NOT NULL PRIMARY KEY,
    user_id       BINARY(16)   NOT NULL,
    expires_at    DATETIME(6)  NOT NULL
);

CREATE TABLE pending_checkout_items (
    id            BIGINT         NOT NULL AUTO_INCREMENT PRIMARY KEY,
    toss_order_id VARCHAR(100)   NOT NULL,
    product_id    BINARY(16)     NOT NULL,
    seller_id     BINARY(16)     NOT NULL,
    variant_id    BIGINT         NOT NULL,
    product_name  VARCHAR(200)   NOT NULL,
    unit_price    DECIMAL(12,2)  NOT NULL,
    quantity      INT            NOT NULL,
    CONSTRAINT fk_checkout_items_checkout FOREIGN KEY (toss_order_id) REFERENCES pending_checkouts (toss_order_id)
);

-- 결제 승인 시도 원장. confirm()과 별개 트랜잭션으로 커밋되어, 롤백이 나도 "시도했다"는 기록이 남는다.
CREATE TABLE payment_attempts (
    id             BINARY(16)     NOT NULL PRIMARY KEY,
    toss_order_id  VARCHAR(100)   NOT NULL,
    user_id        BINARY(16)     NOT NULL,
    payment_key    VARCHAR(200)   NULL,
    amount         DECIMAL(14,2)  NOT NULL,
    status         VARCHAR(20)    NOT NULL,
    failure_reason VARCHAR(500)   NULL,
    resolved_at    DATETIME(6)    NULL,
    created_at     DATETIME(6)    NOT NULL,
    updated_at     DATETIME(6)    NOT NULL,
    UNIQUE KEY uq_payment_attempts_toss_order_id (toss_order_id),
    KEY idx_payment_attempts_status (status, updated_at)
);

CREATE TABLE refund_attempts (
    order_id      BINARY(16)     NOT NULL PRIMARY KEY,
    request_id    BINARY(16)     NOT NULL UNIQUE,
    payment_key   VARCHAR(200)   NOT NULL,
    amount        DECIMAL(14,2)  NOT NULL,
    reason        VARCHAR(200)   NOT NULL,
    target_status VARCHAR(20)    NOT NULL,
    status        VARCHAR(20)    NOT NULL,
    requested_at  DATETIME(6)    NOT NULL,
    updated_at    DATETIME(6)    NOT NULL,
    last_error    VARCHAR(500)   NULL,
    KEY idx_refund_recovery (status, updated_at)
);
