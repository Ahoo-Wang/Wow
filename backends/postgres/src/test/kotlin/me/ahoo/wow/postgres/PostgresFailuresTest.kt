/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.postgres

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.postgres.ledger.PostgresFailureLedger
import me.ahoo.wow.postgres.query.PostgresSnapshotQueryStorage
import me.ahoo.wow.postgres.query.QueryTestSchemas
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.subscription.PostgresCheckpointStore
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.postgres.timer.PostgresTimerStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.function.ThrowingSupplier
import org.postgresql.core.BaseConnection
import org.postgresql.core.QueryExecutor
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** A transient failure of PostgreSQL is the SPI's retryable [StorageUnavailableException]; a defect stays the driver's. */
class PostgresFailuresTest {
    private val cart = AggregateType("shop", "cart")
    private val statementTimeout = SQLException("ERROR: canceling statement due to statement timeout", "57014")
    private val lockTimeout = SQLException("ERROR: canceling statement due to lock timeout", "55P03")

    @Test
    fun `a failure whose causes loop should be classified, the walk of its causes ending`() {
        // A caused by B caused by A (#7338): bounded on the test's side alone, so a walk that does not end fails the
        // test instead of hanging the suite.
        val first = SQLException("a", "22001")
        first.initCause(SQLException("b", "22001", first))
        assertTimeoutPreemptively(Duration.ofSeconds(10), ThrowingSupplier { PostgresFailures.isTransient(first) })
            .assert().isFalse()
    }

    @Test
    fun `a connection that failed or that the server ended, or a statement it cancelled, should be transient`() {
        listOf(
            // C.1 F2: a restarting server ends every connection with 57P01.
            SQLException("FATAL: terminating connection due to administrator command", "57P01"),
            SQLException("the database system is shutting down", "57P03"),
            statementTimeout,
            lockTimeout,
            PSQLException("An I/O error occurred while sending to the backend.", PSQLState.CONNECTION_FAILURE),
            PSQLException("Connection refused.", PSQLState.CONNECTION_UNABLE_TO_CONNECT),
            // Hikari: no connection handed out within its connection timeout.
            SQLTransientConnectionException("Connection is not available, request timed out after 1000ms."),
            SQLException("wrapped", "XX000", SQLException("terminating connection", "57P01")),
        ).forEach { failure ->
            PostgresFailures.isTransient(failure).assert().describedAs("$failure").isTrue()
            val translated = PostgresFailures.translate(failure)
            translated.assert().isInstanceOf(StorageUnavailableException::class.java)
            translated.cause.assert().isSameAs(failure)
            translated.message.assert().isEqualTo("PostgreSQL is unavailable; retry later.")
        }
    }

    @Test
    fun `only a connection's own failure should break it, not a statement the server cancelled on it`() {
        listOf(statementTimeout, lockTimeout, SQLException("syntax error", "42601")).forEach { failure ->
            PostgresFailures.breaksConnection(failure).assert().describedAs("$failure").isFalse()
        }
        listOf(
            SQLException("terminating connection", "57P01"),
            PSQLException("An I/O error occurred while sending to the backend.", PSQLState.CONNECTION_FAILURE),
            // Cancelled first, then lost.
            SQLException("canceled", "57014", SQLException("terminating connection", "57P01")),
        ).forEach { failure ->
            PostgresFailures.breaksConnection(failure).assert().describedAs("$failure").isTrue()
        }
    }

    @Test
    fun `a server out of connections should be busy, a store at its capacity`() {
        val failure = SQLException("sorry, too many clients already", "53300")
        PostgresFailures.isTransient(failure).assert().isTrue()
        val translated = PostgresFailures.translate(failure)
        translated.assert().isInstanceOf(StorageBusyException::class.java)
        translated.cause.assert().isSameAs(failure)
        translated.message.assert().isEqualTo("PostgreSQL has no connection to spare; retry later.")
    }

    @Test
    fun `a defect should stay the driver's exception`() {
        listOf(
            SQLException("syntax error", "42601"),
            SQLException("duplicate key", "23505"),
            SQLException("no state"),
        ).forEach { failure ->
            PostgresFailures.isTransient(failure).assert().describedAs("$failure").isFalse()
            PostgresFailures.translate(failure).assert().isSameAs(failure)
        }
    }

