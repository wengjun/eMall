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

    public static void main(String[] args) throws java.io.IOException {
        if (args.length > 0 && ("repair-placement".equals(args[0]) || "enroll-witness".equals(args[0])
                || "attach-witness-layout".equals(args[0]))) {
            boolean repair = "repair-placement".equals(args[0]);
            if (repair && args.length != 6) {
                throw new IllegalArgumentException(
                        "repair-placement requires namespace shard version operator incident");
            }
            if (!repair && args.length != 3) {
                throw new IllegalArgumentException("enroll-witness requires inventory file and approved SHA-256");
            }
            try (var context = SpringApplication.run(RoutingApplication.class,
                    "--spring.main.web-application-type=none", "--spring.flyway.enabled=false",
                    "--spring.cloud.nacos.discovery.enabled=false", "--spring.cloud.nacos.config.enabled=false")) {
                var service = context.getBean(VirtualShardMigrationService.class);
                if (repair) {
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
