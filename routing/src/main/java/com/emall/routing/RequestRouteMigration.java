package com.emall.routing;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.ShardRouteDirectoryProperties;
import com.emall.common.sharding.ShardRouteRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
final class RequestRouteMigration {
    private static final Set<String> ALLOWED = Set.of("order-request", "payment-request", "inventory-reservation");
    private final ShardRouteService routes;
    private final ShardRouteDirectoryProperties properties;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    RequestRouteMigration(ShardRouteService routes, ShardRouteDirectoryProperties properties, ObjectMapper json,
            PlatformTransactionManager transactions) {
        this.routes = routes;
        this.properties = properties;
        this.json = json;
        transaction = new TransactionTemplate(transactions);
        transaction.setTimeout(10);
    }

    record Entry(String namespace, String lookupHash, long shardKey, Instant businessCreatedAt, Instant expiresAt,
            ShardRouteRecord previous) {
    }

    record Batch(String changeId, List<Entry> entries) {
    }

    record Result(String changeId, boolean applied, int missing, int permanent, int unchanged, int expired) {
    }

    Result run(Path file, String digest, boolean apply) throws IOException {
        Batch batch = ApprovedManifest.read(file, digest, 256 * 1024, json, Batch.class);
        if (batch == null || batch.changeId() == null || !batch.changeId().matches("[A-Za-z0-9._:-]{1,96}")
                || batch.entries() == null || batch.entries().isEmpty() || batch.entries().size() > 100) {
            throw invalid();
        }
        var keys = new HashSet<String>();
        Instant now = Instant.now();
        for (var entry : batch.entries()) {
            if (entry == null || entry.namespace() == null || !ALLOWED.contains(entry.namespace())
                    || entry.lookupHash() == null || !entry.lookupHash().matches("[0-9a-f]{64}")
                    || !keys.add(entry.namespace() + ":" + entry.lookupHash()) || entry.shardKey() <= 0
                    || entry.businessCreatedAt() == null || entry.businessCreatedAt().isAfter(now)
                    || entry.expiresAt() == null
                    || !entry.expiresAt()
                            .equals(entry.businessCreatedAt().plus(properties.requiredWriteRetention(entry.namespace()))
                                    .truncatedTo(ChronoUnit.MICROS))) {
                throw invalid();
            }
            var prior = entry.previous();
            if (prior != null
                    && (!entry.namespace().equals(prior.namespace()) || !entry.lookupHash().equals(prior.lookupHash())
                            || entry.shardKey() != prior.shardKey() || prior.expiresAt() != null || prior.version() < 1
                            || prior.createdAt() == null || prior.updatedAt() == null)) {
                throw invalid();
            }
        }
        return transaction.execute(status -> reconcile(batch, apply));
    }

    private Result reconcile(Batch batch, boolean apply) {
        int missing = 0;
        int permanent = 0;
        int unchanged = 0;
        int expired = 0;
        for (var entry : batch.entries()) {
            // Old business records are not permission to reclaim an expired request number.
            if (!entry.expiresAt().isAfter(Instant.now())) {
                expired++;
                continue;
            }
            var current = routes.storedRoute(entry.namespace(), entry.lookupHash()).orElse(null);
            if (current == null && entry.previous() == null) {
                if (apply) {
                    routes.insertMissingRequest(entry.namespace(), entry.lookupHash(), entry.shardKey(),
                            entry.expiresAt());
                }
                missing++;
            } else if (current != null && current.shardKey() == entry.shardKey() && current.expiresAt() != null
                    && current.covers(entry.expiresAt())) {
                unchanged++;
            } else if (current != null && current.equals(entry.previous())) {
                if (apply) {
                    routes.changeExpiryIfCurrent(current, entry.expiresAt()).orElseThrow(this::changed);
                }
                permanent++;
            } else {
                throw changed();
            }
        }
        return new Result(batch.changeId(), apply, missing, permanent, unchanged, expired);
    }

    private BusinessException invalid() {
        return new BusinessException(ErrorCode.BAD_REQUEST, "invalid request retention manifest");
    }

    private BusinessException changed() {
        return new BusinessException(ErrorCode.CONFLICT,
                "request ownership or revision differs from the approved manifest");
    }
}
