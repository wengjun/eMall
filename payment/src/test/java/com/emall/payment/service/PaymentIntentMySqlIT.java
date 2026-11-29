package com.emall.payment.service;

import com.emall.testsupport.MySqlContractDatabase;
import java.nio.file.Path;
import javax.sql.DataSource;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

class PaymentIntentMySqlIT extends PaymentIntentDatabaseContract {
    @TempDir
    static Path work;

    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, true);

    @Override
    protected DataSource database() {
        return MYSQL.dataSource();
    }
}
