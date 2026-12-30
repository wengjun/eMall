package com.emall.chaos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.FileSystemResource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

class KubernetesRuntimeManifestIT {
    private static final Path REPOSITORY_ROOT = Path.of("..").normalize();
    private static final Path MANIFEST_DIR = REPOSITORY_ROOT.resolve("ops/k8s");
    private static final Path CHART_DIR = REPOSITORY_ROOT.resolve("ops/helm/emall");
    private static final List<String> ONLINE_SERVICES =
            List.of("gateway", "routing", "product", "inventory", "order", "payment");
    private static final List<String> MIGRATION_RUNNER_SERVICES =
            ONLINE_SERVICES.stream().filter(service -> !service.equals("gateway")).sorted().toList();

    @Test
    void shouldUseHelmAsTheOnlyOnlineRuntimeSource() throws IOException {
        Map<String, Object> values = yamlMap(Files.readString(CHART_DIR.resolve("values.yaml")));
        List<Map<String, Object>> services = mapList(values.get("services"));
        List<String> names = services.stream().map(service -> String.valueOf(service.get("name"))).toList();
        Set<Integer> ports =
                services.stream().map(service -> ((Number) service.get("port")).intValue()).collect(Collectors.toSet());

        assertThat(names).containsExactlyElementsOf(ONLINE_SERVICES);
        assertThat(new HashSet<>(names)).hasSize(ONLINE_SERVICES.size());
        assertThat(ports).hasSize(ONLINE_SERVICES.size());
        for (String service : ONLINE_SERVICES) {
            assertThat(REPOSITORY_ROOT.resolve(service).resolve("pom.xml")).as("module %s", service).isRegularFile();
            assertThat(MANIFEST_DIR.resolve(service + ".yml")).as("duplicate raw manifest for %s", service)
                    .doesNotExist();
        }
        assertThat(MANIFEST_DIR.resolve("config.yml")).doesNotExist();
        assertThat(MANIFEST_DIR.resolve("service-accounts.yml")).doesNotExist();
        assertThat(MANIFEST_DIR.resolve("network-policy.yml")).doesNotExist();
        assertThat(MANIFEST_DIR.resolve("gateway-api.yml")).doesNotExist();
        assertDirectoryIsAbsentOrEmpty(MANIFEST_DIR.resolve("rollouts"));
        assertDirectoryIsAbsentOrEmpty(MANIFEST_DIR.resolve("service-mesh"));
    }

    @Test
    void shouldKeepProductionPoliciesInTheAuthoritativeChart() throws IOException {
        String chart = Files.readString(CHART_DIR.resolve("Chart.yaml"));
        String schema = Files.readString(CHART_DIR.resolve("values.schema.json"));
        String rollout = Files.readString(CHART_DIR.resolve("templates/rollout.yaml"));
        String hpa = Files.readString(CHART_DIR.resolve("templates/hpa.yaml"));
        String pdb = Files.readString(CHART_DIR.resolve("templates/poddisruptionbudget.yaml"));
        String network = Files.readString(CHART_DIR.resolve("templates/network-policy.yaml"));

        assertThat(chart).contains("emall.io/deployment-source: authoritative").contains("kubeVersion:");
        assertThat(schema).contains("\"minItems\": " + ONLINE_SERVICES.size())
                .contains("\"maxItems\": " + ONLINE_SERVICES.size()).contains("\"not\": {\"enum\": [\"latest\"]}");
        assertThat(rollout).contains("kind: Rollout").contains("topologySpreadConstraints:")
                .contains("podAntiAffinity:").contains("runAsNonRoot: true").contains("readOnlyRootFilesystem: true")
                .contains("allowPrivilegeEscalation: false").contains("startupProbe:").contains("readinessProbe:")
                .contains("livenessProbe:").contains("terminationGracePeriodSeconds:").contains("preStop:")
                .contains("resources:").doesNotContain("kind: Deployment");
        assertThat(hpa).contains("kind: HorizontalPodAutoscaler").contains("behavior:").contains("name: memory")
                .contains("kind: Rollout");
        assertThat(pdb).contains("kind: PodDisruptionBudget").contains("unhealthyPodEvictionPolicy: AlwaysAllow");
        assertThat(network).contains("emall-default-deny-ingress").contains("allow-order-to-rpc-providers")
                .doesNotContain("allow-argo-rollouts-to-release").contains("allow-prometheus-scraping");
    }

    @Test
    void shouldParseEveryRemainingRawManifestAsVersionedResources() throws IOException {
        Yaml yaml = yaml();
        List<Path> manifests;
        try (var paths = Files.walk(MANIFEST_DIR)) {
            manifests = paths.filter(Files::isRegularFile).filter(path -> path.toString().endsWith(".yml")).sorted()
                    .toList();
        }

        for (Path manifest : manifests) {
            List<Object> documents = new ArrayList<>();
            yaml.loadAll(Files.readString(manifest)).forEach(documents::add);
            assertThat(documents).as("YAML documents in %s", manifest).isNotEmpty();
            for (Object document : documents) {
                assertThat(document).as("resource in %s", manifest).isInstanceOf(Map.class);
                Map<?, ?> resource = (Map<?, ?>) document;
                assertThat(resource.containsKey("apiVersion")).as("apiVersion in %s", manifest).isTrue();
                assertThat(resource.containsKey("kind")).as("kind in %s", manifest).isTrue();
            }
        }
    }

