package com.emall.common.messaging;

import com.emall.common.event.EventContractException;

public record MessageReceiptKey(String messageId, Long shardOwner) {
    public MessageReceiptKey {
        if (shardOwner != null && shardOwner <= 0) {
            throw new EventContractException("a message shard owner must be a positive business key");
        }
    }

    void checkOwner(Long stored) {
        // Historical receipts keep their unknown owner until independently reconciled.
        if (stored != null && !stored.equals(shardOwner)) {
            throw new OwnerConflict();
        }
    }

    static final class OwnerConflict extends EventContractException {
        OwnerConflict() {
            super("message or aggregate belongs to another shard owner");
        }
    }
}
