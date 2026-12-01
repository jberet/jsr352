/*
 * Copyright (c) 2026 Red Hat, Inc. and/or its affiliates.
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.jberet.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.jberet.job.model.Job;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link JobExecutionImpl#touchLastUpdatedTime(long)}, which checkpoints use to publish the
 * progress of a running job. It is written from the job thread, the step thread and, for a partitioned step,
 * from every partition thread, while {@code JobOperator.getJobExecution(id)} reads it from yet another thread.
 */
public class JobExecutionLastUpdatedTimeTest {

    private static final int THREADS = 8;
    private static final int TOUCHES_PER_THREAD = 2000;

    /**
     * An older timestamp, such as one bound by a writer that was slow to reach the job repository, must not
     * move the recorded progress backwards.
     */
    @Test
    void touchIsMonotonic() {
        final JobExecutionImpl jobExecution = newJobExecution();
        final long now = System.currentTimeMillis();

        assertEquals(now, jobExecution.touchLastUpdatedTime(now));
        assertEquals(now, jobExecution.touchLastUpdatedTime(now - 10_000L),
                "an older timestamp must leave lastUpdatedTime alone");
        assertEquals(now, jobExecution.getLastUpdatedTime().getTime());

        assertEquals(now + 1L, jobExecution.touchLastUpdatedTime(now + 1L),
                "a newer timestamp must advance lastUpdatedTime");
        assertEquals(now + 1L, jobExecution.getLastUpdatedTime().getTime());
    }

    /**
     * {@link JobExecutionImpl#setLastUpdatedTime(long)} stays an unconditional write, because a repository
     * restoring a job execution read back from storage has to be able to install an older value.
     */
    @Test
    void setLastUpdatedTimeOverwritesUnconditionally() {
        final JobExecutionImpl jobExecution = newJobExecution();
        final long now = System.currentTimeMillis();

        jobExecution.touchLastUpdatedTime(now);
        jobExecution.setLastUpdatedTime(now - 10_000L);

        assertEquals(now - 10_000L, jobExecution.getLastUpdatedTime().getTime());
    }

    /**
     * Concurrent touches must neither lose the highest timestamp nor publish one that was never offered.
     */
    @Test
    void concurrentTouchesKeepTheHighestTimestamp() throws Exception {
        final JobExecutionImpl jobExecution = newJobExecution();
        final long base = System.currentTimeMillis();
        final long highest = base + THREADS * TOUCHES_PER_THREAD;

        final ExecutorService executor = Executors.newFixedThreadPool(THREADS);
        try {
            final CyclicBarrier startLine = new CyclicBarrier(THREADS);
            final List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                //each thread walks its own interleaved slice of the timestamp range, in a different direction,
                //so that older and newer values are offered concurrently
                final int offset = t;
                final boolean descending = t % 2 == 0;
                tasks.add(() -> {
                    startLine.await(30L, TimeUnit.SECONDS);
                    for (int i = 0; i < TOUCHES_PER_THREAD; i++) {
                        final int step = descending ? TOUCHES_PER_THREAD - 1 - i : i;
                        jobExecution.touchLastUpdatedTime(base + (long) step * THREADS + offset);
                    }
                    return null;
                });
            }
            for (final Future<Void> result : executor.invokeAll(tasks, 60L, TimeUnit.SECONDS)) {
                result.get();
            }
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(30L, TimeUnit.SECONDS));
        }

        assertEquals(highest - 1L, jobExecution.getLastUpdatedTime().getTime(),
                "lastUpdatedTime must end up at the highest timestamp any thread offered");
    }

    private static JobExecutionImpl newJobExecution() {
        final Job job = new Job("last-updated-time-test-job");
        return new JobExecutionImpl(new JobInstanceImpl(job, null, job.getId()), null);
    }
}
