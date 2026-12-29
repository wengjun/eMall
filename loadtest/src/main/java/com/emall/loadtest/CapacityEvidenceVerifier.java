package com.emall.loadtest;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.time.Instant;

final class CapacityEvidenceVerifier {
    private static final Set<String> REQUIRED_PATTERNS =
            Set.of("constant", "step", "spike", "soak", "fault_recovery", "breakpoint");
    private static final double MAX_QPS_COEFFICIENT_OF_VARIATION = 0.10;

    CapacityEvidence verify(List<CapacityReport> reports, int requiredRepetitions, long targetHttpInflight,
            java.util.function.ToLongFunction<String> readInflight) {
        if (requiredRepetitions <= 0 || targetHttpInflight <= 0) {
            throw new IllegalArgumentException("required repetitions and HTTP target must be positive");
        }
        List<CapacityReport> sorted = reports.stream().sorted(Comparator.comparing(CapacityReport::runId)).toList();
        List<String> reasons = new ArrayList<>();
        if (requiredRepetitions < 2) {
            reasons.add("at least two independent runs per pattern are required");
        }
        Set<String> runIds = new HashSet<>();
        for (CapacityReport report : sorted) {
            if (report.schemaVersion() != CapacityReport.CURRENT_SCHEMA) {
                reasons.add("unsupported capacity report schema: " + report.runId());
            }
            if (!runIds.add(report.runId())) {
                reasons.add("duplicate run ID: " + report.runId());
            }
            if (!"PREPRODUCTION_RUN_ELIGIBLE".equals(report.status())) {
                reasons.add("run is not eligible: " + report.runId());
            }
        }

        Instant previousEnd = null;
        for (var report : sorted.stream().sorted(Comparator.comparing(r -> Instant.parse(r.startedAt()))).toList()) {
            Instant start = Instant.parse(report.startedAt());
            Instant end = Instant.parse(report.finishedAt());
            if (!end.isAfter(start) || previousEnd != null && start.isBefore(previousEnd)) {
                reasons.add("invalid or overlapping evidence measurement window: " + report.runId());
            }
            if (previousEnd == null || end.isAfter(previousEnd)) {
                previousEnd = end;
            }
        }
        Map<String, List<CapacityReport>> byPattern =
                sorted.stream().collect(Collectors.groupingBy(CapacityReport::pattern));
        if (sorted.stream().map(CapacityReport::metadata).distinct().count() > 1) {
            reasons.add("deployment, resources and authentication must match across evidence runs");
        }
        if (sorted.stream().map(CapacityReport::scenario).distinct().count() > 1
                || sorted.stream().map(CapacityReport::dataModel).distinct().count() > 1) {
            reasons.add("scenario, data cardinalities and traffic mix must match across evidence runs");
        }
        if (sorted.stream().map(CapacityReport::thresholds).distinct().count() > 1 || sorted.stream().map(report -> {
            var model = report.capacityModel();
            return new WorkerReport.CapacityInputs(model.projectedCells(), model.scalingEfficiency(), model.headroom(),
                    model.targetPeakConcurrency(), model.sessionThinkSeconds());
        }).distinct().count() > 1) {
            reasons.add("SLO thresholds and projection assumptions must match across evidence runs");
        }
        byPattern.forEach((pattern, runs) -> {
            if (runs.stream().map(report -> List.of(report.expectedWorkers(), report.maxInflightPerWorker(),
                    report.globalTargetQps())).distinct().count() > 1) {
                reasons.add(pattern + " repetitions must use the same generator configuration and target QPS");
            }
        });
        Set<String> missingPatterns = new LinkedHashSet<>(REQUIRED_PATTERNS);
        missingPatterns.removeAll(byPattern.keySet());
        if (!missingPatterns.isEmpty()) {
            reasons.add("missing test patterns: " + String.join(", ", missingPatterns));
        }
        REQUIRED_PATTERNS.forEach(pattern -> {
            int count = byPattern.getOrDefault(pattern, List.of()).size();
            if (count < requiredRepetitions) {
                reasons.add(pattern + " has " + count + " runs; " + requiredRepetitions + " required");
            }
        });

        Set<String> commits = sorted.stream().map(report -> report.metadata().gitCommit())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> environments = sorted.stream().map(report -> report.metadata().environment())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (commits.size() != 1) {
            reasons.add("all evidence runs must use the same Git commit");
        }
        if (environments.size() != 1) {
            reasons.add("all evidence runs must use the same preproduction environment");
        }

        List<CapacityReport> baselines = byPattern.getOrDefault("constant", List.of());
        double meanQps = meanQps(baselines);
        double coefficientOfVariation = coefficientOfVariation(baselines, meanQps);
        if (!baselines.isEmpty() && coefficientOfVariation > MAX_QPS_COEFFICIENT_OF_VARIATION) {
            reasons.add("constant baseline QPS coefficient of variation exceeded 10%");
        }
        boolean targetMet =
                List.of("constant", "step", "soak").stream().allMatch(pattern -> byPattern.containsKey(pattern)
                        && byPattern.get(pattern).stream().allMatch(report -> report.capacityModel().targetMet()));
        if (!targetMet) {
            reasons.add("horizontal capacity model did not meet the peak concurrency target");
        }

        var observations = new java.util.TreeMap<String, Long>();
        var spikes = byPattern.getOrDefault("spike", List.of());
        for (var spike : spikes) {
            try {
                long bound = readInflight.applyAsLong(spike.runId());
                if (bound < 0 || bound > spike.metrics().peakInflight()
                        || bound > (long) spike.expectedWorkers() * spike.maxInflightPerWorker()) {
                    reasons.add("gateway observation exceeds generator bounds: " + spike.runId());
                    continue;
                }
                observations.put(spike.runId(), bound);
                if (bound < targetHttpInflight) {
                    reasons.add("measured HTTP in-flight lower bound below target: " + spike.runId());
                }
            } catch (IllegalArgumentException ex) {
                reasons.add(spike.runId() + ": " + ex.getMessage());
            }
        }
        boolean httpTargetMet = observations.size() == spikes.size() && observations.size() >= requiredRepetitions
                && observations.values().stream().allMatch(bound -> bound >= targetHttpInflight);
        int eligibleRuns =
                (int) sorted.stream().filter(report -> "PREPRODUCTION_RUN_ELIGIBLE".equals(report.status())).count();
        long worstP99 = sorted.stream().mapToLong(report -> report.metrics().p99Micros()).max().orElse(0L);
        return new CapacityEvidence(2, reasons.isEmpty() ? "VERIFIED" : "UNVERIFIED", requiredRepetitions, eligibleRuns,
                sorted.stream().map(CapacityReport::runId).toList(), byPattern.keySet().stream().sorted().toList(),
                environments.size() == 1 ? environments.iterator().next() : "mixed",
                commits.size() == 1 ? commits.iterator().next() : "mixed", meanQps, coefficientOfVariation, worstP99,
                targetMet, targetHttpInflight, Map.copyOf(observations), httpTargetMet, List.copyOf(reasons));
    }

    private double meanQps(List<CapacityReport> reports) {
        return reports.stream().mapToDouble(report -> report.metrics().measuredQps()).average().orElse(0.0);
    }

    private double coefficientOfVariation(List<CapacityReport> reports, double mean) {
        if (reports.size() < 2 || mean == 0.0) {
            return 0.0;
        }
        double variance = reports.stream().mapToDouble(report -> {
            double difference = report.metrics().measuredQps() - mean;
            return difference * difference;
        }).sum() / reports.size();
        return Math.sqrt(variance) / mean;
    }
}
