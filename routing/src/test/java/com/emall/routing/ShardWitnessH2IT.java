package com.emall.routing;

import org.junit.jupiter.api.BeforeAll;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.datasource.url=jdbc:h2:mem:witness_http;MODE=MySQL;DB_CLOSE_DELAY=-1",
                "spring.datasource.username=sa", "spring.datasource.password=", "spring.flyway.enabled=true",
                "spring.datasource.driver-class-name=org.h2.Driver",
                "emall.routing.witness.url=jdbc:h2:mem:independent_head;MODE=MySQL;DB_CLOSE_DELAY=-1",
                "emall.routing.witness.username=sa", "spring.cloud.nacos.discovery.enabled=false",
                "spring.cloud.nacos.config.enabled=false", "emall.security.auth.enabled=false",
                "emall.internal.operations-token=route-contract-token"})
class ShardWitnessH2IT extends ShardWitnessRecoveryContract {
    @BeforeAll
    static void initialize() {
        WitnessFixture.initialize("jdbc:h2:mem:independent_head;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "", "lost",
                "rewound", "race");
    }
}
