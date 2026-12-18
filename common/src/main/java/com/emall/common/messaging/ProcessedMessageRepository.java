package com.emall.common.messaging;

public interface ProcessedMessageRepository {
    /**
     * A DEAD receipt must request dead-letter delivery again, not acknowledge a
     * duplicate.
     */
    boolean markProcessing(String messageId);

    void markProcessed(String messageId);

    int markFailed(String messageId, String errorCode, String lastError);

    void markDead(String messageId, String errorCode, String lastError);
}
