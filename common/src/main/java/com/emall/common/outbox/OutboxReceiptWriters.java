package com.emall.common.outbox;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class OutboxReceiptWriters implements Executor, AutoCloseable {
    private final int capacity;
    private final ThreadPoolExecutor executor;
    private int reserved;
    private boolean closed;

    OutboxReceiptWriters(String service, int threads, int capacity) {
        this.capacity = capacity;
        var sequence = new AtomicInteger();
        executor = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(capacity),
                task -> {
                    var thread = new Thread(task, "outbox-receipts-" + service + "-" + sequence.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
        executor.allowCoreThreadTimeOut(true);
    }

    synchronized int reserve(int requested) {
        if (closed) {
            throw new IllegalStateException("outbox publisher is closed");
        }
        int granted = Math.min(requested, capacity - reserved);
        reserved += granted;
        return granted;
    }

    synchronized void release(int count) {
        reserved -= count;
        if (closed && reserved == 0) {
            executor.shutdown();
        }
    }

    @Override
    public void execute(Runnable task) {
        executor.execute(task);
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (reserved == 0) {
            executor.shutdown();
        }
    }
}
