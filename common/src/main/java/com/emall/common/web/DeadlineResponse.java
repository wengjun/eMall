package com.emall.common.web;

import java.io.IOException;
import java.io.InputStream;
import java.io.FilterInputStream;
import java.net.SocketTimeoutException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpResponse;

/**
 * The JDK transport delivers headers before the response body has finished
 * streaming.
 */
final class DeadlineResponse implements ClientHttpResponse {
    private static final ScheduledThreadPoolExecutor TIMER = timer();
    private final ClientHttpResponse delegate;
    private final ScheduledFuture<?> expiry;
    private final long deadline;
    private boolean completed;
    private Runnable onCompletion;

    synchronized void onCompletion(Runnable callback) {
        if (completed) {
            callback.run();
        } else {
            onCompletion = callback;
        }
    }

    private synchronized void complete() {
        if (!completed) {
            completed = true;
            if (onCompletion != null) {
                onCompletion.run();
            }
        }
    }

    DeadlineResponse(ClientHttpResponse delegate, long remainingNanos) {
        this.delegate = delegate;
        deadline = System.nanoTime() + remainingNanos;
        expiry = TIMER.schedule(this::abortBody, remainingNanos, TimeUnit.NANOSECONDS);
    }

    private static ScheduledThreadPoolExecutor timer() {
        var timer = new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "outbound-body-deadlines");
            thread.setDaemon(true);
            return thread;
        });
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }

    private void abortBody() {
        try {
            delegate.getBody().close();
        } catch (IOException ignored) {
            // The transport may already have closed the stream.
        } finally {
            complete();
        }
    }

    @Override
    public InputStream getBody() throws IOException {
        if (deadline - System.nanoTime() <= 0) {
            abortBody();
            throw new SocketTimeoutException("response body deadline elapsed");
        }
        InputStream body;
        try {
            body = delegate.getBody();
        } catch (IOException ex) {
            close();
            throw ex;
        }
        return new FilterInputStream(body) {
            @Override
            public int read() throws IOException {
                try {
                    return checked(super.read());
                } catch (IOException e) {
                    abortBody();
                    throw e;
                }
            }

            @Override
            public int read(byte[] bytes, int off, int len) throws IOException {
                try {
                    return checked(super.read(bytes, off, len));
                } catch (IOException e) {
                    abortBody();
                    throw e;
                }
            }

            private int checked(int result) {
                if (result == -1) {
                    expiry.cancel(false);
                    complete();
                }
                return result;
            }

            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    expiry.cancel(false);
                    complete();
                }
            }
        };
    }

    @Override
    public HttpHeaders getHeaders() {
        return delegate.getHeaders();
    }

    @Override
    public HttpStatusCode getStatusCode() throws IOException {
        return delegate.getStatusCode();
    }

    @Override
    public String getStatusText() throws IOException {
        return delegate.getStatusText();
    }

    @Override
    public void close() {
        try {
            delegate.close();
        } finally {
            expiry.cancel(false);
            complete();
        }
    }
}