    @Test
    void shouldExposePublicTrafficThroughChartManagedGatewayApi() throws IOException {
        String gateway = Files.readString(CHART_DIR.resolve("templates/gateway-api.yaml"));

        assertThat(gateway).contains("apiVersion: gateway.networking.k8s.io/v1").contains("kind: Gateway")
                .contains("gatewayClassName:").contains("protocol: HTTPS").contains("mode: Terminate")
                .contains("kind: HTTPRoute").contains("RequestRedirect").contains("scheme: https")
                .contains("statusCode: 301").contains("ResponseHeaderModifier").contains("Strict-Transport-Security")
                .contains("backendRefs:").contains("name: gateway").contains("emall.servicePort")
                .doesNotContain("kind: Ingress").doesNotContain("nginx.ingress.kubernetes.io");
    }

    @Test
    void shouldIsolateEveryServiceMigrationArtifactJobAndCredential() throws IOException {
        String job = Files.readString(CHART_DIR.resolve("templates/migration-job.yaml"));
        String secret = Files.readString(CHART_DIR.resolve("templates/migration-external-secret.yaml"));
        String gate = Files.readString(CHART_DIR.resolve("templates/migration-gate-rbac.yaml"));
        String rollout = Files.readString(CHART_DIR.resolve("templates/rollout.yaml"));
        String runnerPom = Files.readString(REPOSITORY_ROOT.resolve("migration-runner/pom.xml"));
        String migrationDockerfile = Files.readString(REPOSITORY_ROOT.resolve("Dockerfile.migration"));
        String runtimeSecret = Files.readString(MANIFEST_DIR.resolve("external-secrets/runtime-secret.yml"));
        String localGrants = Files.readString(REPOSITORY_ROOT.resolve("ops/mysql/init/01-create-databases.sql"));
        String physicalTableTemplate =
                Files.readString(REPOSITORY_ROOT.resolve("ops/mysql/sharding/physical-table-template.sql"));

        assertThat(MANIFEST_DIR.resolve("migration-runner.yml")).doesNotExist();
        assertThat(runnerPom).doesNotContain("maven.multiModuleProjectDirectory")
                .doesNotContain("targetPath>migrations");
        assertThat(migrationDockerfile).contains("ARG MODULE")
                .contains("COPY ${MODULE}/src/main/resources/db/migration/ /app/migrations/");
        assertThat(job).contains("kind: Job").contains("backoffLimit:").contains("activeDeadlineSeconds:")
                .contains("restartPolicy: Never").contains("{{ .name }}-migration").contains("{{ .name }}-migration:")
                .contains("EMALL_MIGRATION_SERVICE").contains("EMALL_MIGRATION_CANARY_SHARD_COUNT")
                .contains("EMALL_MIGRATION_BATCH_SIZE").contains("EMALL_MIGRATION_BATCH_TIMEOUT")
                .contains("EMALL_MIGRATION_PHASE").doesNotContain("emall-runtime-secret");
        assertThat(secret).contains("kind: ExternalSecret").contains("remoteKeyPrefix").contains("/{{ .name }}")
                .contains("EMALL_MIGRATION_DB_USERNAME").contains("EMALL_MIGRATION_DB_PASSWORD");
        assertThat(runtimeSecret).doesNotContain("EMALL_MIGRATION_DB_USERNAME")
                .doesNotContain("EMALL_MIGRATION_DB_PASSWORD").doesNotContain("key: emall/migration");
        assertThat(gate).contains("resourceNames:").contains("{{ .name }}-migration-gate").contains("- get")
                .contains("- watch").contains("- list");
        assertThat(rollout).contains("wait-for-schema-migration").contains("kubectl")
                .contains("job/{{ include \"emall.migrationJobName\"").contains("serviceAccountToken:");
        for (String service : MIGRATION_RUNNER_SERVICES) {
            assertThat(REPOSITORY_ROOT.resolve(service).resolve("src/main/resources/db/migration"))
                    .as("migration directory for %s", service).isDirectory();
            String principal = service.replace('-', '_') + "_migration";
            String database = "emall_" + service.replace('-', '_');
            assertThat(localGrants).contains("CREATE USER IF NOT EXISTS '" + principal + "'@'%'")
                    .contains(" ON `" + database.replace("_", "\\_") + "`.* TO '" + principal + "'@'%'")
                    .doesNotContain("GRANT ALL PRIVILEGES");
        }
        assertThat(physicalTableTemplate).contains("CREATE TABLE {table}_{index} LIKE {source_table}")
                .contains("CHECK (shard_id = {shard_id})").contains("CHECK (cell_id = '{cell_id}')");
    }

    @Test
    void tradingWorkloadsDoNotReceiveControlPlanePermissions() throws IOException {
        String values = Files.readString(CHART_DIR.resolve("values.yaml"));
        assertThat(values).doesNotContain("kubernetesApiAccess: true", "rbacRules:");
    }

    @Test
    void shouldGateChartRenderingSchemaAndServerDryRunInCi() throws IOException {
        String workflow = Files.readString(REPOSITORY_ROOT.resolve(".github/workflows/ci.yml"));

        var jobs = (Map<?, ?>) yamlMap(workflow).get("jobs");
        var job = (Map<?, ?>) jobs.get("deployment-manifests");
        var steps = mapList(job.get("steps"));
        var commands = steps.stream().filter(step -> step.containsKey("run"))
                .collect(Collectors.toMap(step -> step.get("name").toString(), step -> step.get("run").toString()));
        assertThat(commands.get("Lint and render production charts")).contains("cmp target/emall-rendered.yml");
        assertThat(commands.get("Validate rendered Kubernetes schemas")).contains(
                "check-manifests.sh target/release-validation", "emall target/emall-rendered.yml",
                "emall target/emall-new-cluster.yml", "emall ops/k8s/external-secrets/runtime-secret.yml",
                "emall-loadtest target/loadtest-worker-rendered.yml",
                "emall-loadtest target/loadtest-coordinator-rendered.yml");
        assertThat(commands.get("Run Kubernetes server-side dry run"))
                .contains("check-admission.sh target/release-validation target/kind-validation.config")
                .doesNotContain("helm template", "--set");
        assertThat(commands.get("Exercise the migration gate with a real init container"))
                .contains("check-migration-gate.sh", "target/release-validation target/kind-validation.config");
    }

