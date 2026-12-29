package com.emall.common.messaging;

public interface ProcessedMessageRepository {
    /**
     * A DEAD receipt must request dead-letter delivery again, not acknowledge a
     * duplicate.
     */
    boolean markProcessing(MessageReceiptKey key);

    default void rollbackRejectedClaim(MessageReceiptKey key) {
        // Persistent repositories roll back the claim with the business transaction.
    }

    void markProcessed(MessageReceiptKey key);

    int markFailed(MessageReceiptKey key, String errorCode, String lastError);

    void markDead(MessageReceiptKey key, String errorCode, String lastError);

    default boolean markProcessing(String messageId) {
        return markProcessing(new MessageReceiptKey(messageId, null));
    }

    default void markProcessed(String messageId) {
        markProcessed(new MessageReceiptKey(messageId, null));
    }

    default int markFailed(String messageId, String errorCode, String lastError) {
        return markFailed(new MessageReceiptKey(messageId, null), errorCode, lastError);
    }

    default void markDead(String messageId, String errorCode, String lastError) {
        markDead(new MessageReceiptKey(messageId, null), errorCode, lastError);
    }
}
