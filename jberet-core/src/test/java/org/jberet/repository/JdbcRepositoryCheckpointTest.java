/*
 * Copyright (c) 2026 Red Hat, Inc. and/or its affiliates.
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.jberet.repository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Properties;

import jakarta.batch.runtime.BatchStatus;
import org.h2.jdbcx.JdbcDataSource;
import org.jberet.creation.ArchiveXmlLoader;
import org.jberet.job.model.Job;
import org.jberet.runtime.JobExecutionImpl;
import org.jberet.runtime.JobInstanceImpl;
import org.jberet.runtime.PartitionExecutionImpl;
import org.jberet.runtime.StepExecutionImpl;
import org.jberet.tools.MetaInfBatchJobsJobXmlResolver;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the checkpoint behaviour of {@link JdbcRepository#savePersistentDataIfNotStopping}.
 *
 * <p>Uses an in-process H2 database so no external infrastructure is required.
 * Each test class run gets a fresh schema via {@code DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE}
 * and a unique in-memory database name to avoid cross-test interference.</p>
 */
public class JdbcRepositoryCheckpointTest {

    private static JdbcDataSource dataSource;
    private static JdbcRepository repository;
    private static Job job;

    @BeforeAll
    static void setUp() throws Exception {
        // Unique in-memory database per test class run; tables are auto-created by JdbcRepository.
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:jberet-checkpoint-test;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        repository = new JdbcRepository(dataSource, new Properties());

        job = ArchiveXmlLoader.loadJobXml(
                "exception-class-filter",
                JdbcRepositoryCheckpointTest.class.getClassLoader(),
                new ArrayList<>(),
                new MetaInfBatchJobsJobXmlResolver());
    }

    /**
     * Verifies that {@link JdbcRepository#savePersistentDataIfNotStopping} updates the
     * {@code LASTUPDATEDTIME} column on the {@code JOB_EXECUTION} row after every chunk checkpoint
     * and that the in-memory {@link JobExecutionImpl} is given the very same value.
     */
    @Test
    void updatesJobExecutionLastUpdatedTimeOnEveryCheckpoint() throws Exception {
        final JobExecutionImpl jobExecution = startJobExecution();
        final StepExecutionImpl stepExecution = startStepExecution(jobExecution);

        long previous = 0L;
        for (int checkpoint = 1; checkpoint <= 3; checkpoint++) {
            final long beforeCheckpoint = System.currentTimeMillis() - 1L;

            final int savedCount = repository.savePersistentDataIfNotStopping(jobExecution, stepExecution);
            assertEquals(1, savedCount,
                    "savePersistentDataIfNotStopping should report 1 row saved for a STARTED step");

            final Long dbLastUpdated = queryLastUpdatedTime(jobExecution.getExecutionId());
            assertNotNull(dbLastUpdated, "LASTUPDATEDTIME must not be null after checkpoint " + checkpoint);
            assertTrue(dbLastUpdated >= beforeCheckpoint,
                    "LASTUPDATEDTIME in JOB_EXECUTION (" + dbLastUpdated + ") after checkpoint " + checkpoint +
                            " must be >= the time before that checkpoint (" + beforeCheckpoint + ")");
            assertTrue(dbLastUpdated >= previous, "LASTUPDATEDTIME must never go backwards between checkpoints");
            previous = dbLastUpdated;

            assertEquals(dbLastUpdated.longValue(), jobExecution.getLastUpdatedTime().getTime(),
                    "the in-memory lastUpdatedTime must match the value written to JOB_EXECUTION");

            //let the millisecond clock advance so that successive checkpoints are distinguishable
            Thread.sleep(5L);
        }
    }

    /**
     * Verifies that a checkpoint of a partition execution updates the enclosing job execution's
     * {@code LASTUPDATEDTIME} as well.
     */
    @Test
    void updatesJobExecutionLastUpdatedTimeOnPartitionCheckpoint() throws Exception {
        final JobExecutionImpl jobExecution = startJobExecution();
        final StepExecutionImpl stepExecution = startStepExecution(jobExecution);

        final PartitionExecutionImpl partitionExecution = new PartitionExecutionImpl(stepExecution);
        partitionExecution.setPartitionId(0);
        partitionExecution.setBatchStatus(BatchStatus.STARTED);
        repository.addPartitionExecution(stepExecution, partitionExecution);

        //an initial checkpoint on the main step, so the comparison below is against a known, non-null value
        assertEquals(1, repository.savePersistentDataIfNotStopping(jobExecution, stepExecution));
        final Long afterStepCheckpoint = queryLastUpdatedTime(jobExecution.getExecutionId());
        assertNotNull(afterStepCheckpoint);

        Thread.sleep(5L);
        final int savedCount = repository.savePersistentDataIfNotStopping(jobExecution, partitionExecution);

        assertEquals(1, savedCount,
                "savePersistentDataIfNotStopping should report 1 row saved for a STARTED partition");
        final Long afterPartitionCheckpoint = queryLastUpdatedTime(jobExecution.getExecutionId());
        assertNotNull(afterPartitionCheckpoint);
        assertTrue(afterPartitionCheckpoint > afterStepCheckpoint,
                "a partition checkpoint must refresh LASTUPDATEDTIME (" + afterPartitionCheckpoint +
                        ") past the value left by the preceding step checkpoint (" + afterStepCheckpoint + ")");
        assertEquals(afterPartitionCheckpoint.longValue(), jobExecution.getLastUpdatedTime().getTime(),
                "the in-memory lastUpdatedTime must match the value written to JOB_EXECUTION");
    }

