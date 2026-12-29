package com.marketplace.media.spi;

import com.marketplace.media.MediaPurgeStateService;
import com.marketplace.media.MediaService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** G3 adapter orchestration: pending state commits, storage succeeds, then final state commits. */
@ExtendWith(MockitoExtension.class)
class MediaPurgeAdapterTest {

    @Mock
    private MediaPurgeStateService purgeState;

    @Mock
    private MediaService mediaService;

    @Test
    void commitsPendingStateDeletesExactKeysThenFinalizesPurgedRows() {
        UUID subject = UUID.randomUUID();
        List<String> keys = List.of(
                "listings/1/a.jpg", "listings/1/a.jpg/thumb", "review-media/3/c.jpg");
        var batch = new MediaPurgeStateService.PurgeBatch(
                keys, List.of(UUID.randomUUID(), UUID.randomUUID()), List.of(UUID.randomUUID()));
        when(purgeState.markPendingAndCollectKeys(subject)).thenReturn(batch);
        when(purgeState.markPurged(subject, batch)).thenReturn(3);

        int purged = new MediaPurgeAdapter(purgeState, mediaService).purgeAuthoredTexts(subject);

        assertThat(purged).isEqualTo(3);
        // G3 review round (the late-completed-copy finding): the batch's
        // keys are destroyed TWICE — the deletion round and the SETTLE
        // SWEEP — both before PURGED is recorded, so an in-flight copy that
        // lands during the first round's window is removed before the
        // terminal state commits.
        InOrder order = inOrder(purgeState, mediaService);
        order.verify(purgeState).markPendingAndCollectKeys(subject);
        // Two consecutive identical deletion rounds: one in-order
        // verification with times(2) consumes both invocations — two
        // separate default verifications each want exactly one call at
        // that point and fail against the pair.
        order.verify(mediaService, org.mockito.Mockito.times(2)).destroyObjectsForErasure(keys);
        order.verify(purgeState).markPurged(subject, batch);
        verify(mediaService, org.mockito.Mockito.times(2)).destroyObjectsForErasure(keys);
    }

    @Test
    void theSettleSweepFailureAlsoLeavesRowsRetryable() {
        // The settle sweep is a full storage round: its failure must reach
        // the orchestrator exactly like the first round's — PURGED is never
        // written while an object may remain for the batch's keys.
        UUID subject = UUID.randomUUID();
        List<String> keys = List.of("review-media/3/c.jpg");
        var batch = new MediaPurgeStateService.PurgeBatch(
                keys, List.of(), List.of(UUID.randomUUID()));
        when(purgeState.markPendingAndCollectKeys(subject)).thenReturn(batch);
        // One chain, in call order: the FIRST deletion round succeeds, the
        // settle sweep (the second call) throws — the failure must propagate.
        org.mockito.Mockito.doNothing()
                .doThrow(new IllegalStateException("S3 timeout on the settle sweep"))
                .when(mediaService).destroyObjectsForErasure(keys);

        assertThrows(IllegalStateException.class,
                () -> new MediaPurgeAdapter(purgeState, mediaService).purgeAuthoredTexts(subject));

        verify(mediaService, org.mockito.Mockito.times(2)).destroyObjectsForErasure(keys);
        verify(purgeState, never()).markPurged(subject, batch);
    }

    @Test
    void storageFailureLeavesPendingRowsRetryableAndNeverMarksPurged() {
        UUID subject = UUID.randomUUID();
        List<String> keys = List.of("listings/1/a.jpg");
        var batch = new MediaPurgeStateService.PurgeBatch(
                keys, List.of(UUID.randomUUID()), List.of());
        when(purgeState.markPendingAndCollectKeys(subject)).thenReturn(batch);
        org.mockito.Mockito.doThrow(new IllegalStateException("S3 AccessDenied"))
                .when(mediaService).destroyObjectsForErasure(keys);

        assertThrows(IllegalStateException.class,
                () -> new MediaPurgeAdapter(purgeState, mediaService).purgeAuthoredTexts(subject));

        verify(purgeState).markPendingAndCollectKeys(subject);
        verify(purgeState, never()).markPurged(subject, batch);
    }

    @Test
    void alreadyAbsentObjectsAreFinalizedWithoutRequiringStorage() {
        UUID subject = UUID.randomUUID();
        var batch = new MediaPurgeStateService.PurgeBatch(
                List.of(), List.of(UUID.randomUUID()), List.of(UUID.randomUUID()));
        when(purgeState.markPendingAndCollectKeys(subject)).thenReturn(batch);
        when(purgeState.markPurged(subject, batch)).thenReturn(2);

        int purged = new MediaPurgeAdapter(purgeState, mediaService).purgeAuthoredTexts(subject);

        assertThat(purged).isEqualTo(2);
        verify(mediaService, never()).destroyObjectsForErasure(org.mockito.ArgumentMatchers.any());
        verify(purgeState).markPurged(subject, batch);
    }

    @Test
    void retryProcessesPreviouslyPendingKeysAgainBeforeFinalization() {
        UUID subject = UUID.randomUUID();
        List<String> pendingKeys = List.of("posts/2/b.jpg");
        var batch = new MediaPurgeStateService.PurgeBatch(
                pendingKeys, List.of(UUID.randomUUID()), List.of());
        when(purgeState.markPendingAndCollectKeys(subject)).thenReturn(batch);
        when(purgeState.markPurged(subject, batch)).thenReturn(1);

        new MediaPurgeAdapter(purgeState, mediaService).purgeAuthoredTexts(subject);

        // The retry runs the same two storage rounds — the deletion round
        // and the settle sweep — over the batch's pending keys.
        verify(mediaService, org.mockito.Mockito.times(2)).destroyObjectsForErasure(pendingKeys);
        verify(purgeState).markPurged(subject, batch);
    }
}
