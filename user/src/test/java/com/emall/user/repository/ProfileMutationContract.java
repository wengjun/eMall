package com.emall.user.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.user.domain.UserAccount;
import com.emall.user.domain.UserStatus;
import java.time.Instant;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

final class ProfileMutationContract {
    static void exercise(DataSource db) throws Exception {
        var users = MobileReleaseContract.repository(db);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var sql = new JdbcTemplate(db);
        long id = 7961;
        var first = candidate(id, "15500007961");
        var second = candidate(id, "15500007962");
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var left = pool.submit(contender(users, tx, first, barrier));
            var right = pool.submit(contender(users, tx, second, barrier));
            boolean leftWon = left.get(15, TimeUnit.SECONDS);
            assertThat(right.get(15, TimeUnit.SECONDS)).isNotEqualTo(leftWon);
            var winner = leftWon ? first : second;
            var loser = leftWon ? second : first;
            assertThat(users.findById(id).orElseThrow().mobile()).isEqualTo(winner.mobile());
            assertThat(users.findByMobile(loser.mobile())).isEmpty();
            var privateFields =
                    sql.queryForMap("SELECT mobile_hash,mobile_ciphertext FROM user_account WHERE user_id=?", id);
            var rename = pool.submit(() -> {
                meet(barrier);
                return tx.execute(status -> users.rename(id, "edited"));
            });
            var freeze = pool.submit(() -> {
                meet(barrier);
                return tx.execute(status -> users.changeStatus(id, UserStatus.FROZEN));
            });
            rename.get(15, TimeUnit.SECONDS);
            freeze.get(15, TimeUnit.SECONDS);
            var replay = tx.execute(status -> users.create(winner));
            assertThat(replay.nickname()).isEqualTo("edited");
            assertThat(replay.status()).isEqualTo(UserStatus.FROZEN);
            assertThat(sql.queryForMap("SELECT mobile_hash,mobile_ciphertext FROM user_account WHERE user_id=?", id))
                    .isEqualTo(privateFields);
            assertThatThrownBy(() -> tx.execute(status -> users.create(candidate(id + 1, winner.mobile()))))
                    .isInstanceOf(BusinessException.class);
            tx.executeWithoutResult(status -> users.changeStatus(id, UserStatus.CLOSED));
            assertThatThrownBy(() -> tx.execute(status -> users.rename(id, "late"))).hasMessageContaining("closed");
            assertThatThrownBy(() -> tx.execute(status -> users.changeStatus(id, UserStatus.NORMAL)))
                    .hasMessageContaining("closed");
            assertThat(users.findById(id).orElseThrow().nickname()).isEqualTo("edited");
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static Callable<Boolean> contender(UserRepository users, TransactionTemplate tx, UserAccount user,
            CyclicBarrier barrier) {
        return () -> {
            try {
                tx.executeWithoutResult(status -> {
                    assertThat(users.findById(user.userId())).isEmpty();
                    meet(barrier);
                    users.create(user);
                });
                return true;
            } catch (BusinessException ex) {
                assertThat(ex.errorCode()).isEqualTo(ErrorCode.CONFLICT);
                return false;
            }
        };
    }

    private static void meet(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception ex) {
            throw new IllegalStateException("concurrent profile transactions did not meet", ex);
        }
    }

    private static UserAccount candidate(long id, String mobile) {
        Instant now = Instant.now();
        return new UserAccount(id, mobile, "original", UserStatus.NORMAL, now, now);
    }
}
