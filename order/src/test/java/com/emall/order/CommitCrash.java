package com.emall.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public final class CommitCrash {
    private CommitCrash() {
    }

    public static void interrupt(Class<?> entryPoint, DriverManagerDataSource db, Path temp, boolean committed,
            String... options) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path args = temp.resolve("classpath.args");
        Files.writeString(args, "-cp\n\"" + classpath.replace('\\', '/') + "\"\n");
        var arguments = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + args, entryPoint.getName(), temp.toString(), String.valueOf(committed)));
        arguments.addAll(List.of(options));
        var command = new ProcessBuilder(arguments);
        command.environment().put("CONTRACT_DB_URL", db.getUrl());
        command.environment().put("CONTRACT_DB_USER", db.getUsername());
        command.environment().put("CONTRACT_DB_PASSWORD", db.getPassword());
        Path log = temp.resolve("child.log");
        var child = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            Path reached = temp.resolve("reached");
            while (child.isAlive() && !Files.exists(reached) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            if (!Files.exists(reached) || !child.isAlive()) {
                throw new AssertionError("Commit checkpoint not reached: " + Files.readString(log));
            }
        } finally {
            child.destroyForcibly();
            assertThat(child.waitFor(15, TimeUnit.SECONDS)).as("Child process exited").isTrue();
        }
    }

    public static DriverManagerDataSource database() {
        return new DriverManagerDataSource(System.getenv("CONTRACT_DB_URL"), System.getenv("CONTRACT_DB_USER"),
                System.getenv("CONTRACT_DB_PASSWORD"));
    }

    public static void pause(Path work, boolean committed) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                if (!committed) {
                    checkpoint(work);
                }
            }

            @Override
            public void afterCommit() {
                if (committed) {
                    checkpoint(work);
                }
            }
        });
    }

    private static void checkpoint(Path work) {
        try {
            Files.createFile(work.resolve("reached"));
            new CountDownLatch(1).await(90, TimeUnit.SECONDS);
            throw new AssertionError("Parent did not stop the child");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
