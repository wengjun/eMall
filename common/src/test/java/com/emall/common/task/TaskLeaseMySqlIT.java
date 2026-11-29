package com.emall.common.task;

import com.emall.testsupport.MySqlContractDatabase;
import java.nio.file.Path;
import javax.sql.DataSource;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

class TaskLeaseMySqlIT extends TaskLeaseDatabaseContract {
    @TempDir
    static Path work;

    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, false);

    @Override
    DataSource database() {
        return MYSQL.dataSource();
    }
}
