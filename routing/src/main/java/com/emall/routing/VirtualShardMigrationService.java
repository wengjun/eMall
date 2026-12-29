package com.emall.routing;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardMigrationState;
import com.emall.common.sharding.VirtualShardPlacement;
import com.emall.common.sharding.VerifiedShardDirectory;
import com.emall.common.sharding.ShardBaseLayout;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

@Service
public class VirtualShardMigrationService {
    private final VirtualShardMigrationMapper mapper;
    private final VirtualShardMigrationAuditMapper auditMapper;
    private final VirtualShardMigrationProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final VirtualShardVersionWitness witness;
    private final MySqlShardSwitchVerifier verifier;
    private final TransactionTemplate local;

    @Autowired
    public VirtualShardMigrationService(VirtualShardMigrationMapper mapper,
            VirtualShardMigrationAuditMapper auditMapper, VirtualShardMigrationProperties properties,
            ObjectMapper objectMapper, VirtualShardVersionWitness witness, PlatformTransactionManager transactions,
            MySqlShardSwitchVerifier verifier) {
        this.mapper = mapper;
        this.auditMapper = auditMapper;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.clock = Clock.systemUTC();
        this.witness = witness;
        this.verifier = verifier;
        local = new TransactionTemplate(transactions);
        local.setTimeout(3);
        properties.validate();
    }

    public Optional<VirtualShardPlacement> resolve(String namespace, int virtualShard) {
        validateCoordinate(namespace, virtualShard);
        return verifiedCoordinate(namespace, virtualShard, mapper.selectById(placementId(namespace, virtualShard)));
    }

    public List<VirtualShardPlacement> list(String namespace) {
        return directoryView(namespace, null).overrides();
    }

    VerifiedShardDirectory directoryView(String namespace, Integer shard) {
        requireNoAmbientTransaction();
        validateNamespace(namespace);
        List<VirtualShardPlacement> rows;
        if (shard != null) {
            validateCoordinate(namespace, shard);
            rows = Optional.ofNullable(mapper.selectById(placementId(namespace, shard))).map(this::toDomain).stream()
                    .toList();
        } else {
            rows = mapper
                    .selectList(new QueryWrapper<VirtualShardMigrationEntity>().eq("namespace", namespace)
                            .orderByAsc("virtual_shard").last("LIMIT " + properties.getVirtualShardCount()))
                    .stream().map(this::toDomain).toList();
        }
        var digest = witness.verify(namespace, shard, virtualShardCount(), rows);
        return new VerifiedShardDirectory(namespace, virtualShardCount(), shard, digest, rows);
    }

    int virtualShardCount() {
        return properties.getVirtualShardCount();
    }

    public void enrollWitness(Path file, String approvedSha256) throws IOException {
        enrollWitness(file, approvedSha256, false);
    }

    void enrollWitness(Path file, String approvedSha256, boolean attach) throws IOException {
        requireNoAmbientTransaction();
        var inventory =
                ApprovedManifest.read(file, approvedSha256, 64 * 1024 * 1024, objectMapper, WitnessInventory.class);
        if (inventory == null) {
            throw badRequest("witness inventory is required");
        }
        String approvedFileDigest = approvedSha256.toLowerCase(java.util.Locale.ROOT);
        validateNamespace(inventory.namespace());
        if (inventory.baseLayout() == null || inventory.baseLayout().virtualShardCount() != virtualShardCount()) {
            throw badRequest("approved base layout with matching virtual shard count is required");
        }
        if (inventory.virtualShardCount() != virtualShardCount() || inventory.placements() == null
                || inventory.placements().size() > virtualShardCount()) {
            throw badRequest("invalid witness inventory topology");
        }
        var seen = new HashSet<Integer>();
        var entries = new ArrayList<VirtualShardVersionWitness.Entry>();
        for (var row : inventory.placements()) {
            if (row == null || row.getVirtualShard() == null || row.getMappingVersion() == null
                    || row.getMappingVersion() < 2 || !inventory.namespace().equals(row.getNamespace())
                    || !placementId(inventory.namespace(), row.getVirtualShard()).equals(row.getPlacementId())
                    || !seen.add(row.getVirtualShard()) || row.getCreatedAt() == null || row.getUpdatedAt() == null
                    || row.getCutoverCompleted() == null || !StringUtils.hasText(row.getOperatorName())
                    || row.getOperatorName().length() > 128) {
                throw badRequest("invalid or duplicate witness inventory coordinate");
            }
            validateCoordinate(inventory.namespace(), row.getVirtualShard());
            var placement = toDomain(row);
            var tables = inventory.baseLayout().tables().keySet();
            if (!tables.equals(placement.primary().physicalTables().keySet()) || placement.migrationTarget() != null
                    && !tables.equals(placement.migrationTarget().physicalTables().keySet())) {
                throw badRequest("inventory placement does not cover the approved logical tables");
            }
            entries.add(new VirtualShardVersionWitness.Entry(placement, row));
        }
        witness.enroll(inventory.namespace(), inventory.baseLayout(), entries, attach, approvedFileDigest);
    }

