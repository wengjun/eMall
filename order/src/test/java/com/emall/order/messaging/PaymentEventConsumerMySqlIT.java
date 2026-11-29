package com.emall.order.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.testsupport.MySqlContractDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PaymentEventConsumerMySqlIT extends PaymentConsumerTransactionContract {
    @TempDir
    static Path work;

    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, true);

    @Override
    protected DataSource dataSource() {
        return MYSQL.dataSource();
    }

    @ParameterizedTest(name = "lost consumer, commit durable = {0}")
    @ValueSource(booleans = {false, true})
    void abruptExitAndRedeliveryOnEitherSideOfCommit(boolean committed, @TempDir Path temp) throws Exception {
        String payload = message();
        Files.writeString(temp.resolve("event.json"), payload);
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path args = temp.resolve("classpath.args");
        Files.writeString(args, "-cp\n\"" + classpath.replace('\\', '/') + "\"\n");
        var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + args,
                PaymentConsumerProcess.class.getName(), temp.toString(), String.valueOf(committed));
        var db = MYSQL.dataSource();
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
            assertThat(Files.exists(reached) && child.isAlive()).as("Commit checkpoint: %s", Files.readString(log))
                    .isTrue();
        } finally {
            child.destroyForcibly();
            assertThat(child.waitFor(15, TimeUnit.SECONDS)).as("Consumer process exited").isTrue();
        }
        verifyCrashRecovery(payload, committed);
    }
}