    @Test
    void shouldRenderOneCompleteAndUniqueProductionManifestWithHelm() throws Exception {
        var result = render();
        assertThat(result.exitCode()).as(result.output()).isZero();
        String rendered = result.output();
        assertThat(rendered).doesNotContain(":latest").doesNotContain("kind: Deployment");

        Map<String, Integer> kindCounts = new LinkedHashMap<>();
        Set<String> resourceKeys = new HashSet<>();
        Set<String> rolloutNames = new HashSet<>();
        Set<String> migrationJobNames = new HashSet<>();
        Set<String> customTypes = new HashSet<>();
        for (Object value : yaml().loadAll(rendered)) {
            if (!(value instanceof Map<?, ?> resource)) {
                continue;
            }
            String apiVersion = String.valueOf(resource.get("apiVersion"));
            String kind = String.valueOf(resource.get("kind"));
            String[] api = apiVersion.split("/");
            if (api.length == 2 && !Set
                    .of("apps", "autoscaling", "batch", "networking.k8s.io", "policy", "rbac.authorization.k8s.io")
                    .contains(api[0])) {
                customTypes.add(kind.toLowerCase(java.util.Locale.ROOT) + "-" + api[0] + "-" + api[1]);
            }
            Map<?, ?> metadata = (Map<?, ?>) resource.get("metadata");
            String name = String.valueOf(metadata.get("name"));
            kindCounts.merge(kind, 1, Integer::sum);
            assertThat(resourceKeys.add(apiVersion + '/' + kind + '/' + name))
                    .as("duplicate rendered resource %s/%s/%s", apiVersion, kind, name).isTrue();
            if (kind.equals("Rollout")) {
                rolloutNames.add(name);
                var manifest = resource.toString();
                if (name.equals("routing")) {
                    for (String key : List.of("url", "username", "password")) {
                        assertThat(manifest)
                                .contains("name=EMALL_ROUTING_WITNESS_" + key.toUpperCase(java.util.Locale.ROOT)
                                        + ", valueFrom={secretKeyRef={name=emall-routing-witness, key=" + key);
                    }
                } else {
                    assertThat(manifest).doesNotContain("emall-routing-witness", "EMALL_ROUTING_WITNESS_");
                }
            }
            if (kind.equals("Job") && name.contains("-migration-")) {
                migrationJobNames.add(name);
            }
        }

        assertThat(rolloutNames).containsExactlyInAnyOrderElementsOf(ONLINE_SERVICES);
        var pins = Files.readAllLines(REPOSITORY_ROOT.resolve("ops/helm/validation/crds.lock")).stream()
                .map(line -> line.split(" ")).toList();
        pins.forEach(pin -> {
            assertThat(pin).hasSize(3);
            assertThat(pin[0]).matches("[0-9a-f]{64}");
            assertThat(pin[2]).startsWith("https://raw.githubusercontent.com/");
        });
        assertThat(pins.stream().map(pin -> pin[1]).toList()).containsExactlyInAnyOrderElementsOf(customTypes);
        assertThat(yamlMap(Files.readString(MANIFEST_DIR.resolve("external-secrets/runtime-secret.yml"))))
                .containsEntry("apiVersion", "external-secrets.io/v1");
        assertThat(migrationJobNames).hasSize(MIGRATION_RUNNER_SERVICES.size());
        for (String service : MIGRATION_RUNNER_SERVICES) {
            assertThat(migrationJobNames).filteredOn(name -> name.startsWith(service + "-migration-")).singleElement()
                    .asString().matches(service + "-migration-[0-9a-f]{24}");
        }
        assertThat(kindCounts).containsEntry("Rollout", ONLINE_SERVICES.size())
                .containsEntry("Service", ONLINE_SERVICES.size())
                .containsEntry("HorizontalPodAutoscaler", ONLINE_SERVICES.size())
                .containsEntry("PodDisruptionBudget", ONLINE_SERVICES.size())
                .containsEntry("ServiceAccount", ONLINE_SERVICES.size() + MIGRATION_RUNNER_SERVICES.size())
                .containsEntry("Job", MIGRATION_RUNNER_SERVICES.size())
                .containsEntry("ExternalSecret", MIGRATION_RUNNER_SERVICES.size())
                .containsEntry("Role", MIGRATION_RUNNER_SERVICES.size())
                .containsEntry("RoleBinding", MIGRATION_RUNNER_SERVICES.size()).containsEntry("Gateway", 1)
                .containsEntry("HTTPRoute", 2).containsEntry("AnalysisTemplate", 2);
    }

    private record Render(int exitCode, String output) {
    }

    @Test
    void rejectsSharedWitnessCredentials() throws Exception {
        var exposed = render("--set-string", "global.env.EMALL_ROUTING_WITNESS_URL=placeholder");
        assertThat(exposed.exitCode()).isNotZero();
        assertThat(exposed.output()).contains("must not be placed in the shared environment");
        var shared = render("--set", "database.witnessSecretName=emall-runtime-secret");
        assertThat(shared.exitCode()).isNotZero();
        assertThat(shared.output()).contains("must not be the shared runtime secret");
    }

