package com.emall.product.domain;

import java.math.BigDecimal;
import java.time.Instant;

public record Product(long skuId, long spuId, String title, String category, BigDecimal price, ProductStatus status,
        Instant createdAt, Instant updatedAt) {
    public Product changePrice(BigDecimal newPrice) {
        return new Product(skuId, spuId, title, category, newPrice, status, createdAt, nextRevision());
    }

    public Product changeStatus(ProductStatus newStatus) {
        return new Product(skuId, spuId, title, category, price, newStatus, createdAt, nextRevision());
    }

    public Product rename(String newTitle) {
        return new Product(skuId, spuId, newTitle, category, price, status, createdAt, nextRevision());
    }

    private Instant nextRevision() {
        // Quotes expose a millisecond revision, including for two updates in one clock
        // tick.
        return Instant.ofEpochMilli(Math.max(System.currentTimeMillis(), updatedAt.toEpochMilli() + 1));
    }
}
