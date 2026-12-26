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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.AppendOutcome
import org.junit.jupiter.api.Test

/**
 * Only a genuinely newly created log table records a completed [AccessWalk.created] (#8765): re-recording a lost
 * `wow_log_aggregate` row for an already-existing log table leaves `access_walk` null under every `ddl`, so the
 * access walk claims and stamps any unstamped history.
 */
class PostgresLogRegistryWalkTest : PostgresLogFixtures() {
    @Test
    fun `a newly created log table under auto records AccessWalk created`(): Unit = runBlocking {
        val context = PostgresFixture.newContext("walk-new")
        val order = AggregateType(context, ORDER)
        val log = PostgresEventLog(PostgresFixture.dataSource, context, 1)
        log.accessWalks.serve(mapOf(order to SCHEMA))
        log.createSchema()

        log.append(stream("o-1", 1, aggregate = order))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)

        log.accessWalks.walk(order).assert().isEqualTo(AccessWalk.created(SCHEMA))
    }

    @Test
    fun `re-recording a lost registry row for an existing table under auto leaves access_walk null`(): Unit =
        reRecordLeavesWalkNull(Ddl.AUTO)

    @Test
    fun `re-recording a lost registry row for an existing table under validate leaves access_walk null`(): Unit =
        reRecordLeavesWalkNull(Ddl.VALIDATE)

    @Test
    fun `re-recording a lost registry row for an existing table under none leaves access_walk null`(): Unit =
        reRecordLeavesWalkNull(Ddl.NONE)

    @Test
    fun `re-recording a lost registry row for an existing empty table under auto leaves access_walk null`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext("walk-empty")
            val order = AggregateType(context, ORDER)
            PostgresFixture.log(1, context, listOf(ORDER))
            deleteRegistryRow(context, ORDER)

            val restarted = PostgresEventLog(
                PostgresFixture.dataSource,
                context,
                1,
                options = PostgresEventLogOptions(ddl = Ddl.AUTO),
            )
            restarted.accessWalks.serve(mapOf(order to SCHEMA))
            restarted.createSchema()
            restarted.createTable(ORDER)

            restarted.accessWalks.walk(order).assert().isNull()
        }

    private fun reRecordLeavesWalkNull(ddl: Ddl): Unit = runBlocking {
        val context = PostgresFixture.newContext("walk-loss")
        val order = AggregateType(context, ORDER)
        val initial = PostgresFixture.log(1, context)
        initial.append(stream("o-1", 1, aggregate = order))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        deleteRegistryRow(context, ORDER)

        val restarted = PostgresEventLog(
            PostgresFixture.dataSource,
            context,
            1,
            options = PostgresEventLogOptions(ddl = ddl),
        )
        restarted.accessWalks.serve(mapOf(order to SCHEMA))
        restarted.createSchema()
        restarted.append(stream("o-2", 1, aggregate = order))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)

        restarted.accessWalks.walk(order).assert().isNull()
        val claimed = AccessWalk.first(SCHEMA, mapOf(0 to (restarted.head(0) ?: 0L)))
        restarted.accessWalks.replace(order, before = null, after = claimed).assert().isTrue()
        restarted.accessWalks.walk(order).assert().isEqualTo(claimed)
    }

    private fun deleteRegistryRow(context: String, aggregate: String) {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.prepareStatement(
                "DELETE FROM ${PostgresEventLogTables.REGISTRY} WHERE context = ? AND aggregate = ?",
            ).use { statement ->
                statement.setString(1, context)
                statement.setString(2, aggregate)
                statement.executeUpdate().assert().isEqualTo(1)
            }
        }
    }

    private companion object {
        const val ORDER = "order"
        const val SCHEMA = "region:string"
    }
}