    @Test
    void migrationGateUsesRuntimeTopologyAndRejectsIncompleteShardCoverage() throws Exception {
        var partial = render("--set-string", "migration.shardedShards=0");
        assertThat(partial.exitCode()).isNotZero();
        assertThat(partial.output()).contains("requires all 8 physical shards");
        var duplicate = render("--set-string", "migration.shardedShards=0\\,1\\,2\\,3\\,4\\,5\\,6\\,6");
        assertThat(duplicate.exitCode()).isNotZero();
        assertThat(duplicate.output()).contains("invalid or duplicate shard");
        var full = render("--set-string", "global.env.EMALL_OUTBOX_TABLE_SHARD_COUNT=32");
        assertThat(full.exitCode()).as(full.output()).isZero();
        var counts = new LinkedHashMap<String, String>();
        for (Object value : yaml().loadAll(full.output())) {
            if (value instanceof Map<?, ?> job && "Job".equals(job.get("kind"))) {
                var labels = (Map<?, ?>) ((Map<?, ?>) job.get("metadata")).get("labels");
                counts.put(labels.get("app.kubernetes.io/component").toString(), job.toString());
            }
        }
        assertThat(counts.get("order-migration")).contains("EMALL_MIGRATION_DATABASE_SHARD_COUNT, value=8",
                "EMALL_OUTBOX_TABLE_SHARD_COUNT, value=32");
        assertThat(counts.get("routing-migration")).contains("EMALL_MIGRATION_DATABASE_SHARD_COUNT, value=1");
    }

    @Test
    void onlyTheInitContainerCanObserveTheExactMigrationSpec() throws Exception {
        var original = checkedGateNames("--set-string", "migration.imageTag=v1.2");
        assertThat(checkedGateNames("--set-string", "migration.imageTag=v1.2")).isEqualTo(original);
        var formerlyAliased = checkedGateNames("--set-string", "migration.imageTag=v1-2");
        var topology = checkedGateNames("--set-string", "migration.imageTag=v1.2", "--set-string",
                "global.env.EMALL_OUTBOX_TABLE_SHARD_COUNT=32");
        for (String service : MIGRATION_RUNNER_SERVICES) {
            assertThat(formerlyAliased.get(service)).isNotEqualTo(original.get(service));
            assertThat(topology.get(service)).isNotEqualTo(original.get(service));
        }
        assertThat(render("--set-string", "migration.waiterImage=registry.example/kubectl:tag").exitCode()).isNotZero();
    }

    @Test
    void onlyTheRetriedServiceGetsANewJobAndStartupGate() throws Exception {
        var original = checkedGateNames();
        var retry = checkedGateNames("--set", "migration.overrides.order.retryGeneration=1");
        var version = checkedGateNames("--set-string", "migration.overrides.order.imageTag=order-v2");
        assertThat(retry.get("order")).isNotEqualTo(original.get("order"));
        assertThat(version.get("order")).isNotIn(retry.get("order"), original.get("order"));
        assertThat(retry).isEqualTo(checkedGateNames("--set", "migration.overrides.order.retryGeneration=1"));
        for (String svc : MIGRATION_RUNNER_SERVICES) {
            if (!svc.equals("order")) {
                assertThat(retry.get(svc)).isEqualTo(original.get(svc));
                assertThat(version.get(svc)).isEqualTo(original.get(svc));
            }
        }
    }

    @Test
    void onlyAnApprovedServiceCanRunAContract() throws Exception {
        var original = checkedGateNames();
        String key = "migration.overrides.payment.contract.";
        String approval = key + "allowDestructiveChanges=true," + key + "minimumCompatibleVersion=v1," + key
                + "approvalReference=IT-42";
        var names = checkedGateNames("--set", approval);
        var objects = releaseObjects("--set", approval);
        for (String service : MIGRATION_RUNNER_SERVICES) {
            boolean approved = service.equals("payment");
            assertThat(names.get(service).equals(original.get(service))).as(service).isEqualTo(!approved);
            var job = objects.get("Job/" + names.get(service));
            var annotations = (Map<?, ?>) ((Map<?, ?>) job.get("metadata")).get("annotations");
            assertThat(annotations.get("emall.io/schema-phase")).isEqualTo(approved ? "contract" : "expand");
            var runner = mapList(podSpec((Map<?, ?>) job.get("spec")).get("containers")).get(0);
            assertThat(mapList(runner.get("env"))).contains(
                    Map.of("name", "EMALL_MIGRATION_PHASE", "value", approved ? "CONTRACT" : "EXPAND"),
                    Map.of("name", "EMALL_MIGRATION_ALLOW_DESTRUCTIVE_CHANGES", "value", Boolean.toString(approved)),
                    Map.of("name", "EMALL_MIGRATION_MINIMUM_COMPATIBLE_VERSION", "value", approved ? "v1" : ""),
                    Map.of("name", "EMALL_MIGRATION_APPROVAL_REFERENCE", "value", approved ? "IT-42" : ""));
        }
        for (String invalid : List.of("migration.phase=CONTRACT", "migration.allowDestructiveChanges=true",
                "migration.approvalReference=IT-42", key + "allowDestructiveChanges=true",
                approval.replace("IT-42", "   "), approval.replace("=true", "=false"))) {
            assertThat(render("--set", invalid).exitCode()).as(invalid).isNotZero();
        }
    }

