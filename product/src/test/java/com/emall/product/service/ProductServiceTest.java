package com.emall.product.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.cache.ExpiringMapCacheStore;
import com.emall.common.cache.TwoLevelCache;
import com.emall.common.event.OutboxEvent;
import com.emall.common.exception.BusinessException;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.product.domain.Product;
import com.emall.product.domain.ProductStatus;
import com.emall.product.repository.InMemoryOutboxRepository;
import com.emall.product.repository.InMemoryProductRepository;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class ProductServiceTest {
    private final InMemoryOutboxRepository outboxRepository = new InMemoryOutboxRepository();
    private final ProductService productService =
            new ProductService(new InMemoryProductRepository(), outboxRepository, new SnowflakeIdGenerator(1));

    @Test
    void shouldCreatePublishAndReadProduct() {
        Product created = productService.create(1001L, "flagship phone", "digital", new BigDecimal("3999.00"));

        Product onSale = productService.changeStatus(created.skuId(), ProductStatus.ON_SALE);
        Product repriced = productService.changePrice(created.skuId(), new BigDecimal("3799.00"));

        assertThat(onSale.status()).isEqualTo(ProductStatus.ON_SALE);
        assertThat(repriced.price()).isEqualByComparingTo("3799.00");
        assertThat(productService.get(created.skuId())).isEqualTo(repriced);
        assertThat(drainOutbox()).hasSize(3).extracting(OutboxEvent::aggregateVersion).containsExactly(1L, 2L, 3L);
    }

    @Test
    void shouldRejectNonPositivePrice() {
        Product created = productService.create(1001L, "flagship phone", "digital", new BigDecimal("3999.00"));

        assertThatThrownBy(() -> productService.changePrice(created.skuId(), BigDecimal.ZERO))
                .isInstanceOf(BusinessException.class).hasMessageContaining("price must be positive");
    }

    @Test
    void shouldReadProductFromTwoLevelCacheAfterFirstLoad() {
        CountingProductRepository repository = new CountingProductRepository();
        TwoLevelCache<Long, ProductCacheEntry> cache = new TwoLevelCache<>(
                new ExpiringMapCacheStore<>(Duration.ofMinutes(1)), new ExpiringMapCacheStore<>(Duration.ofMinutes(5)));
        ProductService cachedService = new ProductService(repository, new InMemoryOutboxRepository(),
                new SnowflakeIdGenerator(2), ShardRoutingOperations.noop(), OwnershipGuard.noop(), provider(cache));

        Product first = cachedService.get(10001L);
        Product second = cachedService.get(10001L);

        assertThat(first.skuId()).isEqualTo(10001L);
        assertThat(second.skuId()).isEqualTo(10001L);
        assertThat(repository.findCalls).isEqualTo(1);
        assertThat(cache.getIfPresent(10001L)).get().extracting(ProductCacheEntry::present).isEqualTo(true);
    }

    @Test
    void laterChangesKeepQuoteRevisionsIncreasingEvenIfTheClockMovesBackwards() {
        var prior = Instant.now().plusSeconds(60);
        var product =
                new Product(10, 20, "phone", "digital", new BigDecimal("1.00"), ProductStatus.DRAFT, prior, prior);
        var changed = product.changePrice(new BigDecimal("1.01")).rename("phone 2").changeStatus(ProductStatus.ON_SALE);
        assertThat(changed.updatedAt().toEpochMilli()).isGreaterThanOrEqualTo(prior.toEpochMilli() + 3);
    }

    @Test
    void duplicateGeneratedSkuCannotBeTreatedAsAnUpdate() {
        var ids = org.mockito.Mockito.mock(SnowflakeIdGenerator.class);
        org.mockito.Mockito.when(ids.nextId()).thenReturn(10001L);
        var service = new ProductService(new InMemoryProductRepository(), outboxRepository, ids);
        assertThatThrownBy(() -> service.create(1, "collision", "sample", BigDecimal.ONE))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThat(service.get(10001L).title()).isEqualTo("flagship phone");
        assertThat(drainOutbox()).isEmpty();
    }

    @Test
    void staleDisplayCacheCannotRevertAnIndependentUpdate() {
        var repository = new InMemoryProductRepository();
        var cache = new TwoLevelCache<Long, ProductCacheEntry>(new ExpiringMapCacheStore<>(Duration.ofMinutes(1)),
                new ExpiringMapCacheStore<>(Duration.ofMinutes(1)));
        var cached = new ProductService(repository, outboxRepository, new SnowflakeIdGenerator(2),
                ShardRoutingOperations.noop(), OwnershipGuard.noop(), provider(cache));
        var other = new ProductService(repository, outboxRepository, new SnowflakeIdGenerator(3));
        assertThat(cached.get(10001).title()).isEqualTo("flagship phone");
        other.rename(10001, "new title");
        var changed = cached.changePrice(10001, new BigDecimal("11.00"));
        assertThat(changed.title()).isEqualTo("new title");
        assertThat(cached.get(10001)).isEqualTo(changed);
        assertThat(drainOutbox()).extracting(e -> e.payload().get("title")).containsExactly("new title", "new title");
    }

    @Test
    void displayCacheFailuresDoNotStopCommandsOrHideSuccessfulWrites() {
        @SuppressWarnings("unchecked")
        TwoLevelCache<Long, ProductCacheEntry> broken = org.mockito.Mockito.mock(TwoLevelCache.class, call -> {
            throw new org.springframework.dao.DataAccessResourceFailureException("cache offline");
        });
        var service = new ProductService(new InMemoryProductRepository(), outboxRepository, new SnowflakeIdGenerator(2),
                ShardRoutingOperations.noop(), OwnershipGuard.noop(), provider(broken));
        var saved = service.changePrice(10001, new BigDecimal("12.50"));
        assertThat(service.quote(10001, 1).unitPrice()).isEqualByComparingTo("12.50");
        assertThat(service.get(10001)).isEqualTo(saved);
        assertThat(drainOutbox()).hasSize(1);
    }

    @Test
    void eventsCannotCarryPricesThatTheBusinessTableWouldRoundOrReject() {
        for (String value : List.of("1.239", "10000000000000000.00")) {
            assertThatThrownBy(() -> productService.create(1, "test", "sample", new BigDecimal(value)))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> productService.changePrice(10001, new BigDecimal(value)))
                    .isInstanceOf(BusinessException.class);
        }
        assertThat(drainOutbox()).isEmpty();
        assertThat(productService.changePrice(10001, new BigDecimal("1.2300")).price())
                .isEqualTo(new BigDecimal("1.23"));
    }

    @Test
    void aProductWriteMustChooseTheDatabaseBeforeStartingTheTransaction() {
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> productService.rename(10001, "wrong shard"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("transaction");
            assertThat(drainOutbox()).isEmpty();
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clear();
        }
    }

    @Test
    void checkoutUsesStoredPriceAndRejectsUnavailableProducts() {
        Product product = productService.create(1001L, "keyboard", "office", new BigDecimal("39.99"));
        long skuId = product.skuId();
        assertThatThrownBy(() -> productService.quote(skuId, 3)).hasMessageContaining("not on sale");
        productService.changeStatus(skuId, ProductStatus.ON_SALE);
        var first = productService.quote(skuId, 3);
        assertThat(first.subtotal()).isEqualByComparingTo("119.97");
        productService.changePrice(skuId, new BigDecimal("29.90"));
        assertThat(productService.quote(skuId, 3).subtotal()).isEqualByComparingTo("89.70");
        assertThat(first.unitPrice()).isEqualByComparingTo("39.99");
        assertThatThrownBy(() -> productService.quote(skuId, 0)).hasMessageContaining("quantity");
        productService.changeStatus(skuId, ProductStatus.OFF_SALE);
        assertThatThrownBy(() -> productService.quote(skuId, 3)).hasMessageContaining("not on sale");
    }

    private List<OutboxEvent> drainOutbox() {
        List<OutboxEvent> drained = new ArrayList<>();
        Instant now = Instant.now().plusSeconds(1);
        while (true) {
            List<OutboxEvent> claimed =
                    outboxRepository.claimPublishable("product-test", now, Duration.ofSeconds(30), 100);
            if (claimed.isEmpty()) {
                return List.copyOf(drained);
            }
            claimed.forEach(event -> {
                drained.add(event);
                assertThat(outboxRepository.finishClaim(event.claimedBy(), event.published())).isTrue();
            });
        }
    }

    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override
            public T getObject(Object... args) {
                return value;
            }

            @Override
            public T getObject() {
                return value;
            }

            @Override
            public T getIfAvailable() {
                return value;
            }

            @Override
            public T getIfUnique() {
                return value;
            }
        };
    }

    private static final class CountingProductRepository extends InMemoryProductRepository {
        private int findCalls;

        @Override
        public Optional<Product> findBySkuId(long skuId) {
            findCalls++;
            return super.findBySkuId(skuId);
        }
    }
}
