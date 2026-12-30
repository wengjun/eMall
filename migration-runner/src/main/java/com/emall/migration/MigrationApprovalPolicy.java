package com.emall.migration;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.springframework.util.StringUtils;

final class MigrationApprovalPolicy implements Callback {
    private static final Pattern VERSIONED = Pattern.compile("V[0-9][0-9._]*__.+\\.sql");
    private final MigrationTarget target;
    private final Map<String, MigrationScriptSafetyValidator.Script> scripts;

    MigrationApprovalPolicy(MigrationTarget target, Map<String, MigrationScriptSafetyValidator.Script> scripts) {
        this.target = target;
        this.scripts = Map.copyOf(scripts);
    }

    void offline() {
        check(name -> true);
    }

    void beforeHistoryLookup() {
        // SQL callbacks may run during Flyway info(), before the database has supplied
        // a history.
        check(name -> !VERSIONED.matcher(name).matches());
    }

    void beforeMigrate(MigrationInfo[] history) {
        Set<String> applied = Arrays.stream(history).filter(info -> info.getVersion() != null
                && info.getChecksum() != null && info.getInstalledRank() != null
                && (info.getState() == MigrationState.SUCCESS || info.getState() == MigrationState.OUT_OF_ORDER))
                .map(info -> filename(info.getScript())).filter(name -> VERSIONED.matcher(name).matches())
                .collect(Collectors.toSet());
        check(name -> !applied.contains(name));
    }

    private void check(Predicate<String> included) {
        var forbidden = scripts.entrySet().stream().filter(e -> included.test(e.getKey()) && e.getValue().destructive())
                .map(e -> e.getValue().name()).sorted().toList();
        if (!forbidden.isEmpty()) {
            requireApproval(String.join(", ", forbidden));
        }
    }

    private void requireApproval(String names) {
        if (target.phase() == MigrationPhase.EXPAND) {
            throw new IllegalStateException("expand migration contains destructive DDL: " + names);
        }
        if (!target.allowDestructiveChanges() || !StringUtils.hasText(target.minimumCompatibleVersion())
                || !StringUtils.hasText(target.approvalReference())) {
            throw new IllegalStateException("contract migration requires destructive-change approval, "
                    + "minimum compatible version, and approval reference");
        }
    }

    static String filename(String script) {
        String normalized = script.replace('\\', '/');
        return normalized.substring(normalized.lastIndexOf('/') + 1);
    }

    @Override
    public boolean supports(Event event, Context context) {
        return event == Event.BEFORE_EACH_MIGRATE;
    }

    @Override
    public boolean canHandleInTransaction(Event event, Context context) {
        return true;
    }

    @Override
    public void handle(Event event, Context context) {
        MigrationDeadline.check();
        String name = filename(context.getMigrationInfo().getScript());
        var script = scripts.get(name);
        if (script == null || !script.unchanged()) {
            throw new IllegalStateException("migration asset is missing, uninspected, or changed: " + name);
        }
        // Recheck the script Flyway is actually about to run, even if preflight saw a
        // different history.
        if (script.destructive()) {
            requireApproval(name);
        }
    }

    @Override
    public String getCallbackName() {
        return "migration-approval";
    }
}