    @Test
    void rejectsIncompleteReleasesAndMigrationOverridesThatBypassTheGate() throws Exception {
        for (String value : List.of("migration.enabled=false", "progressiveDelivery.enabled=false",
                "migration.createPhysicalTables=false", "migration.canaryShardCount=9",
                "migration.overrides.gateway.retryGeneration=1", "migration.overrides.order.retryGeneration=-1",
                "migration.overrides.order.imageTag=latest", "global.existingSecret=order-migration",
                "database.witnessSecretName=payment-migration", "global.env.SPRING_FLYWAY_ENABLED=true",
                "global.env.EMALL_MIGRATION_DRY_RUN=true", "global.env.EMALL_ORDER_DB_URL=other")) {
            var result = render("--set", value);
            assertThat(result.exitCode()).as(value).isNotZero();
        }
    }

    @Test
    void changingPortsUpdatesTheEntireRequestPath(@TempDir Path work) throws Exception {
        var services = mapList(yamlMap(Files.readString(CHART_DIR.resolve("values.yaml"))).get("services"));
        var overlay = work.resolve("ports.yaml");
        var gateway = services.stream().filter(s -> "gateway".equals(s.get("name"))).findFirst().orElseThrow();
        var routing = services.stream().filter(s -> "routing".equals(s.get("name"))).findFirst().orElseThrow();
        gateway.put("port", 9091);
        routing.put("port", 9117);
        Files.writeString(overlay, yaml().dump(Map.of("services", services)));
        var objects = releaseObjects("-f", overlay.toString(), "--set", "serviceMesh.enabled=true");
        for (String key : List.of("HTTPRoute/emall-api", "Service/gateway",
                "NetworkPolicy/allow-public-ingress-to-gateway", "PeerAuthentication/gateway-public-ingress",
                "AuthorizationPolicy/allow-public-ingress-to-gateway")) {
            assertThat(objects.get(key).get("spec").toString()).as(key).contains("9091").doesNotContain("8080");
        }
        var config = (Map<?, ?>) objects.get("ConfigMap/emall-runtime-config").get("data");
        assertThat(config.get("EMALL_GATEWAY_URL")).isEqualTo("http://gateway:9091");
        assertThat(config.get("EMALL_SHARDING_ROUTE_DIRECTORY_ENDPOINT")).isEqualTo("http://routing:9117");
        for (var service : services) {
            var spec = (Map<?, ?>) objects.get("Rollout/" + service.get("name")).get("spec");
            var app = mapList(podSpec(spec).get("containers")).get(0);
            assertThat(mapList(app.get("env")))
                    .contains(Map.of("name", "SERVER_PORT", "value", service.get("port").toString()));
            assertThat(mapList(app.get("ports")).get(0).get("containerPort")).isEqualTo(service.get("port"));
        }
        routing.put("database", false);
        Files.writeString(overlay, yaml().dump(Map.of("services", services)));
        assertThat(render("-f", overlay.toString()).output()).contains("database ownership");
        routing.remove("database");
        routing.put("name", "gateway");
        Files.writeString(overlay, yaml().dump(Map.of("services", services)));
        assertThat(render("-f", overlay.toString()).output()).contains("duplicate online service");
    }

    @Test
    void migrationDeadlineIncludesStartupTheLastPartialBatchAndOnlyInterBatchPauses() throws Exception {
        var shortJob = render("--set", "migration.activeDeadlineSeconds=3989");
        assertThat(shortJob.exitCode()).isNotZero();
        assertThat(shortJob.output()).contains("3990 seconds (startup included, batches=4, pauses=3)");
        assertThat(render("--set", "migration.activeDeadlineSeconds=3990,migration.maxParallelism=1").exitCode())
                .isZero();

        // A single canary covering every shard needs no pause, even with a long
        // observation window.
        String oneBatch = "migration.canaryShardCount=8,migration.pauseBetweenBatches=1h,";
        assertThat(render("--set", oneBatch + "migration.activeDeadlineSeconds=1200").exitCode()).isZero();
        assertThat(render("--set", oneBatch + "migration.activeDeadlineSeconds=1199").output())
                .contains("1200 seconds (startup included, batches=1, pauses=0)");

        String fractional =
                "migration.batchTimeout=15s,migration.pauseBetweenBatches=1ms," + "migration.startupBudgetSeconds=70,";
        assertThat(render("--set", fractional + "migration.activeDeadlineSeconds=130").output())
                .contains("131 seconds (startup included, batches=4, pauses=3)");
        assertThat(render("--set", fractional + "migration.activeDeadlineSeconds=131").exitCode()).isZero();
        for (String invalid : List.of("migration.batchTimeout=0s", "migration.pauseBetweenBatches=-1s",
                "migration.batchTimeout=10seconds", "migration.startupBudgetSeconds=0",
                "migration.activeDeadlineSeconds=2147483647")) {
            assertThat(render("--set", invalid).exitCode()).as(invalid).isNotZero();
        }
    }

