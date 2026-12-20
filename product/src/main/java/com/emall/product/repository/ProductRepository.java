package com.emall.product.repository;

import com.emall.product.domain.Product;
import java.util.Optional;
import java.util.function.UnaryOperator;

public interface ProductRepository {
    Product insert(Product product);

    Optional<Product> update(long skuId, UnaryOperator<Product> change);

    Optional<Product> findBySkuId(long skuId);
}
