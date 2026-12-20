package com.emall.order.messaging;

import com.emall.order.CommitCrash;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

/**
 * Child process for testing a lost consumer, not a simulated exception in the
 * listener.
 */
final class PaymentConsumerProcess extends PaymentConsumerTransactionContract {
    @Override
    protected DataSource dataSource() {
        return CommitCrash.database();
    }

    public static void main(String[] args) throws Exception {
        var fixture = new PaymentConsumerProcess();
        fixture.attachPersistence();
        Path work = Path.of(args[0]);
        boolean committed = Boolean.parseBoolean(args[1]);
        Runnable hook = () -> CommitCrash.pause(work, committed);
        if (args.length == 2) {
            fixture.consumeWithReceiptHook(Files.readString(work.resolve("event.json")), hook);
        } else {
            try (var listener = PaymentBrokerListener.start(args[2], args[3], args[4], record -> {
                try {
                    fixture.consumeWithReceiptHook(record.value(), hook);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            })) {
                new CountDownLatch(1).await(120, TimeUnit.SECONDS);
            }
        }
        throw new AssertionError("Listener returned without a process crash");
    }
}
