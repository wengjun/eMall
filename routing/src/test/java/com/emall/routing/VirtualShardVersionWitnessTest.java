package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.Test;

class VirtualShardVersionWitnessTest {
    @Test
    void changingSchemaOrUrlOptionsDoesNotCreateAnIndependentWitness() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> VirtualShardVersionWitness.requireIndependentEndpoint("jdbc:mysql://Primary/witness",
                        "jdbc:mysql://primary:3306/routing?serverTimezone=UTC"));
        VirtualShardVersionWitness.requireIndependentEndpoint("jdbc:mysql://witness-primary/head",
                "jdbc:mysql://directory-primary/routing");
    }
}
