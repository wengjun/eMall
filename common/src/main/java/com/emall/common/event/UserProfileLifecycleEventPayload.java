package com.emall.common.event;

import java.util.Map;

public record UserProfileLifecycleEventPayload(long accountId, String bindingHash, String status,
        long identityEventVersion, boolean routeReleaseConfirmed,
        boolean bindingReleaseConfirmed) implements VersionedEventPayload {
    public static final int CURRENT_SCHEMA_VERSION = 1;
    public static final int DELETION_SCHEMA_VERSION = 3;
    private static final String BINDING_SCOPE = "ACCOUNT_AND_BINDING";

    public UserProfileLifecycleEventPayload {
        if (bindingReleaseConfirmed && (!routeReleaseConfirmed || bindingHash == null || bindingHash.isBlank()
                || !"CLOSED".equals(status) || accountId < 1 || identityEventVersion < 1)) {
            throw new IllegalArgumentException("binding release requires a closed, versioned account and binding");
        }
    }

    public UserProfileLifecycleEventPayload(long accountId, String bindingHash, String status,
            long identityEventVersion) {
        this(accountId, bindingHash, status, identityEventVersion, false, false);
    }

    public UserProfileLifecycleEventPayload(long accountId, String bindingHash, String status,
            long identityEventVersion, boolean routeReleaseConfirmed) {
        this(accountId, bindingHash, status, identityEventVersion, routeReleaseConfirmed, false);
    }

    public static UserProfileLifecycleEventPayload afterBindingRelease(long accountId, String bindingHash,
            long identityEventVersion) {
        return new UserProfileLifecycleEventPayload(accountId, bindingHash, "CLOSED", identityEventVersion, true, true);
    }

    @Override
    public int schemaVersion() {
        return bindingReleaseConfirmed ? DELETION_SCHEMA_VERSION : routeReleaseConfirmed ? 2 : CURRENT_SCHEMA_VERSION;
    }

    @Override
    public Map<String, Object> toMap() {
        if (bindingReleaseConfirmed) {
            return Map.of("accountId", accountId, "bindingHash", bindingHash, "status", status, "identityEventVersion",
                    identityEventVersion, "routeReleaseConfirmed", true, "releaseScope", BINDING_SCOPE);
        }
        if (routeReleaseConfirmed) {
            return Map.of("accountId", accountId, "bindingHash", bindingHash, "status", status, "identityEventVersion",
                    identityEventVersion, "routeReleaseConfirmed", true);
        }
        return Map.of("accountId", accountId, "bindingHash", bindingHash, "status", status, "identityEventVersion",
                identityEventVersion);
    }

    public static UserProfileLifecycleEventPayload from(OutboxEvent event) {
        boolean deletion = EventTypes.USER_PROFILE_DELETION_COMPLETED.equals(event.eventType());
        EventPayloadValues.requireSupported(event, 1, deletion ? DELETION_SCHEMA_VERSION : CURRENT_SCHEMA_VERSION);
        Map<String, Object> payload = event.payload();
        boolean confirmed = deletion && event.schemaVersion() >= 2;
        boolean scoped = deletion && event.schemaVersion() == DELETION_SCHEMA_VERSION;
        if (confirmed && !Boolean.TRUE.equals(payload.get("routeReleaseConfirmed"))) {
            throw new IllegalArgumentException("deletion receipt requires explicit route release confirmation");
        }
        if (scoped && !BINDING_SCOPE.equals(payload.get("releaseScope"))) {
            throw new IllegalArgumentException("deletion receipt requires an explicit account and binding scope");
        }
        return new UserProfileLifecycleEventPayload(EventPayloadValues.requiredLong(payload, "accountId"),
                EventPayloadValues.optionalString(payload, "bindingHash", ""),
                EventPayloadValues.requiredString(payload, "status"),
                EventPayloadValues.requiredLong(payload, "identityEventVersion"), confirmed, scoped);
    }
}
