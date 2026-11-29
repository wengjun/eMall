package com.emall.user.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class MobileReleaseH2IT {
    @Test
    void racingRegistrationsAndProfileMutationsPreserveOwnershipAndRestrictions() throws Exception {
        ProfileMutationContract.exercise(database());
    }

    @Test
    void rollbackRestartAndDelayedAcknowledgementKeepTheCorrectOwner() throws Exception {
        MobileReleaseContract.exercise(database());
    }

    @Test
    void redeliveryAfterReceiptFailurePublishesOneDeletionAcknowledgement() throws Exception {
        var db = database();
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V5__identity_lifecycle_projection.sql"))
                .execute(db);
        DeletionReceiptContract.exercise(db);
    }

    private DriverManagerDataSource database() {
        var db = beforeV8();
        upgrade(db);
        return db;
    }

    @Test
    void upgradePreservesPendingWorkAndNeverFabricatesAProofForOldCompletions() throws Exception {
        var db = beforeV8();
        var sql = new JdbcTemplate(db);
        String hash = "a".repeat(64);
        sql.update(
                "INSERT INTO user_account(user_id,mobile,status,release_completed,release_lookup_hash,release_due_at)"
                        + " VALUES(1,'deleted-1','CLOSED',FALSE,?,CURRENT_TIMESTAMP(6)),"
                        + "(2,'deleted-2','CLOSED',TRUE,NULL,NULL)",
                hash);
        upgrade(db);
        var repo = MobileReleaseContract.repository(db);
        var target = new UserRepository.MobileRelease(1, hash);
        assertThat(repo.dueReleases(10)).containsExactly(target);
        assertThat(repo.releaseConfirmed(new UserRepository.MobileRelease(2, hash))).isFalse();
        assertThat(repo.releaseCompleted(2)).isFalse();
        assertThat(sql.queryForObject(
                "SELECT COUNT(*) FROM user_account WHERE release_claim_token IS NULL " + "AND release_proof IS NULL",
                Integer.class)).isEqualTo(2);
        assertThat(repo.claimRelease(target)).isPresent();
    }

    private void upgrade(DriverManagerDataSource db) {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V8__scope_erasure_release_receipts.sql"))
                .execute(db);
    }

    private DriverManagerDataSource beforeV8() {
        var db = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa",
                "");
        new JdbcTemplate(db).execute("""
                CREATE TABLE user_account(user_id BIGINT PRIMARY KEY, mobile VARCHAR(128) NOT NULL UNIQUE,
                    mobile_hash VARCHAR(128) UNIQUE, mobile_ciphertext VARCHAR(1024), nickname VARCHAR(128),
                    status VARCHAR(32), created_at TIMESTAMP(6), updated_at TIMESTAMP(6))
                """);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V7__recover_erased_mobile_routes.sql"))
                .execute(db);
        return db;
    }
}
