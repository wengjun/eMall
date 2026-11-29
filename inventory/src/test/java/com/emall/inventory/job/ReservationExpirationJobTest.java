package com.emall.inventory.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.emall.common.task.PartitionedShardWorkCoordinator;
import com.emall.common.task.PartitionedShardWorkCoordinator.PartitionLease;
import com.emall.inventory.repository.InventoryRepository;
import com.emall.inventory.repository.InventoryRepository.Expiration;
import com.emall.inventory.service.InventoryService;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReservationExpirationJobTest {
    @Test
    void shouldProcessOnlyTheConfiguredBatchInsidePartitionLease() {
        InventoryRepository repository = mock(InventoryRepository.class);
        InventoryService inventoryService = mock(InventoryService.class);
        PartitionedShardWorkCoordinator workCoordinator = mock(PartitionedShardWorkCoordinator.class);
        PartitionLease lease = mock(PartitionLease.class);
        when(repository.dueExpirations(1))
                .thenReturn(List.of(new Expiration("request-1", 1L), new Expiration("request-2", 1L)));
        when(repository.claimExpiration(new Expiration("request-1", 1L))).thenReturn(true);
        when(inventoryService.releaseExpired(eq(new Expiration("request-1", 1L)), any())).thenReturn(true);
        when(workCoordinator.execute(eq("inventory.reservation.release-expired"), eq("inventory_reservation"), eq(8),
                eq(Duration.ofSeconds(30)), any()))
                .thenAnswer(invocation -> invocation
                        .getArgument(4, PartitionedShardWorkCoordinator.ShardPartitionTask.class).run(lease));
        ReservationExpirationJob job =
                new ReservationExpirationJob(repository, inventoryService, workCoordinator, 8, Duration.ofSeconds(30));

        assertThat(job.releaseExpiredReservations(1)).isEqualTo(1);
        verify(lease, atLeastOnce()).requireValid();
        verify(inventoryService).releaseExpired(eq(new Expiration("request-1", 1L)), any());
        verify(inventoryService, never()).releaseExpired(eq(new Expiration("request-2", 1L)), any());
    }

    @Test
    void itemFailureAndLostClaimDoNotBlockTheRestOfThePage() {
        var repo = mock(InventoryRepository.class);
        var service = mock(InventoryService.class);
        var job = job(repo, service, mock(PartitionLease.class));
        when(repo.dueExpirations(3)).thenReturn(
                List.of(new Expiration("poison", 1L), new Expiration("taken", 1L), new Expiration("ok", 1L)));
        when(repo.claimExpiration(new Expiration("poison", 1L))).thenReturn(true);
        when(repo.claimExpiration(new Expiration("ok", 1L))).thenReturn(true);
        when(service.releaseExpired(eq(new Expiration("ok", 1L)), any())).thenReturn(true);
        when(service.releaseExpired(eq(new Expiration("poison", 1L)), any()))
                .thenThrow(new IllegalStateException("directory unavailable"));
        assertThat(job.releaseExpiredReservations(3)).isOne();
        verify(service, never()).releaseExpired(eq(new Expiration("taken", 1L)), any());
        verify(service).releaseExpired(eq(new Expiration("ok", 1L)), any());
    }

    @Test
    void leaseLossDuringClaimOrFailedReleaseStopsThePage() {
        for (boolean duringRelease : List.of(false, true)) {
            var repo = mock(InventoryRepository.class);
            var service = mock(InventoryService.class);
            var lease = mock(PartitionLease.class);
            var job = job(repo, service, lease);
            when(repo.dueExpirations(2)).thenReturn(List.of(new Expiration("poison", 1L), new Expiration("next", 1L)));
            when(repo.claimExpiration(new Expiration("poison", 1L))).thenAnswer(call -> {
                if (!duringRelease) {
                    doThrow(new IllegalStateException("lease lost")).when(lease).requireValid();
                }
                return true;
            });
            when(service.releaseExpired(eq(new Expiration("poison", 1L)), any())).thenAnswer(call -> {
                doThrow(new IllegalStateException("lease lost")).when(lease).requireValid();
                throw new IllegalStateException("directory unavailable");
            });
            assertThatThrownBy(() -> job.releaseExpiredReservations(2)).hasMessage("lease lost");
            if (!duringRelease) {
                verify(service, never()).releaseExpired(eq(new Expiration("poison", 1L)), any());
            }
            verify(repo, never()).claimExpiration(new Expiration("next", 1L));
        }
    }

    private ReservationExpirationJob job(InventoryRepository repo, InventoryService service, PartitionLease lease) {
        var coordinator = mock(PartitionedShardWorkCoordinator.class);
        when(coordinator.execute(any(), any(), eq(1), any(), any())).thenAnswer(
                call -> call.getArgument(4, PartitionedShardWorkCoordinator.ShardPartitionTask.class).run(lease));
        return new ReservationExpirationJob(repo, service, coordinator, 1, Duration.ofSeconds(30));
    }
}
