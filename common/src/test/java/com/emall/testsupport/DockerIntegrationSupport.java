package com.emall.testsupport;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.testcontainers.DockerClientFactory;

public final class DockerIntegrationSupport {
    public static final String CONDITION = "com.emall.testsupport.DockerIntegrationSupport#isDockerAvailable";
    private static final long DOCKER_CHECK_TIMEOUT_SECONDS =
            Long.getLong("emall.testcontainers.docker-check-timeout-seconds", 90L);
    private static final Probe DOCKER = new Probe(DockerIntegrationSupport::checkDockerWithTimeout);

    private DockerIntegrationSupport() {
    }

    public static boolean isDockerAvailable() {
        return DOCKER.available(Boolean.getBoolean("emall.integration.require-docker"));
    }

    static final class Probe {
        private final BooleanSupplier check;
        private Boolean result;

        Probe(BooleanSupplier check) {
            this.check = check;
        }

        synchronized boolean available(boolean required) {
            if (result == null) {
                result = check.getAsBoolean();
            }
            if (required && !result) {
                throw new IllegalStateException("Docker is required for production integration tests");
            }
            return result;
        }
    }

    private static boolean checkDockerWithTimeout() {
        ExecutorService executor = Executors.newSingleThreadExecutor(daemonThreadFactory());
        CompletableFuture<Boolean> future =
                CompletableFuture.supplyAsync(DockerIntegrationSupport::checkDocker, executor);
        try {
            return future.get(DOCKER_CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException ex) {
            return false;
        } finally {
            executor.shutdownNow();
        }
    }

    private static boolean checkDocker() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Throwable ex) {
            return false;
        }
    }

    private static ThreadFactory daemonThreadFactory() {
        return task -> {
            Thread thread = new Thread(task, "docker-availability-check");
            thread.setDaemon(true);
            return thread;
        };
    }
}
