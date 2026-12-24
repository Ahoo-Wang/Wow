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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.subscription.PostgresCheckpointStore
import me.ahoo.wow.postgres.subscription.PostgresDatabaseLife
import me.ahoo.wow.spi.store.CoveredSnapshots
import me.ahoo.wow.spi.store.CoveringCheckpoints
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import javax.sql.DataSource

/**
 * The crash-life is read in the very transaction that saves the checkpoints covering snapshots (#10968): a crash
 * between the two ends that transaction. Read before it, or on another connection, the life could end after the read,
 * the save commit all the same, and the snapshots lost with it stay behind their checkpoint for good.
 */
class PostgresCoveredCheckpointsTest {
    /** What ran on which connection the pool lent, in order, and whether it was in autocommit mode then. */
    private data class Call(val connection: Int, val what: String, val autoCommit: Boolean)

    /** A pool of a database in the crash-life [LIFE], which records what it runs. */
    private class Pool {
        val calls = mutableListOf<Call>()
        private var lent = 0

        val dataSource: DataSource = mockk(relaxed = true) { every { connection } answers { lend(++lent) } }

        private fun lend(number: Int): Connection {
            var auto = true
            val connection = mockk<Connection>(relaxed = true)
            val called = { what: String -> calls += Call(number, what, auto) }
            connection.answersSession()
            every { connection.autoCommit } answers { auto }
            every { connection.autoCommit = any() } answers { auto = firstArg() }
            every { connection.commit() } answers { called("commit") }
            every { connection.rollback() } answers { called("rollback") }
            every { connection.prepareStatement(any<String>()) } answers { statement(firstArg(), called) }
            return connection
        }

        private fun statement(sql: String, called: (String) -> Unit): PreparedStatement = mockk(relaxed = true) {
            answering {
                check(sql.endsWith("SELECT life FROM ${PostgresDatabaseLife.TABLE} WHERE id = 1")) { sql }
                called("life")
                mockk<ResultSet>(relaxed = true) {
                    every { next() } returns true
                    every { getString(1) } returns LIFE
                }
            }
            every { executeUpdate() } answers {
                val table = "INTO ${PostgresCheckpointStore.TABLE} |UPDATE ${PostgresCheckpointStore.TABLE} ".toRegex()
                called(checkNotNull(table.find(sql)) { sql }.value.trim())
                1
            }
        }
    }

    private fun covering(pool: Pool): CoveringCheckpoints =
        PostgresStore(StoreConfig.of("main", PostgresStoreProvider.TYPE), pool.dataSource)
            .let { checkNotNull(it.facet(CoveredSnapshots::class.java)) }.cover("shop")

    @Test
    fun `the life is read on the connection and in the transaction that saves the checkpoints`(): Unit = runBlocking {
        val pool = Pool()
        covering(pool).saveAll(LIFE, group, listOf(checkpoint)).assert().isTrue()
        pool.calls.assert().containsExactly(
            Call(1, "life", autoCommit = false),
            Call(1, "INTO wow_checkpoint", autoCommit = false),
            Call(1, "UPDATE wow_checkpoint", autoCommit = false),
            Call(1, "commit", autoCommit = false),
        )
    }

    @Test
    fun `in another life the transaction that read it writes nothing`(): Unit = runBlocking {
        val pool = Pool()
        covering(pool).saveAll("ended", group, listOf(checkpoint)).assert().isFalse()
        pool.calls.assert().containsExactly(
            Call(1, "life", autoCommit = false),
            Call(1, "commit", autoCommit = false),
        )
    }

    private companion object {
        const val LIFE = "current"
        val group = CheckpointGroup.of(LeaseGroup.of("", "shop"))
        val checkpoint = Checkpoint.of("wow.snapshot", partition = 0, position = 7)
    }
}
