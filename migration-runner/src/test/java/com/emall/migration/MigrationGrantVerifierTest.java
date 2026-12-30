package com.emall.migration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MigrationGrantVerifierTest {
    private static final String ACCOUNT = " TO `order_migration`@`%`";
    private static final String GRANT = "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX ON ";
    private static final String FIRST = GRANT + "`emall\\_order\\_00`.*" + ACCOUNT;

    @Test
    void acceptsOnlyThePlannedDatabaseAndExactSiblingShards() {
        var grants = List.of("GRANT USAGE ON *.*" + ACCOUNT, FIRST, GRANT + "`emall\\_order\\_07`.*" + ACCOUNT);
        assertThatCode(() -> validate(grants)).doesNotThrowAnyException();
        assertThatThrownBy(() -> validate(List.of(grants.get(2)))).hasMessageContaining("missing migration privileges");
        assertThatCode(() -> MigrationGrantVerifier.validate("routing", "emall_routing", 1, true,
                List.of(GRANT + "`emall_routing`.*" + ACCOUNT))).doesNotThrowAnyException();
        assertThatThrownBy(() -> MigrationGrantVerifier.validate("order", "emall_order_00", 8, true, List.of(FIRST)))
                .hasMessageContaining("outside the service topology");
    }

    @ParameterizedTest
    @ValueSource(strings = {"GRANT SELECT ON *.*", "GRANT ALL PRIVILEGES ON `emall\\_order\\_00`.*",
            "GRANT SELECT ON `emall_order_01`.*", "GRANT SELECT ON `emall\\_order\\_08`.*",
            "GRANT SELECT ON `emall\\_order\\_001`.*", "GRANT SELECT ON `emall\\_order\\_%`.*",
            "GRANT SELECT ON `emall\\_order`.*", "GRANT ALTER ON `emall\\_payment\\_00`.*",
            "GRANT SELECT ON `emall\\_order\\_00`.`order_record`", "GRANT `other_role`@`%`"})
    void rejectsGrantsOutsideTheDirectServiceContract(String extra) {
        assertThatThrownBy(() -> validate(List.of(FIRST, extra + ACCOUNT))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsDelegationAndMissingPermissionsWithoutLoggingGrants() {
        for (String grant : List.of(FIRST + " WITH GRANT OPTION", FIRST.replace("ALTER, ", ""))) {
            assertThatThrownBy(() -> validate(List.of(grant))).isInstanceOf(IllegalStateException.class)
                    .hasMessageNotContaining("order_migration");
        }
    }

    private static void validate(List<String> grants) {
        MigrationGrantVerifier.validate("order", "emall_order_00", 8, false, grants);
    }
}