    private record WitnessInventory(String namespace, int virtualShardCount, ShardBaseLayout baseLayout,
            List<VirtualShardMigrationEntity> placements) {
    }

    private Optional<VirtualShardPlacement> verifiedCoordinate(String namespace, int shard,
            VirtualShardMigrationEntity entity) {
        requireNoAmbientTransaction();
        var result = Optional.ofNullable(entity).map(this::toDomain);
        witness.verify(namespace, shard, virtualShardCount(), result.stream().toList());
        return result;
    }

    public VirtualShardPlacement start(String namespace, int virtualShard, PhysicalShardPlacement source,
            PhysicalShardPlacement target, Long expectedVersion, String operator) {
        validateCoordinate(namespace, virtualShard);
        requireOperator(operator);
        if (source == null || target == null || source.equals(target)) {
            throw badRequest("source and target placements must be present and different");
        }
        if (!source.physicalTables().keySet().equals(target.physicalTables().keySet())) {
            throw badRequest("migration source and target must cover the same logical tables");
        }
        String id = placementId(namespace, virtualShard);
        VirtualShardMigrationEntity current = mapper.selectById(id);
        verifiedCoordinate(namespace, virtualShard, current);
        Instant now = databasePrecision(clock.instant());
        if (current == null) {
            if (!source.equals(witness.baseline(namespace, virtualShard))) {
                throw conflict("migration source differs from the approved base placement");
            }
            if (expectedVersion != null && expectedVersion != 1L) {
                throw conflict("virtual shard mapping version changed; reload before retrying");
            }
            VirtualShardMigrationEntity created = new VirtualShardMigrationEntity();
            created.setPlacementId(id);
            created.setNamespace(namespace);
            created.setVirtualShard(virtualShard);
            created.setMappingVersion(2L);
            created.setEpoch(1L);
            created.setMigrationId(UUID.randomUUID().toString());
            created.setState(ShardMigrationState.PREPARING.name());
            created.setPrimaryPlacementJson(writePlacement(source));
            created.setTargetPlacementJson(writePlacement(target));
            created.setCutoverCompleted(false);
            created.setOperatorName(operator);
            created.setCreatedAt(databaseTime(now));
            created.setUpdatedAt(databaseTime(now));
            witness.advance(1L, toDomain(created), created);
            local.executeWithoutResult(status -> {
                try {
                    mapper.insert(created);
                } catch (DuplicateKeyException exception) {
                    throw conflict("virtual shard migration was created concurrently");
                }
                audit(created, ShardMigrationState.STABLE, 1L, operator);
            });
            return toDomain(created);
        }
        ShardMigrationState state = state(current);
        if (state != ShardMigrationState.STABLE && state != ShardMigrationState.ROLLED_BACK) {
            throw conflict("virtual shard already has an active migration");
        }
        if (sharedSwitch(current)) {
            throw conflict("retire the previous shared writer before starting another migration");
        }
        requireVersion(current, expectedVersion);
        if (!readPlacement(current.getPrimaryPlacementJson()).equals(source)) {
            throw conflict("migration source does not match the authoritative placement");
        }
        long previousVersion = current.getMappingVersion();
        current.setMigrationId(UUID.randomUUID().toString());
        current.setState(ShardMigrationState.PREPARING.name());
        current.setTargetPlacementJson(writePlacement(target));
        current.setCutoverCompleted(false);
        current.setCutoverNotBefore(null);
        current.setObservationUntil(null);
        clearEvidence(current);
        current.setFailureReason(null);
        persist(current, previousVersion, state, operator);
        return toDomain(current);
    }

