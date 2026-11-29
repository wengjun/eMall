package com.emall.inventory.repository;

import com.emall.testsupport.LocalMySql;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.core.Ordered;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.AbstractTestExecutionListener;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@EnabledIfSystemProperty(named = "emall.mysql.home", matches = ".+")
@DirtiesContext
@TestExecutionListeners(listeners = InventoryLocalMySqlIT.Shutdown.class,
        mergeMode = TestExecutionListeners.MergeMode.MERGE_WITH_DEFAULTS)
class InventoryLocalMySqlIT extends InventoryDatabaseContract {
    @TempDir
    static Path work;
    private static LocalMySql database;

    @BeforeAll
    static void start() throws Exception {
        database = new LocalMySql(Path.of(System.getProperty("emall.mysql.home")), work, "emall_inventory", "emall");
        database.start();
    }

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", database::url);
        registry.add("spring.datasource.username", () -> "emall");
        registry.add("spring.datasource.password", database::password);
    }

    public static final class Shutdown extends AbstractTestExecutionListener {
        @Override
        public int getOrder() {
            return Ordered.HIGHEST_PRECEDENCE;
        }

        @Override
        public void afterTestClass(TestContext context) throws Exception {
            // After callbacks run in reverse order; the application closes its pool first.
            if (database != null) {
                database.close();
            }
        }
    }
}