    /**
     * Verifies that a step execution already marked {@code STOPPING} by {@code JobOperator.stop()} is left
     * untouched.
     */
    @Test
    void doesNotSaveWhenStepExecutionIsStopping() throws Exception {
        final JobExecutionImpl jobExecution = startJobExecution();
        final StepExecutionImpl stepExecution = startStepExecution(jobExecution);

        //an initial checkpoint, so that LASTUPDATEDTIME has a known value to compare against
        assertEquals(1, repository.savePersistentDataIfNotStopping(jobExecution, stepExecution));
        final Long beforeStopping = queryLastUpdatedTime(jobExecution.getExecutionId());
        assertNotNull(beforeStopping);

        //JobOperator.stop() marks the stored step execution STOPPING while the step is still running
        repository.stopJobExecution(jobExecution);

        Thread.sleep(5L);
        stepExecution.setPersistentUserData("data-that-must-not-be-saved");
        final int savedCount = repository.savePersistentDataIfNotStopping(jobExecution, stepExecution);

        assertEquals(0, savedCount,
                "savePersistentDataIfNotStopping should report 0 rows saved for a STOPPING step");
        assertEquals(BatchStatus.STOPPING.name(), queryStepBatchStatus(stepExecution.getStepExecutionId()),
                "the checkpoint must not overwrite the STOPPING status of the step execution");
        assertNull(queryPersistentUserData(stepExecution.getStepExecutionId()),
                "no checkpoint data must be written when the step execution is STOPPING");
        assertEquals(beforeStopping, queryLastUpdatedTime(jobExecution.getExecutionId()),
                "LASTUPDATEDTIME must not be refreshed when the step execution is STOPPING");
    }

    /**
     * Verifies that the {@code LASTUPDATEDTIME} update is monotonic.
     */
    @Test
    void doesNotMoveLastUpdatedTimeBackwards() throws Exception {
        final JobExecutionImpl jobExecution = startJobExecution();
        final StepExecutionImpl stepExecution = startStepExecution(jobExecution);

        assertEquals(1, repository.savePersistentDataIfNotStopping(jobExecution, stepExecution));

        //stand in for a slower writer whose timestamp was taken earlier but lands later
        final long future = System.currentTimeMillis() + 60_000L;
        setLastUpdatedTime(jobExecution.getExecutionId(), future);
        jobExecution.setLastUpdatedTime(future);

        assertEquals(1, repository.savePersistentDataIfNotStopping(jobExecution, stepExecution));

        assertEquals(future, queryLastUpdatedTime(jobExecution.getExecutionId()),
                "a checkpoint with an older timestamp must not move LASTUPDATEDTIME backwards");
        assertEquals(future, jobExecution.getLastUpdatedTime().getTime(),
                "the in-memory lastUpdatedTime must not move backwards either");
    }

    private static JobExecutionImpl startJobExecution() {
        final JobInstanceImpl jobInstance =
                repository.createJobInstance(job, null, JdbcRepositoryCheckpointTest.class.getClassLoader());
        final JobExecutionImpl jobExecution = repository.createJobExecution(jobInstance, null);
        jobExecution.setBatchStatus(BatchStatus.STARTED);
        repository.updateJobExecution(jobExecution, true, false);
        return jobExecution;
    }

    private static StepExecutionImpl startStepExecution(final JobExecutionImpl jobExecution) {
        final StepExecutionImpl stepExecution = new StepExecutionImpl("step1");
        stepExecution.setBatchStatus(BatchStatus.STARTED);
        repository.addStepExecution(jobExecution, stepExecution);
        return stepExecution;
    }

    private static Long queryLastUpdatedTime(final long jobExecutionId) throws SQLException {
        final Timestamp ts = (Timestamp) querySingleValue(
                "SELECT LASTUPDATEDTIME FROM JOB_EXECUTION WHERE JOBEXECUTIONID = ?", jobExecutionId);
        return ts == null ? null : ts.getTime();
    }

    private static String queryStepBatchStatus(final long stepExecutionId) throws SQLException {
        return (String) querySingleValue(
                "SELECT BATCHSTATUS FROM STEP_EXECUTION WHERE STEPEXECUTIONID = ?", stepExecutionId);
    }

    private static Object queryPersistentUserData(final long stepExecutionId) throws SQLException {
        return querySingleValue(
                "SELECT PERSISTENTUSERDATA FROM STEP_EXECUTION WHERE STEPEXECUTIONID = ?", stepExecutionId);
    }

    private static Object querySingleValue(final String sql, final long id) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getObject(1);
                }
            }
        }
        throw new IllegalStateException("No row found by " + sql + " for id=" + id);
    }

    private static void setLastUpdatedTime(final long jobExecutionId, final long lastUpdatedTime)
            throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE JOB_EXECUTION SET LASTUPDATEDTIME = ? WHERE JOBEXECUTIONID = ?")) {
            ps.setTimestamp(1, new Timestamp(lastUpdatedTime));
            ps.setLong(2, jobExecutionId);
            ps.executeUpdate();
        }
    }
}