    public VirtualShardPlacement advance(String namespace, int virtualShard, long expectedVersion,
            ShardMigrationState targetState, VirtualShardMigrationEvidence evidence, String operator) {
        VirtualShardMigrationEntity current = requireCurrent(namespace, virtualShard);
        requireVersion(current, expectedVersion);
        requireOperator(operator);
        ShardMigrationState fromState = state(current);
        requireNextState(fromState, targetState);
        if (sharedSwitch(current)) {
            // Do not let an observation or cleanup request overwrite the measured switch
            // identity.
            requireSharedWriter(current);
        } else {
            if (targetState != ShardMigrationState.OBSERVING && evidence != null && evidence.copyCursor() != null
                    && evidence.copyCursor().startsWith("shared:")) {
                throw conflict("reserved shared handoff cursor");
            }
            applyEvidence(current, evidence == null ? VirtualShardMigrationEvidence.empty() : evidence);
        }
        long previousVersion = current.getMappingVersion();
        Instant now = databasePrecision(clock.instant());
        switch (targetState) {
            case COPYING -> requireTarget(current);
            case CATCHING_UP -> requireCopyCompleted(current);
            case VERIFYING -> requireCdcCaughtUp(current);
            case CUTOVER_PENDING -> {
                requireVerified(current);
                current.setCutoverNotBefore(databaseTime(now.plus(properties.getMinimumCutoverDelay())));
            }
            case OBSERVING -> {
                requireDelayElapsed(current.getCutoverNotBefore(), "cutover propagation delay has not elapsed");
                requireFenceEvidence(current, evidence);
                swapPlacements(current);
                current.setEpoch(current.getEpoch() + 1);
                current.setCutoverCompleted(true);
                current.setObservationUntil(databaseTime(clock.instant().plus(properties.getObservationPeriod())));
            }
            case CLEANUP ->
                requireDelayElapsed(current.getObservationUntil(), "post-cutover observation period has not elapsed");
            case STABLE -> finishMigration(current);
            default -> {
            }
        }
        current.setState(targetState.name());
        persist(current, previousVersion, fromState, operator);
        return toDomain(current);
    }

    public VirtualShardPlacement fail(String namespace, int virtualShard, long expectedVersion, String reason,
            String operator) {
        VirtualShardMigrationEntity current = requireCurrent(namespace, virtualShard);
        requireVersion(current, expectedVersion);
        requireOperator(operator);
        if (!StringUtils.hasText(reason) || !state(current).migrationActive()) {
            throw badRequest("only an active migration can be failed with a reason");
        }
        ShardMigrationState fromState = state(current);
        long previousVersion = current.getMappingVersion();
        current.setState(ShardMigrationState.FAILED.name());
        current.setFailureReason(limit(reason, 512));
        persist(current, previousVersion, fromState, operator);
        return toDomain(current);
    }