    @Test
    void jobsReadOnlyTheirOwnCredentialsAndCannotOutliveTheirRolloutBudget() throws Exception {
        var objects = releaseObjects("--set", "migration.canaryShardCount=2,migration.activeDeadlineSeconds=3900");
        for (String svc : MIGRATION_RUNNER_SERVICES) {
            var job = objects.entrySet().stream().filter(e -> e.getKey().startsWith("Job/" + svc + "-migration-"))
                    .findFirst().orElseThrow().getValue();
            var jobSpec = (Map<?, ?>) job.get("spec");
            var runner = mapList(podSpec(jobSpec).get("containers")).get(0);
            assertThat(runner).doesNotContainKey("envFrom");
            var env = mapList(runner.get("env"));
            assertThat(env).contains(
                    Map.of("name", "EMALL_MIGRATION_CANARY_SHARD_COUNT", "value", svc.equals("routing") ? "1" : "2"));
            var credentials = env.stream().filter(e -> e.containsKey("valueFrom")).toList();
            assertThat(credentials).hasSize(2);
            for (String key : List.of("EMALL_MIGRATION_DB_USERNAME", "EMALL_MIGRATION_DB_PASSWORD")) {
                assertThat(credentials).contains(Map.of("name", key, "valueFrom",
                        Map.of("secretKeyRef", Map.of("name", svc + "-migration", "key", key))));
            }
            var rollout = (Map<?, ?>) objects.get("Rollout/" + svc).get("spec");
            assertThat(rollout.get("progressDeadlineSeconds")).isEqualTo(4800);
            assertThat(jobSpec.get("activeDeadlineSeconds")).isEqualTo(3900);
            var wait = mapList(podSpec(rollout).get("initContainers")).get(0);
            assertThat(wait.get("args").toString()).contains("--timeout=3900s");
        }
        var gateway = (Map<?, ?>) objects.get("Rollout/gateway").get("spec");
        assertThat(gateway.get("progressDeadlineSeconds")).isEqualTo(900);
        assertThat(podSpec(gateway).get("initContainers")).isNull();
    }

    private Map<?, ?> podSpec(Map<?, ?> spec) {
        return (Map<?, ?>) ((Map<?, ?>) spec.get("template")).get("spec");
    }

    private Map<String, Map<?, ?>> releaseObjects(String... values) throws Exception {
        var result = render(values);
        assertThat(result.exitCode()).as(result.output()).isZero();
        var objects = new LinkedHashMap<String, Map<?, ?>>();
        for (Object doc : yaml().loadAll(result.output())) {
            if (doc instanceof Map<?, ?> object) {
                objects.put(object.get("kind") + "/" + ((Map<?, ?>) object.get("metadata")).get("name"), object);
            }
        }
        return objects;
    }

    private Map<String, String> checkedGateNames(String... values) throws Exception {
        var objects = releaseObjects(values);
        var names = new LinkedHashMap<String, String>();
        for (String svc : MIGRATION_RUNNER_SERVICES) {
            var rules = mapList(objects.get("Role/" + svc + "-migration-gate").get("rules"));
            assertThat(rules).hasSize(1);
            var rule = rules.get(0);
            var name = ((List<?>) rule.get("resourceNames")).get(0).toString();
            assertThat(rule).isEqualTo(Map.of("apiGroups", List.of("batch"), "resources", List.of("jobs"),
                    "resourceNames", List.of(name), "verbs", List.of("get", "list", "watch")));
            assertThat(objects).containsKey("Job/" + name);
            var rollout = (Map<?, ?>) objects.get("Rollout/" + svc).get("spec");
            var pod = (Map<?, ?>) ((Map<?, ?>) rollout.get("template")).get("spec");
            assertThat(pod.get("serviceAccountName")).isEqualTo(svc);
            assertThat(pod.get("automountServiceAccountToken")).isEqualTo(false);
            var gate = mapList(pod.get("initContainers")).get(0);
            assertThat(gate.get("command")).isEqualTo(List.of("/bin/kubectl"));
            assertThat(gate.get("args")).isEqualTo(List.of("wait", "--namespace=emall", "--cache-dir=/tmp/discovery",
                    "--for=condition=complete", "job/" + name, "--timeout=4200s"));
            assertThat(mapList(gate.get("volumeMounts"))).contains(Map.of("name", "migration-api", "mountPath",
                    "/var/run/secrets/kubernetes.io/serviceaccount", "readOnly", true));
            for (var container : mapList(pod.get("containers"))) {
                assertThat(mapList(container.get("volumeMounts"))).extracting(m -> m.get("name"))
                        .doesNotContain("migration-api", "migration-cache");
            }
            var projection = (Map<?, ?>) mapList(pod.get("volumes")).stream()
                    .filter(v -> "migration-api".equals(v.get("name"))).findFirst().orElseThrow().get("projected");
            assertThat(mapList(projection.get("sources")))
                    .contains(Map.of("serviceAccountToken", Map.of("path", "token", "expirationSeconds", 3600)));
            names.put(svc, name);
        }
        return names;
    }

