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
import org.postgresql.PGConnection
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * Verifies [pinReadCommitted] of a borrow that asks nothing about the commits ([PostgresCommitCheckTest] has those that
 * do) probes `getTransactionIsolation()` at most once per underlying physical connection when it borrows at
 * `READ COMMITTED` or `TRANSACTION_NONE`, and always pins and restores connections that borrow at a stricter isolation
 * level.
 */
class PostgresConnectionsTest {
    @Test
    fun `pinReadCommitted probes physical PGConnection once across distinct proxy borrows`() {
        val physical = mockk<PGConnection>(relaxed = true)
        val isolationChecks = AtomicInteger()

        fun borrowProxy(): Connection = mockk(relaxed = true) {
            every { autoCommit } returns true
            every { isWrapperFor(PGConnection::class.java) } returns true
            every { unwrap(PGConnection::class.java) } returns physical
            every { transactionIsolation } answers {
                isolationChecks.incrementAndGet()
                Connection.TRANSACTION_READ_COMMITTED
            }
        }

        val dataSource = mockk<DataSource> {
            every { connection } answers { borrowProxy() }
        }

        repeat(5) {
            dataSource.autoCommitted(durable = false) { "ok" }.assert().isEqualTo("ok")
        }
        isolationChecks.get().assert().isEqualTo(1)

        // A second distinct physical PGConnection is probed independently once.
        val otherPhysical = mockk<PGConnection>(relaxed = true)
        val otherChecks = AtomicInteger()
        val otherProxy = mockk<Connection>(relaxed = true) {
            every { isWrapperFor(PGConnection::class.java) } returns true
            every { unwrap(PGConnection::class.java) } returns otherPhysical
            every { transactionIsolation } answers {
                otherChecks.incrementAndGet()
                Connection.TRANSACTION_READ_COMMITTED
            }
        }
        pinReadCommitted(otherProxy, commits = null).assert().isNull()
        pinReadCommitted(otherProxy, commits = null).assert().isNull()
        otherChecks.get().assert().isEqualTo(1)
    }

    @Test
    fun `pinReadCommitted handles direct PGConnection, TRANSACTION_NONE, and non-PG or failing unwrap fallbacks`() {
        val directChecks = AtomicInteger()
        val direct = mockk<DirectPgConnection>(relaxed = true) {
            every { transactionIsolation } answers {
                directChecks.incrementAndGet()
                Connection.TRANSACTION_READ_COMMITTED
            }
        }
        pinReadCommitted(direct, commits = null).assert().isNull()
        pinReadCommitted(direct, commits = null).assert().isNull()
        directChecks.get().assert().isEqualTo(1)
        verify(exactly = 0) { direct.isWrapperFor(any()) }

        // TRANSACTION_NONE is also cached after its single probe.
        val noneChecks = AtomicInteger()
        val noneConn = mockk<Connection>(relaxed = true) {
            every { isWrapperFor(PGConnection::class.java) } returns false
            every { transactionIsolation } answers {
                noneChecks.incrementAndGet()
                Connection.TRANSACTION_NONE
            }
        }
        pinReadCommitted(noneConn, commits = null).assert().isNull()
        pinReadCommitted(noneConn, commits = null).assert().isNull()
        noneChecks.get().assert().isEqualTo(1)

        // SQLException from isWrapperFor falls back to the wrapper connection's identity.
        val throwingWrapperChecks = AtomicInteger()
        val throwingWrapper = mockk<Connection>(relaxed = true) {
            every { isWrapperFor(PGConnection::class.java) } throws SQLException("unsupported")
            every { transactionIsolation } answers {
                throwingWrapperChecks.incrementAndGet()
                Connection.TRANSACTION_READ_COMMITTED
            }
        }
        pinReadCommitted(throwingWrapper, commits = null).assert().isNull()
        pinReadCommitted(throwingWrapper, commits = null).assert().isNull()
        throwingWrapperChecks.get().assert().isEqualTo(1)

        // A wrapper whose unwrap returns null also falls back cleanly to the wrapper's identity.
        val nullUnwrapChecks = AtomicInteger()
        val nullUnwrap = mockk<Connection>(relaxed = true) {
            every { isWrapperFor(PGConnection::class.java) } returns true
            every { unwrap(PGConnection::class.java) } returns null
            every { transactionIsolation } answers {
                nullUnwrapChecks.incrementAndGet()
                Connection.TRANSACTION_READ_COMMITTED
            }
        }
        pinReadCommitted(nullUnwrap, commits = null).assert().isNull()
        pinReadCommitted(nullUnwrap, commits = null).assert().isNull()
        nullUnwrapChecks.get().assert().isEqualTo(1)
    }

    @Test
    fun `pinReadCommitted never caches stricter isolation levels and always pins and restores`() {
        val physical = mockk<PGConnection>(relaxed = true)
        val checks = AtomicInteger()
        val setCalls = mutableListOf<Int>()

        fun borrowProxy(level: Int): Connection = mockk(relaxed = true) {
            every { autoCommit } returns true
            every { isWrapperFor(PGConnection::class.java) } returns true
            every { unwrap(PGConnection::class.java) } returns physical
            every { transactionIsolation } answers {
                checks.incrementAndGet()
                level
            }
            every { transactionIsolation = any() } answers { setCalls += firstArg<Int>() }
        }

        val repeatableSource = mockk<DataSource> {
            every { connection } answers { borrowProxy(Connection.TRANSACTION_REPEATABLE_READ) }
        }
        repeat(3) {
            repeatableSource.autoCommitted(durable = false) { "ok" }.assert().isEqualTo("ok")
        }
        checks.get().assert().isEqualTo(3)
        setCalls.assert().containsExactly(
            Connection.TRANSACTION_READ_COMMITTED,
            Connection.TRANSACTION_REPEATABLE_READ,
            Connection.TRANSACTION_READ_COMMITTED,
            Connection.TRANSACTION_REPEATABLE_READ,
            Connection.TRANSACTION_READ_COMMITTED,
            Connection.TRANSACTION_REPEATABLE_READ,
        )
    }

    @Test
    fun `WeakIdentitySet keys strictly by object identity and expunges cleanly`() {
        data class ValueEqual(val id: String)

        val first = ValueEqual("same")
        val second = ValueEqual("same")
        first.assert().isEqualTo(second)

        val set = WeakIdentitySet()
        set.contains(first).assert().isFalse()
        set.add(first)
        set.contains(first).assert().isTrue()
        set.contains(second).assert().isFalse()

        // Adding the same reference again keeps identity lookup intact.
        set.add(first)
        set.contains(first).assert().isTrue()
        set.expunge()
        set.contains(first).assert().isTrue()
    }

    private interface DirectPgConnection : Connection, PGConnection
}
