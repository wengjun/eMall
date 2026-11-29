package com.emall.inventory.service;

import com.emall.testsupport.MySqlContractDatabase;
import java.nio.file.Path;
import javax.sql.DataSource;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

class InventoryRouteMySqlIT extends InventoryRouteTransactionContract {
    @TempDir
    static Path work;

    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, true);

    @Override
    DataSource database() {
        return MYSQL.dataSource();
    }
}
