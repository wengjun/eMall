package com.emall.common.messaging;

import com.emall.common.event.EventContractException;

public record AggregateVersionClaim(String claimId, String eventId, long previousVersion, long claimedVersion,
        boolean inserted, boolean accepted) {
    static AggregateVersionClaim unsequenced(String claimId, String eventId, long baseline) {
        if (baseline != 0) {
            throw new EventContractException("unsequenced event after versioned baseline: " + claimId);
        }
        return new AggregateVersionClaim(claimId, eventId, 0L, 0L, false, true);
    }

    public static AggregateVersionClaim rejected(String claimId, String eventId, long currentVersion,
            long requestedVersion) {
        return new AggregateVersionClaim(claimId, eventId, currentVersion, requestedVersion, false, false);
    }
}
