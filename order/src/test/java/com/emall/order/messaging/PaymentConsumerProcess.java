package com.emall.order.messaging;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Child process for testing a lost consumer, not a simulated exception in the
 * listener.
 */
final class PaymentConsumerProcess extends PaymentConsumerTransactionContract {
    @Override
    protected DataSource dataSource() {
        return new DriverManagerDataSource(System.getenv("CONTRACT_DB_URL"), System.getenv("CONTRACT_DB_USER"),
                System.getenv("CONTRACT_DB_PASSWORD"));
    }

    public static void main(String[] args) throws Exception {
        var fixture = new PaymentConsumerProcess();
        fixture.attachPersistence();
        Path work = Path.of(args[0]);
        boolean committed = Boolean.parseBoolean(args[1]);
        fixture.consumeWithReceiptHook(Files.readString(work.resolve("event.json")),
                () -> TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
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
                }));
        throw new AssertionError("Listener returned without a process crash");
    }

    private static void checkpoint(Path work) {
        try {
            Files.createFile(work.resolve("reached"));
            new CountDownLatch(1).await(90, TimeUnit.SECONDS);
            throw new AssertionError("Parent did not stop consumer");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
