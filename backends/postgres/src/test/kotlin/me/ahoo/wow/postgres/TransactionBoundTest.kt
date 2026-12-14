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
import io.mockk.verify
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.Statement

/** The statements a store's transaction sends with its first one ([PostgresTimeouts.transactionBound]). */
class TransactionBoundTest {
    @Test
    fun `an asynchronous bound turns synchronous commit off beside READ COMMITTED and the timeouts`() {
        val bound = PostgresTimeouts.TransactionBound(NETWORK, NO_BUDGET, readOnly = false, asynchronous = true)
        bound.alone.assert().isEqualTo(
            "SET TRANSACTION ISOLATION LEVEL READ COMMITTED; SET LOCAL synchronous_commit = off; " +
                "SET LOCAL statement_timeout = 2000; SET LOCAL lock_timeout = 2000; " +
                "SET LOCAL idle_in_transaction_session_timeout = 6000",
        )
        bound.count.assert().isEqualTo(5)
        // On a connection without a network timeout, READ COMMITTED and the asynchronous flag still apply.
        PostgresTimeouts.TransactionBound(0, NO_BUDGET, readOnly = false, asynchronous = true).alone
            .assert().isEqualTo("SET TRANSACTION ISOLATION LEVEL READ COMMITTED; SET LOCAL synchronous_commit = off")
        PostgresTimeouts.TransactionBound(0, NO_BUDGET, readOnly = false).alone
            .assert().isEqualTo("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
        PostgresTimeouts.TransactionBound(0, NO_BUDGET, readOnly = false).count.assert().isEqualTo(1)
    }

    @Test
    fun `a read-only bound reads one snapshot, REPEATABLE READ, while a write bound pins READ COMMITTED`() {
        // A query's statements (a keyset window's two parts, an offset page's rows and total) see one snapshot (#7589).
        PostgresTimeouts.TransactionBound(NETWORK, 500, readOnly = true).alone.assert().isEqualTo(
            "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY; SET LOCAL statement_timeout = 500; " +
                "SET LOCAL lock_timeout = 2000; SET LOCAL idle_in_transaction_session_timeout = 6000",
        )
        // On a connection without a network timeout, still: the isolation is no timeout.
        PostgresTimeouts.TransactionBound(0, NO_BUDGET, readOnly = true).alone
            .assert().isEqualTo("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
        // A store's write transaction pins READ COMMITTED (#8446).
        PostgresTimeouts.TransactionBound(NETWORK, NO_BUDGET, readOnly = false).alone.assert().isEqualTo(
            "SET TRANSACTION ISOLATION LEVEL READ COMMITTED; SET LOCAL statement_timeout = 2000; " +
                "SET LOCAL lock_timeout = 2000; SET LOCAL idle_in_transaction_session_timeout = 6000",
        )
    }

    @Test
    fun `a bound is for its own network timeout, budget and flags only`() {
        val bound = PostgresTimeouts.TransactionBound(NETWORK, NO_BUDGET, readOnly = false, asynchronous = true)
        bound.isFor(NETWORK, NO_BUDGET, readOnly = false, asynchronous = true).assert().isTrue()
        bound.isFor(NETWORK + 1, NO_BUDGET, readOnly = false, asynchronous = true).assert().isFalse()
        bound.isFor(NETWORK, 500, readOnly = false, asynchronous = true).assert().isFalse()
        bound.isFor(NETWORK, NO_BUDGET, readOnly = true, asynchronous = true).assert().isFalse()
        bound.isFor(NETWORK, NO_BUDGET, readOnly = false, asynchronous = false).assert().isFalse()
    }

    @Test
    fun `boundTransaction executes the cached bound statement for write and read-only transactions`() {
        val statement = mockk<Statement>(relaxed = true)
        val connection = mockk<Connection> {
            every { networkTimeout } returns NETWORK
            every { createStatement() } returns statement
        }
        PostgresTimeouts.boundTransaction(connection)
        PostgresTimeouts.boundTransaction(connection)
        verify(exactly = 2) {
            statement.execute(
                "SET TRANSACTION ISOLATION LEVEL READ COMMITTED; SET LOCAL statement_timeout = 2000; " +
                    "SET LOCAL lock_timeout = 2000; SET LOCAL idle_in_transaction_session_timeout = 6000",
            )
        }
        PostgresTimeouts.boundTransaction(connection, statementMillis = 500, readOnly = true)
        verify(exactly = 1) {
            statement.execute(
                "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY; SET LOCAL statement_timeout = 500; " +
                    "SET LOCAL lock_timeout = 2000; SET LOCAL idle_in_transaction_session_timeout = 6000",
            )
        }
    }

    private companion object {
        const val NETWORK = 3_000

        /** No statement budget of its own, as PostgresTimeouts passes it. */
        const val NO_BUDGET = -1L
    }
}
