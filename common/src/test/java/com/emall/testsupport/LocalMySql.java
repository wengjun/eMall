package com.emall.testsupport;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class LocalMySql implements AutoCloseable {
    private final Path home;
    private final Path data;
    private final Path work;
    private final String database;
    private final String username;
    private final String password = UUID.randomUUID().toString();
    private String url;
    private Process server;

    public LocalMySql(Path home, Path work, String database, String username) throws IOException {
        if (!database.matches("emall_[a-z0-9_]{1,40}") || !username.matches("[a-z][a-z0-9_]{0,30}")) {
            throw new IllegalArgumentException("Expected a test database and account name");
        }
        this.database = database;
        this.username = username;
        this.home = home.toRealPath();
        this.work = work;
        this.data = Files.createDirectory(work.resolve("data"));
    }

    public void start() throws Exception {
        start(0);
    }

    public void start(int replicationServerId) throws Exception {
        if (replicationServerId < 0 || server != null) {
            throw new IllegalStateException("invalid server ID or already started");
        }
        Process init = launch("init.log", "--initialize-insecure");
        try {
            if (!init.waitFor(90, TimeUnit.SECONDS) || init.exitValue() != 0) {
                throw new IOException("MySQL initialization failed: " + work.resolve("init.log"));
            }
        } finally {
            stop(init);
        }
        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        url = "jdbc:mysql://127.0.0.1:" + port + "/" + database + "?sslMode=DISABLED&allowPublicKeyRetrieval=true"
                + "&connectTimeout=1500&socketTimeout=10000";
        Path bootstrap = work.resolve("bootstrap.sql");
        String localBootstrap = replicationServerId > 0 ? "SET SESSION sql_log_bin=0;\n" : "";
        Files.writeString(bootstrap, localBootstrap + """
                ALTER USER 'root'@'localhost' IDENTIFIED BY '%1$s';
                CREATE DATABASE `%2$s`;
                CREATE USER '%3$s'@'%%' IDENTIFIED BY '%1$s';
                GRANT ALL PRIVILEGES ON `%2$s`.* TO '%3$s'@'%%';
                """.formatted(password, database, username));
        try {
            var flags = new ArrayList<>(List.of("--port=" + port, "--bind-address=127.0.0.1", "--mysqlx=OFF",
                    "--init-file=" + bootstrap.toAbsolutePath()));
            if (replicationServerId > 0) {
                flags.addAll(List.of("--server-id=" + replicationServerId, "--gtid-mode=ON",
                        "--enforce-gtid-consistency=ON", "--relay-log=contract-relay"));
            }
            server = launch("server.log", flags.toArray(String[]::new));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (server.isAlive() && System.nanoTime() < deadline) {
                try (var db = DriverManager.getConnection(url, username, password);
                        var query = db.createStatement();
                        var rows = query.executeQuery("SELECT VERSION()")) {
                    if (!rows.next() || !rows.getString(1).startsWith("8.4.")) {
                        throw new IOException("This test requires MySQL 8.4");
                    }
                    return;
                } catch (SQLException e) {
                    Thread.sleep(250);
                }
            }
            throw new IOException("Isolated MySQL did not become ready: " + work.resolve("server.log"));
        } finally {
            Files.deleteIfExists(bootstrap);
        }
    }

    public String url() {
        return url;
    }

    /** Connects two already running, fixture-owned GTID servers. */
    public void follow(LocalMySql source) throws SQLException {
        if (source == this || server == null || source.server == null || !server.isAlive()
                || !source.server.isAlive()) {
            throw new IllegalStateException("replication requires two live isolated servers");
        }
        String secret = UUID.randomUUID().toString().replace("-", "");
        String account = "repl_" + UUID.randomUUID().toString().substring(0, 8);
        int port;
        try (var db = DriverManager.getConnection(source.url, "root", source.password);
                var sql = db.createStatement()) {
            try (var row = sql.executeQuery("SELECT @@port")) {
                row.next();
                port = row.getInt(1);
            }
            sql.execute("SET SESSION sql_log_bin=0");
            sql.execute("CREATE USER '" + account + "'@'127.0.0.1' IDENTIFIED BY '" + secret + "'");
            sql.execute("GRANT REPLICATION SLAVE ON *.* TO '" + account + "'@'127.0.0.1'");
        }
        try (var db = DriverManager.getConnection(url, "root", password); var sql = db.createStatement()) {
            sql.execute("SET GLOBAL super_read_only=ON");
            sql.execute("CHANGE REPLICATION SOURCE TO SOURCE_HOST='127.0.0.1', SOURCE_PORT=" + port + ", SOURCE_USER='"
                    + account + "', SOURCE_PASSWORD='" + secret + "', SOURCE_AUTO_POSITION=1, GET_SOURCE_PUBLIC_KEY=1");
            sql.execute("START REPLICA");
        }
    }

    public String password() {
        return password;
    }

    /** Terminates only this fixture's server, without the normal SQL shutdown. */
    public void crash() throws InterruptedException {
        if (server == null || !server.isAlive()) {
            throw new IllegalStateException("no live fixture server to crash");
        }
        stop(server);
    }

    private Process launch(String log, String... flags) throws IOException {
        String executable = System.getProperty("os.name").startsWith("Windows") ? "mysqld.exe" : "mysqld";
        var command = new ArrayList<>(List.of(home.resolve("bin").resolve(executable).toString(), "--no-defaults",
                "--basedir=" + home, "--datadir=" + data.toAbsolutePath(), "--innodb-buffer-pool-size=64M",
                "--local-infile=OFF", "--secure-file-priv=NULL", "--log-error=" + work.resolve(log).toAbsolutePath()));
        if (!System.getProperty("os.name").startsWith("Windows")) {
            command.add("--socket=" + work.resolve("private.sock").toAbsolutePath());
        } else {
            // Own the server PID, not a monitor that can exit while InnoDB still holds the
            // temporary files.
            command.add("--no-monitor");
        }
        command.addAll(List.of(flags));
        return new ProcessBuilder(command).directory(work.toFile()).redirectErrorStream(true)
                .redirectOutput(work.resolve(log + ".console").toFile()).start();
    }

    @Override
    public void close() throws Exception {
        if (server != null && server.isAlive()) {
            try (var db = DriverManager.getConnection(url, "root", password); var sql = db.createStatement()) {
                sql.execute("SHUTDOWN");
            } catch (SQLException ignored) {
                // The connection can disappear before the shutdown reply arrives.
            } finally {
                if (!server.waitFor(10, TimeUnit.SECONDS)) {
                    stop(server);
                }
            }
        }
        ProcessFiles.awaitRelease(data);
        ProcessFiles.awaitRelease(work.resolve("server.log"));
        ProcessFiles.awaitRelease(work.resolve("server.log.console"));
    }

    private static void stop(Process process) throws InterruptedException {
        if (process.isAlive()) {
            process.destroyForcibly();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Isolated MySQL process did not stop");
            }
        }
    }
}
