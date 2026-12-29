package com.emall.loadtest;

import java.util.List;
import java.util.Map;

public record CapacityEvidence(int schemaVersion, String status, int requiredRepetitions, int eligibleRuns,
        List<String> runIds, List<String> coveredPatterns, String environment, String gitCommit, double baselineMeanQps,
        double baselineQpsCoefficientOfVariation, long worstP99Micros, boolean capacityModelTargetMet,
        long targetHttpInflight, Map<String, Long> spikeInflightLowerBounds, boolean httpInflightTargetMet,
        List<String> reasons) {
}