    public VirtualShardPlacement rollback(String namespace, int virtualShard, long expectedVersion,
            VirtualShardMigrationEvidence evidence, String operator) {
        VirtualShardMigrationEntity current = requireCurrent(namespace, virtualShard);
        requireVersion(current, expectedVersion);
        requireOperator(operator);
        ShardMigrationState fromState = state(current);
        if (fromState == ShardMigrationState.STABLE || fromState == ShardMigrationState.ROLLED_BACK) {
            throw conflict("virtual shard has no migration to roll back");
        }
        long previousVersion = current.getMappingVersion();
        Instant now = databasePrecision(clock.instant());
        if (!Boolean.TRUE.equals(current.getCutoverCompleted())) {
            current.setState(ShardMigrationState.ROLLED_BACK.name());
            current.setTargetPlacementJson(null);
            current.setCutoverNotBefore(null);
            current.setObservationUntil(null);
        } else if (fromState != ShardMigrationState.ROLLBACK_PENDING) {
            requireTarget(current);
            current.setState(ShardMigrationState.ROLLBACK_PENDING.name());
            current.setCutoverNotBefore(databaseTime(now.plus(properties.getMinimumCutoverDelay())));
        } else {
            requireDelayElapsed(current.getCutoverNotBefore(), "rollback propagation delay has not elapsed");
            requireFenceEvidence(current, evidence);
            swapPlacements(current);
            current.setEpoch(current.getEpoch() + 1);
            current.setState(ShardMigrationState.ROLLED_BACK.name());
            current.setTargetPlacementJson(null);
            current.setCutoverCompleted(false);
            current.setCutoverNotBefore(null);
            current.setObservationUntil(null);
        }
        persist(current, previousVersion, fromState, operator);
        return toDomain(current);
    }

    private void persist(VirtualShardMigrationEntity entity, long previousVersion, ShardMigrationState fromState,
            String operator) {
        entity.setMappingVersion(previousVersion + 1);
        entity.setOperatorName(operator);
        entity.setUpdatedAt(databaseTime(databasePrecision(clock.instant())));
        witness.advance(previousVersion, toDomain(entity), entity);
        local.executeWithoutResult(status -> {
            updateRow(entity, previousVersion);
            audit(entity, fromState, previousVersion, operator);
        });
    }

    public VirtualShardPlacement repairFromWitness(String namespace, int shard, long version, String operator,
            String incident) {
        requireNoAmbientTransaction();
        validateCoordinate(namespace, shard);
        requireOperator(operator);
        if (version < 2 || incident == null || !incident.matches("[A-Za-z0-9._:-]{1,96}")) {
            throw badRequest("a managed version and incident reference are required");
        }
        var id = placementId(namespace, shard);
        var record = witness.recovery(namespace, shard, version);
        if (!id.equals(record.getPlacementId()) || !namespace.equals(record.getNamespace())
                || !Objects.equals(record.getVirtualShard(), shard)
                || !Objects.equals(record.getMappingVersion(), version)) {
            throw conflict("witness recovery coordinates do not match");
        }
        var restored = toDomain(record);
        witness.verify(namespace, shard, virtualShardCount(), List.of(restored));
        return local.execute(status -> repairLocal(record, restored, version, operator, incident));
    }

    private VirtualShardPlacement repairLocal(VirtualShardMigrationEntity record, VirtualShardPlacement restored,
            long version, String operator, String incident) {
        var local = mapper.selectOne(new QueryWrapper<VirtualShardMigrationEntity>()
                .eq("placement_id", record.getPlacementId()).last("FOR UPDATE"));
        long previous = local == null ? 1L : local.getMappingVersion();
        if (previous == version && restored.equals(toDomain(local))) {
            return restored;
        }
        if (previous >= version) {
            throw conflict("repair will not overwrite a divergent or newer directory revision");
        }
        if (local == null) {
            mapper.insert(record);
        } else {
            updateRow(record, previous);
        }
        record.setRecoveryIncident(incident);
        audit(record, local == null ? null : state(local), previous, operator);
        return restored;
    }

    private void updateRow(VirtualShardMigrationEntity entity, long previousVersion) {
        int updated = mapper.update(null, new UpdateWrapper<VirtualShardMigrationEntity>()
                .set("mapping_version", entity.getMappingVersion()).set("epoch", entity.getEpoch())
                .set("migration_id", entity.getMigrationId()).set("state", entity.getState())
                .set("primary_placement_json", entity.getPrimaryPlacementJson())
                .set("target_placement_json", entity.getTargetPlacementJson())
                .set("cutover_not_before", entity.getCutoverNotBefore())
                .set("observation_until", entity.getObservationUntil()).set("copy_cursor", entity.getCopyCursor())
                .set("source_row_count", entity.getSourceRowCount()).set("target_row_count", entity.getTargetRowCount())
                .set("source_checksum", entity.getSourceChecksum()).set("target_checksum", entity.getTargetChecksum())
                .set("cdc_lag", entity.getCdcLag()).set("cutover_completed", entity.getCutoverCompleted())
                .set("operator_name", entity.getOperatorName()).set("failure_reason", entity.getFailureReason())
                .set("updated_at", entity.getUpdatedAt()).eq("placement_id", entity.getPlacementId())
                .eq("mapping_version", previousVersion));
        if (updated != 1) {
            throw conflict("virtual shard mapping changed concurrently; reload before retrying");
        }
    }

