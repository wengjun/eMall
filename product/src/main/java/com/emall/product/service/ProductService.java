package com.emall.product.service;

import com.emall.common.api.ErrorCode;
import com.emall.common.cache.CacheTtlPolicy;
import com.emall.common.cache.TwoLevelCache;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.ProductChangedEventPayload;
import com.emall.common.exception.BusinessException;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.outbox.OutboxRepository;
import com.emall.common.persistence.LocalWriteTransaction;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.rpc.PriceQuoteView;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.product.domain.Product;
import com.emall.product.domain.ProductStatus;
import com.emall.product.repository.ProductRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class ProductService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ProductService.class);
    private LocalWriteTransaction localTransaction;
    private final ProductRepository productRepository;
    private final OutboxRepository outboxRepository;
    private final SnowflakeIdGenerator idGenerator;
    private final ShardRoutingOperations shardRoutingOperations;
    private final OwnershipGuard ownershipGuard;
    private final TwoLevelCache<Long, ProductCacheEntry> productDetailCache;
    private final CacheTtlPolicy productTtlPolicy = new CacheTtlPolicy(Duration.ofMinutes(10), 0.1);
    private final CacheTtlPolicy nullTtlPolicy = new CacheTtlPolicy(Duration.ofSeconds(30), 0.2);

    public ProductService(ProductRepository productRepository, OutboxRepository outboxRepository,
            SnowflakeIdGenerator idGenerator) {
        this.productRepository = productRepository;
        this.outboxRepository = outboxRepository;
        this.idGenerator = idGenerator;
        this.shardRoutingOperations = ShardRoutingOperations.noop();
        this.ownershipGuard = OwnershipGuard.noop();
        this.productDetailCache = null;
    }

    @Autowired
    public ProductService(ProductRepository productRepository, OutboxRepository outboxRepository,
            SnowflakeIdGenerator idGenerator, ShardRoutingOperations shardRoutingOperations,
            OwnershipGuard ownershipGuard, ObjectProvider<TwoLevelCache<Long, ProductCacheEntry>> cacheProvider) {
        this.productRepository = productRepository;
        this.outboxRepository = outboxRepository;
        this.idGenerator = idGenerator;
        this.shardRoutingOperations = shardRoutingOperations;
        this.ownershipGuard = ownershipGuard;
        this.productDetailCache = cacheProvider.getIfAvailable();
    }

    @Autowired
    void configureLocalTransaction(@Nullable PlatformTransactionManager manager, @Nullable MeterRegistry metrics,
            @Value("${emall.product.local-transaction-timeout-seconds:5}") int seconds,
            @Value("${emall.storage:jdbc}") String storage) {
        localTransaction = LocalWriteTransaction.forStorage(storage, manager, metrics, "product", seconds);
    }

    public Product create(long spuId, String title, String category, BigDecimal price) {
        BigDecimal amount = checkedPrice(price);
        long skuId = idGenerator.nextId();
        return write(skuId, () -> {
            var now = Instant.ofEpochMilli(System.currentTimeMillis());
            return productRepository
                    .insert(new Product(skuId, spuId, title, category, amount, ProductStatus.DRAFT, now, now));
        });
    }

    public PriceQuoteView quote(long skuId, int quantity) {
        if (quantity <= 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "quantity must be positive");
        }
        // Checkout must not use a stale display price or a cached on-sale status.
        return shardRoutingOperations.execute("product", skuId, () -> {
            Product product = productRepository.findBySkuId(skuId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "product not found"));
            if (product.status() != ProductStatus.ON_SALE) {
                throw new BusinessException(ErrorCode.CONFLICT, "product is not on sale");
            }
            BigDecimal price = product.price();
            return new PriceQuoteView(skuId, price, quantity, price.multiply(BigDecimal.valueOf(quantity)), "CNY",
                    product.updatedAt().toEpochMilli(), Instant.now());
        });
    }

    public Product get(long skuId) {
        ProductCacheEntry entry;
        if (productDetailCache == null) {
            entry = loadProductCacheEntry(skuId);
        } else {
            try {
                entry = productDetailCache.get(skuId, () -> loadProductCacheEntry(skuId),
                        value -> value.present()
                                ? productTtlPolicy.ttlForKey(skuId)
                                : nullTtlPolicy.ttlForKey("product-miss:" + skuId));
            } catch (DataAccessException unavailable) {
                entry = loadProductCacheEntry(skuId);
            }
        }
        if (!entry.present()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "product not found");
        }
        return entry.product();
    }

    public Product changePrice(long skuId, BigDecimal price) {
        var amount = checkedPrice(price);
        return update(skuId, product -> product.changePrice(amount));
    }

    public Product changeStatus(long skuId, ProductStatus status) {
        return update(skuId, product -> product.changeStatus(status));
    }

    public Product rename(long skuId, String title) {
        return update(skuId, product -> product.rename(title));
    }

    private BigDecimal checkedPrice(BigDecimal price) {
        if (price == null || price.signum() <= 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "price must be positive");
        }
        if ((long) price.precision() - price.scale() > 16 || price.stripTrailingZeros().scale() > 2) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "price must fit DECIMAL(18,2) without rounding");
        }
        return price.setScale(2);
    }

    private Product update(long skuId, UnaryOperator<Product> change) {
        return write(skuId, () -> productRepository.update(skuId, change)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "product not found")));
    }

    private Product write(long skuId, Supplier<Product> mutation) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("product routing must start outside a transaction");
        }
        var saved = shardRoutingOperations.execute("product", skuId, () -> {
            ownershipGuard.checkWrite("product", skuId);
            Supplier<Product> action = () -> {
                Product product = mutation.get();
                appendProductChanged(product);
                return product;
            };
            return localTransaction == null ? action.get() : localTransaction.execute(action);
        });
        if (productDetailCache != null) {
            try {
                productDetailCache.evict(skuId);
            } catch (DataAccessException unavailable) {
                LOG.warn("Product display cache invalidation failed after commit for SKU {}", skuId);
            }
        }
        return saved;
    }

    private ProductCacheEntry loadProductCacheEntry(long skuId) {
        return shardRoutingOperations.executeRead("product", skuId, () -> productRepository.findBySkuId(skuId)
                .map(ProductCacheEntry::hit).orElseGet(ProductCacheEntry::miss));
    }

    private void appendProductChanged(Product product) {
        outboxRepository.save(OutboxEvent.create("product-event-" + idGenerator.nextId(), "Product",
                String.valueOf(product.skuId()), EventTypes.PRODUCT_CHANGED, "product", "0.1.0",
                new ProductChangedEventPayload(product.skuId(), product.spuId(), product.title(), product.category(),
                        product.price(), product.status().name(), product.status() == ProductStatus.ON_SALE,
                        product.updatedAt())));
    }
}
