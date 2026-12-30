package com.emall.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.FileSystemUtils;

@EnabledIfSystemProperty(named = "emall.envtest.assets", matches = ".+")
class LocalApiAdmissionIT {
    private static final Path ROOT = Path.of("..").toAbsolutePath().normalize();
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    private final Path assets = Path.of(System.getProperty("emall.envtest.assets", ".")).toAbsolutePath();
    @TempDir
    Path work;

    @AfterEach
    void cleanUpServerFilesOnWindows() throws IOException, InterruptedException {
        if (!WINDOWS) {
            return;
        }
        // Windows can retain file handles briefly after the child processes exit.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            try {
                FileSystemUtils.deleteRecursively(work.resolve("data"));
                Files.deleteIfExists(work.resolve("etcd.log"));
                Files.deleteIfExists(work.resolve("kube-apiserver.log"));
                return;
            } catch (IOException locked) {
                if (System.nanoTime() >= deadline) {
                    throw locked;
                }
                Thread.sleep(100);
            }
        }
    }

    @Test
    void admitsTheExactValidatedReleaseAgainstAnIsolatedApiServer() throws Exception {
        Path evidence = ROOT.resolve(System.getProperty("emall.manifest.evidence", "target/release-validation"));
        assertThat(evidence.resolve("validated.sha256")).isRegularFile();
        for (String tool : List.of("etcd", "kube-apiserver", "kubectl")) {
            assertThat(Path.of(binary(tool))).isRegularFile();
        }
        certificates();
        int[] ports = ports();
        String etcdUrl = loopback(ports[0]);
        String peerUrl = loopback(ports[1]);
        String apiUrl = loopback(ports[2]);
        Path config = work.resolve("test.config");
        Files.writeString(config, """
                apiVersion: v1
                kind: Config
                clusters:
                - name: isolated
                  cluster:
                    server: %s
                    certificate-authority: ca.crt
                users:
                - name: tester
                  user:
                    client-certificate: admin.crt
                    client-key: admin.key
                contexts:
                - name: envtest-emall-manifest-validation
                  context: {cluster: isolated, user: tester}
                current-context: envtest-emall-manifest-validation
                """.formatted(apiUrl));
        Process etcd = start("etcd", "--name=isolated", "--data-dir=data", "--listen-client-urls=" + etcdUrl,
                "--advertise-client-urls=" + etcdUrl, "--listen-peer-urls=" + peerUrl,
                "--initial-advertise-peer-urls=" + peerUrl, "--initial-cluster=isolated=" + peerUrl,
                "--cert-file=server.crt", "--key-file=server.key", "--trusted-ca-file=ca.crt",
                "--client-cert-auth=true", "--peer-cert-file=server.crt", "--peer-key-file=server.key",
                "--peer-trusted-ca-file=ca.crt", "--peer-client-cert-auth=true");
        try {
            Process api = start("kube-apiserver", "--bind-address=127.0.0.1", "--advertise-address=127.0.0.1",
                    "--secure-port=" + ports[2], "--etcd-servers=" + etcdUrl, "--etcd-cafile=ca.crt",
                    "--etcd-certfile=admin.crt", "--etcd-keyfile=admin.key", "--client-ca-file=ca.crt",
                    "--tls-cert-file=server.crt", "--tls-private-key-file=server.key", "--authorization-mode=RBAC",
                    "--anonymous-auth=false", "--service-account-issuer=https://isolated.invalid",
                    "--service-account-signing-key-file=signing.key", "--service-account-key-file=signing.pub",
                    "--service-cluster-ip-range=10.241.0.0/24", "--cert-dir=generated");
            try {
                awaitReady(config, api, etcd);
                var env = Map.of("KUBECTL", binary("kubectl"), "KUBECONFIG", config.toString());
                var result = run(ROOT, env, gitTool("bash"), "ops/helm/validation/check-admission.sh",
                        evidence.toString(), config.toString());
                assertThat(result).contains("CEL rejected the negative control");
                System.out.print(result);
                var uid = run(work, env, binary("kubectl"), "get", "namespace", "kube-system", "-o",
                        "jsonpath={.metadata.uid}").trim();
                var state = definitionVersions(env);
                String targetRun = run(ROOT, env, gitTool("bash"), "ops/helm/validation/check-admission.sh",
                        evidence.toString(), config.toString(), "--target", "envtest-emall-manifest-validation", uid);
                assertThat(targetRun).contains("admission-target.").doesNotContain("serverside-applied");
                assertThat(definitionVersions(env)).isEqualTo(state);
                assertThat(run(work, env, binary("kubectl"), "get",
                        "rollouts.argoproj.io,externalsecrets.external-secrets.io", "-A", "-o", "name")).isBlank();
                var gate = run(ROOT, env, gitTool("bash"), "ops/helm/validation/check-migration-gate.sh",
                        evidence.toString(), config.toString());
                assertThat(gate).contains("failed payment job isolated; scoped retry succeeded",
                        "scoped migration gate passed");
                System.out.print(gate);
            } finally {
                stop(api);
            }
        } finally {
            stop(etcd);
        }
    }

    private String definitionVersions(Map<String, String> env) throws Exception {
        return run(work, env, binary("kubectl"), "get", "crd", "-o",
                "jsonpath={range .items[*]}{.metadata.uid}:{.metadata.resourceVersion}{'\\n'}{end}");
    }

    private void certificates() throws Exception {
        openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", "ca.key", "-out", "ca.crt", "-days", "1",
                "-subj", "/CN=isolated-test-ca", "-addext", "basicConstraints=critical,CA:TRUE");
        for (String name : List.of("server", "admin")) {
            boolean server = name.equals("server");
            openssl("req", "-new", "-newkey", "rsa:2048", "-nodes", "-keyout", name + ".key", "-out", name + ".csr",
                    "-subj", server ? "/CN=localhost" : "/CN=test-admin/O=system:masters");
            Files.writeString(work.resolve("leaf.ext"),
                    server
                            ? "subjectAltName=IP:127.0.0.1,DNS:localhost\nextendedKeyUsage=serverAuth,clientAuth\n"
                            : "extendedKeyUsage=clientAuth\n");
            openssl("x509", "-req", "-in", name + ".csr", "-CA", "ca.crt", "-CAkey", "ca.key", "-CAcreateserial",
                    "-out", name + ".crt", "-days", "1", "-extfile", "leaf.ext");
        }
        openssl("genrsa", "-out", "signing.key", "2048");
        openssl("rsa", "-in", "signing.key", "-pubout", "-out", "signing.pub");
    }

    private void awaitReady(Path config, Process api, Process etcd) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (api.isAlive() && etcd.isAlive() && System.nanoTime() < deadline) {
            try {
                String ready = run(work, Map.of(), binary("kubectl"), "--kubeconfig", config.toString(),
                        "--request-timeout=2s", "get", "--raw=/readyz");
                if (ready.trim().equals("ok")) {
                    return;
                }
            } catch (IOException ignored) {
                // Startup probes may fail before storage and admission are ready.
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Isolated API did not start:\n" + Files.readString(work.resolve("kube-apiserver.log"))
                + Files.readString(work.resolve("etcd.log")));
    }

    private void openssl(String... args) throws Exception {
        run(work, Map.of(), gitTool("openssl"), args);
    }

    private static String gitTool(String name) {
        if (!WINDOWS) {
            return name;
        }
        return Path.of(System.getenv("ProgramFiles"), "Git", name.equals("bash") ? "bin" : "usr/bin", name + ".exe")
                .toString();
    }

    private String binary(String name) {
        return assets.resolve(name + (WINDOWS ? ".exe" : "")).toString();
    }

    private static String loopback(int port) {
        return "https://127.0.0.1:" + port;
    }

    private static int[] ports() throws IOException {
        var loopback = InetAddress.getByName("127.0.0.1");
        try (var client = new ServerSocket(0, 1, loopback);
                var peer = new ServerSocket(0, 1, loopback);
                var api = new ServerSocket(0, 1, loopback)) {
            return new int[]{client.getLocalPort(), peer.getLocalPort(), api.getLocalPort()};
        }
    }

    private Process start(String tool, String... args) throws IOException {
        return command(binary(tool), args).directory(work.toFile()).redirectErrorStream(true)
                .redirectOutput(work.resolve(tool + ".log").toFile()).start();
    }

    private String run(Path dir, Map<String, String> env, String executable, String... args) throws Exception {
        var log = Files.createTempFile(work, "cmd-", ".log");
        var builder = command(executable, args).directory(dir.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile());
        builder.environment().putAll(env);
        var process = builder.start();
        try {
            if (!process.waitFor(180, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException(executable + " failed: " + Files.readString(log));
            }
            return Files.readString(log);
        } finally {
            stop(process);
        }
    }

    private static ProcessBuilder command(String executable, String... args) {
        var command = new ArrayList<>(List.of(executable));
        command.addAll(List.of(args));
        return new ProcessBuilder(command);
    }

    private static void stop(Process process) throws InterruptedException {
        if (process.isAlive()) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test process failed to stop");
            }
        }
    }
}
