package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.doubleThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/** Failure paths of the worker: one bad job never stops the batch, a failed claim never escapes. */
class DispatchWorkerTest {

    DispatchJobRepository jobs = mock(DispatchJobRepository.class);
    DispatchService dispatch = mock(DispatchService.class);
    TransactionTemplate tx = mock(TransactionTemplate.class);
    DispatchProperties props = new DispatchProperties(null, 0, 0, 0, 0, 0, 0, 0, 0);
    DispatchWorker worker = new DispatchWorker(jobs, dispatch, mock(OfferRepository.class), props, tx);

    final DispatchJobRepository.Job bad = new DispatchJobRepository.Job(1, UUID.randomUUID(), 0);
    final DispatchJobRepository.Job good = new DispatchJobRepository.Job(2, UUID.randomUUID(), 0);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void runTransactionsInline() {
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
    }

    @Test
    void failingJobIsRescheduledAndTheNextJobStillRuns() {
        when(jobs.claimDue(anyInt(), anyInt())).thenReturn(List.of(bad, good));
        doThrow(new IllegalStateException("boom")).when(dispatch).process(bad);

        worker.poll();

        // first error: between half and all of the 2 s base, marked as an error so a rider coming
        // online wakes it
        verify(jobs).rescheduleInSeconds(eq(1L), doubleThat(d -> d >= 1 && d <= 2), startsWith("error: "));
        verify(dispatch).process(good);
        verify(jobs, never()).rescheduleInSeconds(eq(2L), anyDouble(), anyString());
    }

    @Test
    void failedClaimDoesNotEscapeTheScheduler() {
        when(jobs.claimDue(anyInt(), anyInt())).thenThrow(new IllegalStateException("db down"));

        assertThatCode(worker::poll).doesNotThrowAnyException();
        verify(dispatch, never()).process(any());
    }

    @Test
    void failedRescheduleIsSwallowedToo() {
        when(jobs.claimDue(anyInt(), anyInt())).thenReturn(List.of(bad, good));
        doThrow(new IllegalStateException("boom")).when(dispatch).process(bad);
        doThrow(new IllegalStateException("db down")).when(jobs).rescheduleInSeconds(eq(1L), anyDouble(), anyString());

        assertThatCode(worker::poll).doesNotThrowAnyException();
        verify(dispatch).process(good);
    }
}
