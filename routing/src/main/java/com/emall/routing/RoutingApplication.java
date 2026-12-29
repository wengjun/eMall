package com.emall.routing;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@MapperScan("com.emall.routing")
@SpringBootApplication
public class RoutingApplication {
    @org.springframework.context.annotation.Bean
    org.apache.ibatis.mapping.DatabaseIdProvider routingDatabaseIdProvider() {
        return new org.apache.ibatis.mapping.VendorDatabaseIdProvider();
    }

    public static void main(String[] args) throws java.io.IOException, java.sql.SQLException {
        boolean requests = args.length > 0 && "request-routes".equals(args[0]);
        boolean fence = args.length > 0 && "shard-fence".equals(args[0]);
        boolean copy = args.length > 0 && "shard-copy".equals(args[0]);
        boolean handoff = args.length > 0 && "shard-handoff".equals(args[0]);
        if (args.length > 0 && (requests || fence || copy || handoff || "repair-placement".equals(args[0])
                || "enroll-witness".equals(args[0]) || "attach-witness-layout".equals(args[0]))) {
            if (handoff && args.length != 6) {
                throw new IllegalArgumentException(
                        "shard-handoff requires activate|replay|freeze|retire namespace shard version migrationId");
            }
            if (copy && args.length != 6) {
                throw new IllegalArgumentException(
                        "shard-copy requires prepare|baseline|replay|discard namespace shard version migrationId");
            }
            if (fence && args.length != 6) {
                throw new IllegalArgumentException(
                        "shard-fence requires install|check|freeze|remove namespace shard version migrationId");
            }
            if (requests && (args.length != 4 || !("check".equals(args[1]) || "apply".equals(args[1])))) {
                throw new IllegalArgumentException("request-routes requires check|apply, file and approved SHA-256");
            }
            boolean repair = "repair-placement".equals(args[0]);
            if (repair && args.length != 6) {
                throw new IllegalArgumentException(
                        "repair-placement requires namespace shard version operator incident");
            }
            if (!requests && !repair && !fence && !copy && !handoff && args.length != 3) {
                throw new IllegalArgumentException("enroll-witness requires inventory file and approved SHA-256");
            }
            try (var context = SpringApplication.run(RoutingApplication.class,
                    "--spring.main.web-application-type=none", "--spring.flyway.enabled=false",
                    "--spring.cloud.nacos.discovery.enabled=false", "--spring.cloud.nacos.config.enabled=false")) {
                if (requests) {
                    var result = context.getBean(RequestRouteMigration.class).run(java.nio.file.Path.of(args[2]),
                            args[3], "apply".equals(args[1]));
                    org.slf4j.LoggerFactory.getLogger(RoutingApplication.class).info("Request manifest {}: {}", args[3],
                            result);
                    return;
                }
                var service = context.getBean(VirtualShardMigrationService.class);
                if (handoff) {
                    var action = SharedShardHandoff.Action.valueOf(args[1].toUpperCase(java.util.Locale.ROOT));
                    var result = service.handoff(action, args[2], Integer.parseInt(args[3]), Long.parseLong(args[4]),
                            args[5]);
                    org.slf4j.LoggerFactory.getLogger(RoutingApplication.class).info("Shard handoff {} {}: {}", args[5],
                            action, result);
                } else if (copy) {
                    var action = SharedShardCopy.Action.valueOf(args[1].toUpperCase(java.util.Locale.ROOT));
                    var result = service.copyShard(action, args[2], Integer.parseInt(args[3]), Long.parseLong(args[4]),
                            args[5]);
                    org.slf4j.LoggerFactory.getLogger(RoutingApplication.class).info("Shard copy {} {}: {}", args[5],
                            action, result);
                } else if (fence) {
                    var action = SharedShardFence.Action.valueOf(args[1].toUpperCase(java.util.Locale.ROOT));
                    var result = service.sourceFence(action, args[2], Integer.parseInt(args[3]),
                            Long.parseLong(args[4]), args[5]);
                    org.slf4j.LoggerFactory.getLogger(RoutingApplication.class).info("Source fence {} {}: {}", args[5],
                            action, result);
                } else if (repair) {
                    service.repairFromWitness(args[1], Integer.parseInt(args[2]), Long.parseLong(args[3]), args[4],
                            args[5]);
                } else {
                    service.enrollWitness(java.nio.file.Path.of(args[1]), args[2],
                            "attach-witness-layout".equals(args[0]));
                }
            }
            return;
        }
        SpringApplication.run(RoutingApplication.class, args);
    }
}