    private Render render(String... overrides) throws Exception {
        Path helm = helmExecutable();
        if (helm == null) {
            if (Boolean.parseBoolean(System.getenv("EMALL_INTEGRATION_REQUIRE_HELM"))) {
                fail("Helm is required but no executable was found");
            }
            Assumptions.abort("Helm executable is not available");
        }
        var args = new ArrayList<>(
                List.of(helm.toString(), "template", "emall", CHART_DIR.toString(), "--namespace", "emall"));
        args.addAll(List.of(overrides));
        Path output = Files.createTempFile(Path.of("target"), "helm-rendered-", ".yaml");
        try {
            Process process =
                    new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                fail("Helm rendering timed out");
            }
            return new Render(process.exitValue(), Files.readString(output, StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(output);
        }
    }

    @Test
    void budgetIncludesUnshardedPoolsAtPeakReplicasDuringRollout() throws Exception {
        var denied = render("--set", "database.shardConnections.sharedBudget=789");
        assertThat(denied.exitCode()).isNotZero();
        assertThat(denied.output())
                .contains("combined application pools exceed shared database connection budget: 632 > 631");
        assertThat(render("--set", "database.shardConnections.sharedBudget=790").exitCode()).isZero();
        var allowed = render("--set", "database.shardConnections.unshardedPoolSize=8");
        assertThat(allowed.exitCode()).as(allowed.output()).isZero();
        var ceilings = new LinkedHashMap<String, Integer>();
        var pools = new LinkedHashMap<String, Integer>();
        var surge = new LinkedHashMap<String, String>();
        for (Object doc : yaml().loadAll(allowed.output())) {
            if (!(doc instanceof Map<?, ?> resource)) {
                continue;
            }
            String name = (String) ((Map<?, ?>) resource.get("metadata")).get("name");
            if (!"routing".equals(name)) {
                continue;
            }
            Map<?, ?> spec = (Map<?, ?>) resource.get("spec");
            if ("HorizontalPodAutoscaler".equals(resource.get("kind"))) {
                ceilings.put(name, (Integer) spec.get("maxReplicas"));
            } else if ("Rollout".equals(resource.get("kind"))) {
                var canary = (Map<?, ?>) ((Map<?, ?>) spec.get("strategy")).get("canary");
                surge.put(name, canary.get("maxSurge").toString());
                var pod = (Map<?, ?>) ((Map<?, ?>) spec.get("template")).get("spec");
                var env = mapList(mapList(pod.get("containers")).get(0).get("env")).stream()
                        .filter(e -> e.containsKey("value"))
                        .collect(Collectors.toMap(e -> e.get("name").toString(), e -> e.get("value").toString()));
                pools.put(name, Integer.valueOf(env.get("SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE")));
                assertThat(env.get("SPRING_DATASOURCE_HIKARI_MINIMUMIDLE")).isEqualTo("0");
            }
        }
        assertThat(pools).containsExactlyInAnyOrderEntriesOf(Map.of("routing", 8));
        pools.forEach((name, size) -> {
            int max = ceilings.get(name);
            String extra = surge.get(name);
            int added = extra.endsWith("%")
                    ? (max * Integer.parseInt(extra.substring(0, extra.length() - 1)) + 99) / 100
                    : Integer.parseInt(extra);
            assertThat(2 * (max + added) * size).as(name).isLessThanOrEqualTo(128);
        });
    }

    @Test
    void limitsLivePodsAndReservesAFullDrainingGeneration() throws Exception {
        var tooSmall = render("--set", "database.shardConnections.serviceBudget=159");
        assertThat(tooSmall.exitCode()).isNotZero();
        assertThat(tooSmall.output()).contains("shard connection budget cannot fit");
        var denied = render("--set", "gatewayConcurrency.sharedBudget=4095");
        assertThat(denied.exitCode()).isNotZero();
        assertThat(denied.output()).contains("gateway concurrency budget cannot fit");
        var invalid = render("--set", "gatewayConcurrency.perRoute=257");
        assertThat(invalid.exitCode()).isNotZero();
        assertThat(invalid.output()).contains("gateway route limit exceeds pod limit");
        var fixed = render("--set", "progressiveDelivery.maxSurge=2", "--set", "gatewayConcurrency.sharedBudget=4096");
        assertThat(fixed.exitCode()).as(fixed.output()).isZero();
        var limits = new LinkedHashMap<String, Integer>();
        var planned = new LinkedHashMap<String, String>();
        for (Object doc : yaml().loadAll(fixed.output())) {
            if (!(doc instanceof Map<?, ?> resource)) {
                continue;
            }
            String name = ((Map<?, ?>) resource.get("metadata")).get("name").toString();
            if ("HorizontalPodAutoscaler".equals(resource.get("kind"))) {
                var spec = (Map<?, ?>) resource.get("spec");
                limits.put(name, (Integer) spec.get("maxReplicas"));
            } else if ("Rollout".equals(resource.get("kind"))) {
                var template = (Map<?, ?>) ((Map<?, ?>) resource.get("spec")).get("template");
                var pod = (Map<?, ?>) template.get("spec");
                for (var e : mapList(mapList(pod.get("containers")).get(0).get("env"))) {
                    if ("EMALL_SHARDING_DATASOURCE_PLANNEDMAXREPLICAS".equals(e.get("name"))) {
                        planned.put(name, e.get("value").toString());
                    }
                    if ("gateway".equals(name) && e.get("name").toString().startsWith("EMALL_GATEWAY_CONCURRENCY_")) {
                        planned.put(e.get("name").toString(), e.get("value").toString());
                    }
                }
            }
        }
        assertThat(limits).containsEntry("gateway", 6).containsEntry("order", 6);
        assertThat(planned).containsEntry("order", "16").containsEntry("EMALL_GATEWAY_CONCURRENCY_PERPOD", "256")
                .containsEntry("EMALL_GATEWAY_CONCURRENCY_PERROUTE", "128");
    }

    @Test
    void coreWritersRequireBothExternalProviderSecretKeys() throws Exception {
        var rendered = render();
        assertThat(rendered.exitCode()).as(rendered.output()).isZero();
        var bindings = new LinkedHashMap<String, Set<String>>();
        for (Object doc : yaml().loadAll(rendered.output())) {
            if (!(doc instanceof Map<?, ?> resource) || !"Rollout".equals(resource.get("kind"))) {
                continue;
            }
            String service = ((Map<?, ?>) resource.get("metadata")).get("name").toString();
            var template = (Map<?, ?>) ((Map<?, ?>) resource.get("spec")).get("template");
            var pod = (Map<?, ?>) template.get("spec");
            for (var env : mapList(mapList(pod.get("containers")).get(0).get("env"))) {
                String key = env.get("name").toString();
                if (Set.of("EMALL_IDENTITY_URL", "EMALL_RISK_URL").contains(key)) {
                    assertThat(env.get("valueFrom"))
                            .isEqualTo(Map.of("secretKeyRef", Map.of("name", "emall-runtime-secret", "key", key)));
                    bindings.computeIfAbsent(service, ignored -> new HashSet<>()).add(key);
                }
            }
        }
        var required = Set.of("EMALL_IDENTITY_URL", "EMALL_RISK_URL");
        assertThat(bindings).isEqualTo(Map.of("order", required, "payment", required));
        var runtime = yamlMap(Files.readString(MANIFEST_DIR.resolve("external-secrets/runtime-secret.yml")));
        var entries = mapList(((Map<?, ?>) runtime.get("spec")).get("data"));
        assertThat(entries.stream().map(entry -> entry.get("secretKey"))).containsAll(required);
    }

    @Test
    void springBindsTheRenderedRuntimePortsMigrationPolicyAndRpcSettings() throws Exception {
        var release = render();
        assertThat(release.exitCode()).as(release.output()).isZero();
        var configs = new LinkedHashMap<String, Map<String, Object>>();
        var pods = new LinkedHashMap<String, Map<?, ?>>();
        for (Object doc : yaml().loadAll(release.output())) {
            if (!(doc instanceof Map<?, ?> resource)) {
                continue;
            }
            String name = ((Map<?, ?>) resource.get("metadata")).get("name").toString();
            if ("ConfigMap".equals(resource.get("kind"))) {
                var data = new LinkedHashMap<String, Object>();
                ((Map<?, ?>) resource.get("data")).forEach((key, value) -> data.put(key.toString(), value));
                configs.put(name, data);
            } else if ("Rollout".equals(resource.get("kind"))) {
                var template = (Map<?, ?>) ((Map<?, ?>) resource.get("spec")).get("template");
                pods.put(name, (Map<?, ?>) template.get("spec"));
            }
        }
        assertThat(pods.keySet()).containsExactlyInAnyOrderElementsOf(ONLINE_SERVICES);
        for (String service : ONLINE_SERVICES) {
            var container = mapList(pods.get(service).get("containers")).get(0);
            var env = new LinkedHashMap<String, Object>();
            for (var ref : mapList(container.get("envFrom"))) {
                if (ref.get("configMapRef") instanceof Map<?, ?> cm) {
                    env.putAll(configs.get(cm.get("name").toString()));
                }
            }
            for (var variable : mapList(container.get("env"))) {
                if (variable.containsKey("value")) {
                    env.put(variable.get("name").toString(), variable.get("value"));
                }
            }
            var spring = new StandardEnvironment();
            var sources = spring.getPropertySources();
            sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
            sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            sources.addFirst(new SystemEnvironmentPropertySource(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env));
            var config = REPOSITORY_ROOT.resolve(service).resolve("src/main/resources/application.yml");
            new YamlPropertySourceLoader().load(service, new FileSystemResource(config)).forEach(sources::addLast);
            var binder = Binder.get(spring);
            assertThat(binder.bind("server.port", Integer.class).get()).as(service)
                    .isEqualTo(mapList(container.get("ports")).get(0).get("containerPort"));
            if (MIGRATION_RUNNER_SERVICES.contains(service)) {
                assertThat(binder.bind("spring.flyway.enabled", Boolean.class).get()).as(service).isFalse();
                if (!"routing".equals(service)) {
                    assertThat(binder.bind("emall.sharding.route-directory.endpoint", String.class).get()).as(service)
                            .isEqualTo(env.get("EMALL_ROUTING_URL"));
                    assertThat(binder.bind("emall.sharding.database-shard-count", Integer.class).get()).as(service)
                            .isEqualTo(8);
                }
            }
            if (Set.of("order", "inventory", "payment").contains(service)) {
                assertThat(spring.getProperty("emall.rpc.protocol")).as(service).isEqualTo("dubbo");
                assertThat(spring.getProperty("dubbo.protocol.port")).as(service).isEqualTo("20880");
                assertThat(spring.getProperty("dubbo.registry.address")).as(service).startsWith("nacos://");
            } else {
                assertThat(spring.getProperty("emall.rpc.protocol", "http")).as(service).isEqualTo("http");
                assertThat(env).as(service).doesNotContainKeys("EMALL_DUBBO_PORT", "EMALL_DUBBO_REGISTRY_ADDRESS");
            }
        }
    }

    private Path helmExecutable() {
        String configured = System.getenv("EMALL_HELM_EXECUTABLE");
        if (configured != null && !configured.isBlank() && Files.isRegularFile(Path.of(configured))) {
            return Path.of(configured);
        }
        Path local = REPOSITORY_ROOT.resolve("target/tools/helm/windows-amd64/helm.exe");
        if (Files.isRegularFile(local)) {
            return local;
        }
        for (String directory : System.getenv().getOrDefault("PATH", "").split(java.io.File.pathSeparator)) {
            Path candidate = Path.of(directory, isWindows() ? "helm.exe" : "helm");
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private void assertDirectoryIsAbsentOrEmpty(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (var files = Files.list(directory)) {
            assertThat(files).as("obsolete raw manifest directory %s", directory).isEmpty();
        }
    }

    private Yaml yaml() {
        return new Yaml(new SafeConstructor(new LoaderOptions()));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> yamlMap(String value) {
        return (Map<String, Object>) yaml().load(value);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> mapList(Object value) {
        return (List<Map<String, Object>>) value;
    }
}