    @Test
    fun `the request id lookup on a server that ended the connection should throw the retryable error (C1 F2)`() {
        val terminated = PSQLException("FATAL: terminating connection", PSQLState.CONNECTION_FAILURE)
        val log = PostgresEventLog(failing(terminated), "shop", partitions = 1, dispatcher = Dispatchers.IO)
        val thrown = assertThrows<StorageUnavailableException> {
            runBlocking { log.findByRequestId(cart, "tenant", "request-1") }
        }
        thrown.causes().assert().contains(terminated)
    }

    @Test
    fun `a snapshot load on an unreachable server should throw the retryable error`() {
        val refused = PSQLException("Connection refused.", PSQLState.CONNECTION_UNABLE_TO_CONNECT)
        val store = PostgresSnapshotStore(failing(refused), "shop", dispatcher = Dispatchers.IO)
        assertThrows<StorageUnavailableException> {
            runBlocking { store.load(cart.ref("tenant", "cart-1")) }
        }.causes().assert().contains(refused)
    }

    @Test
    fun `a snapshot query on an unreachable server should throw the retryable error`() {
        val refused = PSQLException("Connection refused.", PSQLState.CONNECTION_UNABLE_TO_CONNECT)
        val backend = PostgresSnapshotQueryStorage(failing(refused), "shop", dispatcher = Dispatchers.IO)
            .binding(QueryTestSchemas.TYPE)!!.backend
        val count = QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), QueryTestSchemas.SCHEMA)
        assertThrows<StorageUnavailableException> {
            runBlocking { backend.count(count) }
        }.causes().assert().contains(refused)
    }

    @Test
    fun `a defect in a call should be thrown as it is`() {
        val defect = SQLException("syntax error", "42601")
        val log = PostgresEventLog(failing(defect), "shop", partitions = 1, dispatcher = Dispatchers.IO)
        assertThrows<SQLException> {
            runBlocking { log.findByRequestId(cart, "tenant", "request-1") }
        }.causes().assert().contains(defect).noneMatch { it is StorageUnavailableException }
    }

    @Test
    fun `the leases, checkpoints, ledger and timers on an unreachable server should throw the retryable error`() {
        // Review A.5: they ran on withContext, so a connection that failed stayed the driver's exception.
        val refused = PSQLException("Connection refused.", PSQLState.CONNECTION_UNABLE_TO_CONNECT)
        val down = failing(refused)
        val calls: List<suspend () -> Any?> = listOf(
            { PostgresLeaseStore(down, dispatcher = Dispatchers.IO).owners(LeaseGroup.of("", "shop")) },
            { PostgresCheckpointStore(down, Dispatchers.IO).loadCheckpoint(SHOP, "projection", 0) },
            {
                PostgresFailureLedger(
                    down,
                    dispatcher = Dispatchers.IO
                ).parked(SubscriptionId("shop", "projection"), cart.ref("t", "c"))
            },
            { PostgresTimerStore(down, "shop", Dispatchers.IO).find(cart.ref("t", "c"), "remind") },
        )
        calls.forEach { call ->
            assertThrows<StorageUnavailableException> { runBlocking { call() } }.causes().assert().contains(refused)
        }
    }

    @Test
    fun `a value PostgreSQL refuses should be a definite refusal, not a defect or unknown`() {
        // Findings A2-7 and A3-10: a NUL in jsonb (22P05) and an index row too large (54000).
        listOf(
            PSQLException("unsupported Unicode escape sequence", PSQLState.DATA_ERROR),
            SQLException("unsupported Unicode escape sequence", "22P05"),
            SQLException("index row size 3000 exceeds btree version 4 maximum 2704", "54000"),
        ).forEach { failure ->
            PostgresFailures.isRefused(failure).assert().describedAs("$failure").isTrue()
            val translated = PostgresFailures.translate(failure)
            translated.assert().isInstanceOf(IllegalArgumentException::class.java)
            translated.cause.assert().isSameAs(failure)
            translated.message.assert().contains("SQLSTATE ${failure.sqlState}")
        }
        PostgresFailures.isRefused(SQLException("syntax error", "42601")).assert().isFalse()
        PostgresFailures.isRefused(SQLException("no state")).assert().isFalse()
    }

    @Test
    fun `a refusal is given back, any other failure thrown`() {
        val refused = SQLException("unsupported Unicode escape sequence", "22P05")
        PostgresFailures.refusedOrThrow(refused).cause.assert().isSameAs(refused)
        val defect = SQLException("syntax error", "42601")
        val thrown: Throwable = assertThrows<SQLException> { PostgresFailures.refusedOrThrow(defect) }
        thrown.assert().isSameAs(defect)
    }

    @Test
    fun `jdbcRead turns a translated exception thrown while interrupted into cancellation (#10642)`() {
        val unavailable = StorageUnavailableException("translated while interrupted")
        assertThrows<CancellationException> {
            runBlocking {
                VirtualThreads.dispatcher.jdbcRead {
                    Thread.currentThread().interrupt()
                    throw unavailable
                }
            }
        }
        assertThrows<StorageUnavailableException> {
            runBlocking { VirtualThreads.dispatcher.jdbcRead { throw unavailable } }
        }.causes().assert().contains(unavailable)
    }

    @Test
    fun `inReadTransaction only cancels in background when the interrupted connection was closed (#10642)`() {
        fun runWith(executorClosed: Boolean): Int {
            val cancels = AtomicInteger()
            val latch = CountDownLatch(1)
            val executor = mockk<QueryExecutor> {
                every { isClosed } returns executorClosed
                every { sendQueryCancel() } answers {
                    cancels.incrementAndGet()
                    latch.countDown()
                }
            }
            val base = mockk<BaseConnection> {
                every { queryExecutor } returns executor
            }
            val connection = mockk<Connection>(relaxed = true) {
                every { autoCommit } returns true
                every { networkTimeout } returns 0
                every { isWrapperFor(BaseConnection::class.java) } returns true
                every { unwrap(BaseConnection::class.java) } returns base
            }
            assertThrows<CancellationException> {
                runBlocking {
                    VirtualThreads.dispatcher.jdbcRead {
                        inReadTransaction(connection, statementMillis = 500L) {
                            Thread.currentThread().interrupt()
                            throw SQLException("interrupted", "08006")
                        }
                    }
                }
            }
            if (executorClosed) {
                latch.await(2, TimeUnit.SECONDS).assert().isTrue()
            } else {
                Thread.sleep(50)
            }
            return cancels.get()
        }

        // Open connection stays in the pool: never cancel its PID or the next borrower's statement could be killed.
        runWith(executorClosed = false).assert().isEqualTo(0)
        // Closed connection was aborted by pgjdbc on interrupt and evicted: send background CancelRequest once.
        runWith(executorClosed = true).assert().isEqualTo(1)
    }

    @Test
    fun `cancelQueryInBackground swallows errors and drops excess cancels when saturated (#10642)`() {
        val failedLatch = CountDownLatch(1)
        val failingExecutor = mockk<QueryExecutor> {
            every { sendQueryCancel() } answers {
                failedLatch.countDown()
                throw SQLException("cancel failed")
            }
        }
        cancelQueryInBackground(failingExecutor)
        failedLatch.await(2, TimeUnit.SECONDS).assert().isTrue()

        val entered = CountDownLatch(16)
        val release = CountDownLatch(1)
        val extraCalled = AtomicInteger()
        val blockingExecutor = mockk<QueryExecutor> {
            every { sendQueryCancel() } answers {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
        }
        val droppedExecutor = mockk<QueryExecutor> {
            every { sendQueryCancel() } answers { extraCalled.incrementAndGet() }
        }
        try {
            repeat(16) { cancelQueryInBackground(blockingExecutor) }
            entered.await(2, TimeUnit.SECONDS).assert().isTrue()
            cancelQueryInBackground(droppedExecutor)
            extraCalled.get().assert().isZero()
        } finally {
            release.countDown()
        }
    }

    private fun failing(failure: SQLException): DataSource = mockk {
        every { connection } throws failure
    }

    private companion object {
        /** The checkpoint group the checkpoint store's calls name. */
        val SHOP = CheckpointGroup.of(LeaseGroup.of("svc", "shop"))
    }
}

/** This throwable and its causes: a coroutine may rethrow a copy of what was thrown, with it as the cause. */
internal fun Throwable.causes(): List<Throwable> = generateSequence(this) { it.cause }.toList()
