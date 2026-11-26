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

import java.io.IOException;

import com.mongodb.MongoClientException;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.MongoWaitQueueFullException;
import com.mongodb.ServerAddress;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link MongoRepository#isTransactionUnsupported(Throwable)}.
 *
 * <p>A {@code true} answer permanently disables transactions for the lifetime of the JVM, so it must be given
 * only for a deployment that genuinely cannot run them, never for a transient failure that happens to be
 * reported by a subclass of {@code MongoClientException}.</p>
 *
 * <p>Needs no MongoDB server: the exceptions are constructed directly.</p>
 */
public class MongoRepositoryTransactionSupportTest {

    /**
     * The driver raises {@code MongoClientException} itself when the deployment has no sessions or no
     * transactions, which is the one case the capability switch is meant for.
     */
    @Test
    void missingTransactionSupportIsDetected() {
        assertTrue(MongoRepository.isTransactionUnsupported(
                new MongoClientException("Sessions are not supported by the MongoDB cluster to which this client is connected")));
        assertTrue(MongoRepository.isTransactionUnsupported(
                new MongoClientException("Transactions are not supported by the MongoDB cluster to which this client is connected")));
    }

    /**
     * The server reports the same condition as a command error when a transaction is attempted against a
     * standalone server or one that predates transactions.
     */
    @Test
    void transactionCommandErrorsAreDetected() {
        //20 IllegalOperation, 59 CommandNotFound, 263 OperationNotSupportedInTransaction
        for (final int code : new int[]{20, 59, 263}) {
            assertTrue(MongoRepository.isTransactionUnsupported(commandException(code)),
                    "error code " + code + " should be recognised as missing transaction support");
        }
    }

    /**
     * Transient conditions reported by subclasses of {@code MongoClientException}, such as server selection
     * timing out during a replica-set failover, must propagate instead of permanently turning transactions off.
     */
    @Test
    void transientClientExceptionsAreNotMistakenForMissingSupport() {
        assertFalse(MongoRepository.isTransactionUnsupported(
                        new MongoTimeoutException("Timed out while waiting for a server that matches ...")),
                "a server selection timeout is transient and must not disable transactions");
        assertFalse(MongoRepository.isTransactionUnsupported(new MongoWaitQueueFullException("Too many threads")),
                "a full connection wait queue is transient and must not disable transactions");
    }

    /**
     * Other command errors, and ordinary failures, are genuine checkpoint failures.
     */
    @Test
    void unrelatedFailuresAreNotMistakenForMissingSupport() {
        assertFalse(MongoRepository.isTransactionUnsupported(commandException(11000)), "duplicate key");
        assertFalse(MongoRepository.isTransactionUnsupported(new IOException("connection reset")));
    }

    /**
     * The cause chain is searched, because the driver wraps the failure of a transaction body.
     */
    @Test
    void causeChainIsSearched() {
        assertTrue(MongoRepository.isTransactionUnsupported(
                new RuntimeException("withTransaction failed",
                        new MongoClientException("Transactions are not supported by ..."))));
        assertFalse(MongoRepository.isTransactionUnsupported(
                new RuntimeException("withTransaction failed", new MongoTimeoutException("timed out"))));
    }

    /**
     * A self-referencing cause chain must not spin forever.
     */
    @Test
    void selfReferencingCauseTerminates() {
        final Exception e = new Exception("boom") {
            @Override
            public synchronized Throwable getCause() {
                return this;
            }
        };
        assertFalse(MongoRepository.isTransactionUnsupported(e));
    }

    private static MongoCommandException commandException(final int code) {
        final BsonDocument response = new BsonDocument()
                .append("ok", new BsonInt32(0))
                .append("code", new BsonInt32(code))
                .append("errmsg", new BsonString("failure with code " + code));
        return new MongoCommandException(response, new ServerAddress());
    }
}
