package com.emall.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManifestAdmissionGuardTest {
    @TempDir
    Path dir;

    @Test
    void changedArtifactIsRejectedBeforeKubectlIsInvoked() throws Exception {
        fixture();
        Files.writeString(dir.resolve("manifest.yml"), "different release");
        assertThat(reject("envtest-emall-manifest-validation", "https://127.0.0.1:8443"))
                .contains("manifest.yml: FAILED");
        assertThat(dir.resolve("calls")).doesNotExist();
    }

    @Test
    void aProductionContextOrNonLoopbackEndpointCannotInstallDefinitions() throws Exception {
        fixture();
        assertThat(reject("production", "https://127.0.0.1:8443")).contains("Refusing a non-test context");
        assertThat(reject("kind-emall-manifest-validation", "https://cluster.example:443")).contains("Not a loopback");
        assertThat(Files.readString(dir.resolve("calls"))).doesNotContain("apply", "create namespace");
    }

    @Test
    void explicitTargetRequiresItsExpectedClusterIdentity() throws Exception {
        fixture();
        assertThat(reject("staging", "https://staging.example", "--target", "staging",
                "b05e0de2-91ee-4950-bb3e-2091402ad907")).contains("Wrong target cluster UID");
        assertThat(Files.readString(dir.resolve("calls"))).contains("get namespace kube-system").doesNotContain("apply",
                "create namespace");
    }

    @Test
    void migrationFixtureRequiresThePreviouslyAdmittedDisposableCluster() throws Exception {
        fixture();
        Files.writeString(dir.resolve("manifest-index.tsv"), "emall\tmanifest.yml\t1\n");
        assertThat(rejectScript("check-migration-gate.sh", "prod", "https://127.0.0.1:8443"))
                .contains("Refusing a non-test context");
        assertThat(rejectScript("check-migration-gate.sh", "kind-emall-manifest-validation", "https://other:6443"))
                .contains("Not a loopback");
        assertThat(rejectScript("check-migration-gate.sh", "kind-emall-manifest-validation", "https://127.0.0.1:8443"))
                .contains("Missing isolated admission receipt");
        assertThat(Files.readString(dir.resolve("calls"))).doesNotContain("create -f", "patch ");
    }

    private void fixture() throws Exception {
        byte[] bytes = "test artifact".getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("manifest.yml"), bytes);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        Files.writeString(dir.resolve("validated.sha256"), hash + "  manifest.yml\n");
        Files.writeString(dir.resolve("config"), "test-only");
        Path kubectl = dir.resolve("stub-kubectl");
        Files.writeString(kubectl, """
                #!/usr/bin/env bash
                echo "$*" >> calls
                case "$*" in
                    *"config current-context"*) echo "$TEST_CONTEXT" ;;
                    *insecure-skip-tls-verify*) echo false ;;
                    *"config view"*) echo "$TEST_SERVER" ;;
                    *"get namespace kube-system"*) echo '04c80859-1304-4a93-ac82-7a93ed560be0' ;;
                    *) echo "unexpected call" >&2; exit 2 ;;
                esac
                """);
        assertThat(kubectl.toFile().setExecutable(true)).isTrue();
    }

    private String reject(String context, String endpoint, String... mode) throws Exception {
        return rejectScript("check-admission.sh", context, endpoint, mode);
    }

    private String rejectScript(String filename, String context, String endpoint, String... mode) throws Exception {
        String bash = System.getProperty("os.name").startsWith("Windows")
                ? Path.of(System.getenv("ProgramFiles"), "Git", "bin", "bash.exe").toString()
                : "bash";
        String script = Path.of("../ops/helm/validation", filename).toAbsolutePath().normalize().toString();
        var args = new java.util.ArrayList<>(java.util.List.of(bash, script, ".", "config"));
        args.addAll(java.util.List.of(mode));
        var builder = new ProcessBuilder(args).directory(dir.toFile());
        builder.environment().put("KUBECTL", "./stub-kubectl");
        builder.environment().put("TEST_CONTEXT", context);
        builder.environment().put("TEST_SERVER", endpoint);
        var process = builder.redirectErrorStream(true).redirectOutput(dir.resolve("output").toFile()).start();
        try {
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isNotZero();
            return Files.readString(dir.resolve("output"));
        } finally {
            process.destroyForcibly();
        }
    }
}