    private void requireNoAmbientTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("witness operations must not run inside a directory transaction");
        }
    }

    private void audit(VirtualShardMigrationEntity entity, ShardMigrationState fromState, long previousVersion,
            String operator) {
        VirtualShardMigrationAuditEntity audit = new VirtualShardMigrationAuditEntity();
        audit.setPlacementId(entity.getPlacementId());
        audit.setMigrationId(entity.getMigrationId());
        audit.setFromState(fromState == null ? null : fromState.name());
        audit.setToState(entity.getState());
        audit.setPreviousVersion(previousVersion);
        audit.setNewVersion(entity.getMappingVersion());
        audit.setEpoch(entity.getEpoch());
        audit.setOperatorName(operator);
        audit.setSnapshotJson(writeJson(entity));
        audit.setCreatedAt(databaseTime(databasePrecision(clock.instant())));
        auditMapper.insert(audit);
    }

    private void requireNextState(ShardMigrationState current, ShardMigrationState target) {
        ShardMigrationState expected = switch (current) {
            case PREPARING -> ShardMigrationState.COPYING;
            case COPYING -> ShardMigrationState.CATCHING_UP;
            case CATCHING_UP -> ShardMigrationState.VERIFYING;
            case VERIFYING -> ShardMigrationState.CUTOVER_PENDING;
            case CUTOVER_PENDING -> ShardMigrationState.OBSERVING;
            case OBSERVING -> ShardMigrationState.CLEANUP;
            case CLEANUP -> ShardMigrationState.STABLE;
            default -> null;
        };
        if (target == null || target != expected) {
            throw conflict("invalid migration transition from " + current + " to " + target);
        }
    }

    private void applyEvidence(VirtualShardMigrationEntity entity, VirtualShardMigrationEvidence evidence) {
        if (evidence.copyCursor() != null && evidence.copyCursor().length() > 512
                || evidence.sourceChecksum() != null && evidence.sourceChecksum().length() > 128
                || evidence.targetChecksum() != null && evidence.targetChecksum().length() > 128) {
            throw badRequest("migration evidence exceeds the storage limit");
        }
        if (StringUtils.hasText(evidence.copyCursor())) {
            entity.setCopyCursor(evidence.copyCursor());
        }
        if (evidence.sourceRowCount() != null) {
            entity.setSourceRowCount(evidence.sourceRowCount());
        }
        if (evidence.targetRowCount() != null) {
            entity.setTargetRowCount(evidence.targetRowCount());
        }
        if (StringUtils.hasText(evidence.sourceChecksum())) {
            entity.setSourceChecksum(evidence.sourceChecksum());
        }
        if (StringUtils.hasText(evidence.targetChecksum())) {
            entity.setTargetChecksum(evidence.targetChecksum());
        }
        if (evidence.cdcLag() != null) {
            entity.setCdcLag(evidence.cdcLag());
        }
    }

    private void requireCopyCompleted(VirtualShardMigrationEntity entity) {
        requireTarget(entity);
        if (!StringUtils.hasText(entity.getCopyCursor()) || entity.getSourceRowCount() == null
                || entity.getTargetRowCount() == null) {
            throw conflict("copy cursor and source/target row counts are required before CDC catch-up");
        }
    }

    private void requireCdcCaughtUp(VirtualShardMigrationEntity entity) {
        requireCopyCompleted(entity);
        if (!Objects.equals(entity.getCdcLag(), 0L)) {
            throw conflict("CDC lag must be zero before verification");
        }
    }

    private void requireVerified(VirtualShardMigrationEntity entity) {
        requireCdcCaughtUp(entity);
        if (!Objects.equals(entity.getSourceRowCount(), entity.getTargetRowCount())
                || !StringUtils.hasText(entity.getSourceChecksum())
                || !Objects.equals(entity.getSourceChecksum(), entity.getTargetChecksum())) {
            throw conflict("row counts and checksums must match before cutover");
        }
    }

    private void requireTarget(VirtualShardMigrationEntity entity) {
        if (!StringUtils.hasText(entity.getTargetPlacementJson())) {
            throw conflict("migration target placement is missing");
        }
    }

    SharedShardCopy.Result copyShard(SharedShardCopy.Action action, String namespace, int shard, long expectedVersion,
            String migrationId) throws java.sql.SQLException {
        var current = requireCurrent(namespace, shard);
        requireVersion(current, expectedVersion);
        var placement = toDomain(current);
        if (!migrationId.equals(placement.migrationId()) || Boolean.TRUE.equals(current.getCutoverCompleted())
                || !action.allowed(placement.state())) {
            throw conflict("copy operation does not match the current migration or phase");
        }
        var layout = witness.layout(namespace);
        var digest = layout.fingerprint();
        return verifier.copy(placement, layout).run(action, () -> verifyUnchanged(placement, digest));
    }

    SharedShardCopy.Result handoff(SharedShardHandoff.Action action, String namespace, int shard, long expectedVersion,
            String migrationId) throws java.sql.SQLException {
        var current = requireCurrent(namespace, shard);
        requireVersion(current, expectedVersion);
        var placement = toDomain(current);
        if (!migrationId.equals(placement.migrationId()) || !action.allowed(placement.state())
                || !sharedSwitch(current)) {
            throw conflict("handoff does not match the current migration or phase");
        }
        if (placement.state() == ShardMigrationState.ROLLBACK_PENDING) {
            requireDelayElapsed(current.getCutoverNotBefore(), "rollback propagation delay has not elapsed");
        }
        var layout = witness.layout(namespace);
        var digest = layout.fingerprint();
        var result = verifier.handoff(placement, layout).run(action, () -> verifyUnchanged(placement, digest));
        if (action == SharedShardHandoff.Action.RETIRE) {
            clearEvidence(current);
            if (placement.state() == ShardMigrationState.STABLE) {
                current.setMigrationId(null);
            }
            persist(current, expectedVersion, placement.state(), "shared-writer-retired");
        }
        return result;
    }

    private boolean sharedSwitch(VirtualShardMigrationEntity current) {
        return current.getMigrationId() != null && current.getCopyCursor() != null
                && current.getCopyCursor().startsWith("shared:" + current.getMigrationId() + ":");
    }

    private void requireSharedWriter(VirtualShardMigrationEntity current) {
        try {
            verifier.handoff(toDomain(current), witness.layout(current.getNamespace())).requireActivated();
        } catch (java.sql.SQLException cause) {
            var failure = conflict("cannot verify shared writer before cleanup");
            failure.initCause(cause);
            throw failure;
        }
    }

    String sourceFence(SharedShardFence.Action action, String namespace, int shard, long expectedVersion,
            String migrationId) throws java.sql.SQLException {
        var current = requireCurrent(namespace, shard);
        requireVersion(current, expectedVersion);
        var placement = toDomain(current);
        if (!migrationId.equals(placement.migrationId()) || Boolean.TRUE.equals(current.getCutoverCompleted())) {
            throw conflict("expected the original source of this migration");
        }
        var phase = placement.state();
        boolean allowed = switch (action) {
            case INSTALL -> phase == ShardMigrationState.PREPARING;
            case CHECK -> phase.migrationActive();
            case FREEZE -> phase == ShardMigrationState.CUTOVER_PENDING;
            case REMOVE -> phase == ShardMigrationState.ROLLED_BACK;
        };
        if (!allowed) {
            throw conflict("source fence operation not allowed in this migration phase");
        }
        if (action == SharedShardFence.Action.FREEZE) {
            requireDelayElapsed(current.getCutoverNotBefore(), "cutover propagation delay has not elapsed");
        }
        var layout = witness.layout(namespace);
        var digest = layout.fingerprint();
        return verifier.sourceFence(placement, layout).run(action, () -> verifyUnchanged(placement, digest));
    }

    public ShardSliceAudit auditSlice(String namespace, int shard, long expectedVersion) {
        var current = requireCurrent(namespace, shard);
        requireVersion(current, expectedVersion);
        var placement = toDomain(current);
        if (!placement.state().migrationActive() || placement.migrationTarget() == null) {
            throw conflict("slice audit requires an active migration");
        }
        var layout = witness.layout(namespace);
        var result = verifier.audit(placement, layout);
        verifyUnchanged(placement, result.layoutSha256());
        return result;
    }

    private void verifyUnchanged(VirtualShardPlacement placement, String digest) {
        var checked = directoryView(placement.namespace(), placement.virtualShard());
        if (!checked.layoutSha256().equals(digest) || !checked.overrides().equals(List.of(placement))) {
            throw conflict("migration or layout changed during the operation");
        }
    }

    public VirtualShardMigrationEvidence collect(String namespace, int shard, long expectedVersion) {
        var current = requireCurrent(namespace, shard);
        requireVersion(current, expectedVersion);
        if (state(current) != ShardMigrationState.CUTOVER_PENDING
                && state(current) != ShardMigrationState.ROLLBACK_PENDING) {
            throw conflict("evidence collection requires a frozen migration");
        }
        requireDelayElapsed(current.getCutoverNotBefore(), "propagation delay has not elapsed");
        return collect(current);
    }

    private VirtualShardMigrationEvidence collect(VirtualShardMigrationEntity current) {
        var view = directoryView(current.getNamespace(), null);
        var layout = witness.layout(current.getNamespace());
        if (!view.layoutSha256().equals(layout.fingerprint())) {
            throw conflict("witness layout changed during evidence collection");
        }
        var measured = verifier.collect(toDomain(current), layout, view.overrides());
        if (Boolean.TRUE.equals(current.getCutoverCompleted()) && sharedSwitch(current)
                && !measured.copyCursor().startsWith("shared:" + current.getMigrationId() + ":")) {
            throw conflict("rollback must use the original shared migration");
        }
        checkEvidence(current, measured);
        return measured;
    }

    private void requireFenceEvidence(VirtualShardMigrationEntity current, VirtualShardMigrationEvidence supplied) {
        checkEvidence(current, supplied);
        var measured = collect(current);
        if (!measured.copyCursor().equals(supplied.copyCursor())
                || !measured.sourceRowCount().equals(supplied.sourceRowCount())
                || !measured.sourceChecksum().equals(supplied.sourceChecksum())) {
            throw conflict("approved evidence does not match the current database snapshot");
        }
        applyEvidence(current, measured);
        current.setSwitchEvidence(measured);
    }

    private void checkEvidence(VirtualShardMigrationEntity current, VirtualShardMigrationEvidence evidence) {
        var fence = evidence == null ? null : evidence.fence();
        if (fence == null || !fence.writesDrained() || !current.getMigrationId().equals(fence.migrationId())
                || fence.mappingVersion() != current.getMappingVersion() || fence.sampledAt() == null
                || fence.sampledAt().isBefore(domainTime(current.getCutoverNotBefore()))
                || fence.sampledAt().isAfter(clock.instant())) {
            throw conflict("current post-fence evidence and drained writers are required to switch the primary");
        }
        if (!StringUtils.hasText(evidence.copyCursor()) || evidence.copyCursor().length() > 512
                || evidence.sourceRowCount() == null || evidence.sourceRowCount() < 0
                || !evidence.sourceRowCount().equals(evidence.targetRowCount())
                || !Objects.equals(evidence.cdcLag(), 0L) || !StringUtils.hasText(evidence.sourceChecksum())
                || evidence.sourceChecksum().length() > 128
                || !evidence.sourceChecksum().equals(evidence.targetChecksum())) {
            throw conflict("post-fence counts and checksums must match with zero CDC lag");
        }
    }

    private void requireDelayElapsed(LocalDateTime deadline, String message) {
        if (deadline == null || clock.instant().isBefore(domainTime(deadline))) {
            throw conflict(message);
        }
    }

    private void swapPlacements(VirtualShardMigrationEntity entity) {
        requireTarget(entity);
        String previousPrimary = entity.getPrimaryPlacementJson();
        entity.setPrimaryPlacementJson(entity.getTargetPlacementJson());
        entity.setTargetPlacementJson(previousPrimary);
    }

    private void finishMigration(VirtualShardMigrationEntity entity) {
        entity.setTargetPlacementJson(null);
        if (!sharedSwitch(entity)) {
            entity.setMigrationId(null);
            clearEvidence(entity);
        }
        entity.setCutoverNotBefore(null);
        entity.setObservationUntil(null);
        entity.setCutoverCompleted(false);
        entity.setFailureReason(null);
    }

    private void clearEvidence(VirtualShardMigrationEntity entity) {
        entity.setCopyCursor(null);
        entity.setSourceRowCount(null);
        entity.setTargetRowCount(null);
        entity.setSourceChecksum(null);
        entity.setTargetChecksum(null);
        entity.setCdcLag(null);
    }

    private VirtualShardMigrationEntity requireCurrent(String namespace, int virtualShard) {
        validateCoordinate(namespace, virtualShard);
        VirtualShardMigrationEntity current = mapper.selectById(placementId(namespace, virtualShard));
        verifiedCoordinate(namespace, virtualShard, current);
        if (current == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "virtual shard migration not found");
        }
        return current;
    }

    private void requireVersion(VirtualShardMigrationEntity entity, Long expectedVersion) {
        if (expectedVersion == null || !Objects.equals(entity.getMappingVersion(), expectedVersion)) {
            throw conflict("virtual shard mapping version changed; reload before retrying");
        }
    }

    private void validateCoordinate(String namespace, int virtualShard) {
        validateNamespace(namespace);
        if (virtualShard < 0 || virtualShard >= properties.getVirtualShardCount()) {
            throw badRequest("virtual shard is outside the configured range");
        }
    }

    private void validateNamespace(String namespace) {
        if (namespace == null || !namespace.matches("[a-z0-9-]{1,64}")) {
            throw badRequest("virtual shard namespace is invalid");
        }
    }

    private void requireOperator(String operator) {
        if (!StringUtils.hasText(operator) || operator.length() > 128) {
            throw badRequest("migration operator is required and must not exceed 128 characters");
        }
    }

    private ShardMigrationState state(VirtualShardMigrationEntity entity) {
        try {
            return ShardMigrationState.valueOf(entity.getState());
        } catch (RuntimeException exception) {
            throw new IllegalStateException("stored virtual shard migration state is invalid", exception);
        }
    }

    private VirtualShardPlacement toDomain(VirtualShardMigrationEntity entity) {
        return new VirtualShardPlacement(entity.getNamespace(), entity.getVirtualShard(), entity.getMappingVersion(),
                entity.getEpoch(), state(entity), readPlacement(entity.getPrimaryPlacementJson()),
                readNullablePlacement(entity.getTargetPlacementJson()), domainTime(entity.getCutoverNotBefore()),
                domainTime(entity.getUpdatedAt()), entity.getMigrationId());
    }

    private String writePlacement(PhysicalShardPlacement placement) {
        return writeJson(placement);
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("failed to serialize virtual shard migration state", exception);
        }
    }

    private PhysicalShardPlacement readNullablePlacement(String json) {
        return StringUtils.hasText(json) ? readPlacement(json) : null;
    }

    private PhysicalShardPlacement readPlacement(String json) {
        try {
            return objectMapper.readValue(json, PhysicalShardPlacement.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("stored virtual shard placement is invalid", exception);
        }
    }

    private String placementId(String namespace, int virtualShard) {
        return namespace + ':' + virtualShard;
    }

    private LocalDateTime databaseTime(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private Instant domainTime(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private Instant databasePrecision(Instant value) {
        return value.truncatedTo(ChronoUnit.MICROS);
    }

    private String limit(String value, int maximumLength) {
        return value.length() <= maximumLength ? value : value.substring(0, maximumLength);
    }

    private BusinessException badRequest(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, message);
    }

    private BusinessException conflict(String message) {
        return new BusinessException(ErrorCode.CONFLICT, message);
    }
}
