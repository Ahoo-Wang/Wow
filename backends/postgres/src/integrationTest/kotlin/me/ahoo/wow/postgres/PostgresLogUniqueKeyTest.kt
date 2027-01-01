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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Unique-key violation classification on the PostgreSQL event log (#7533): a log table whose version or request unique
 * key was renamed, or created as a standalone unique index (including with columns in another order), is classified by
 * its index columns on `23505` just like `PostgresKeys.check` validates it, while default Wow names incur no catalog
 * query and unrelated unique indexes stay [AppendOutcome.Unknown]. A void (#8491) arbitrates on such a key too.
 */
class PostgresLogUniqueKeyTest : PostgresLogFixtures() {
    private val dataSource = PostgresFixture.dataSource

    @Test
    fun `single append classifies a renamed request key as AlreadyCommitted and caches the lookup`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("ukey")
        val order = AggregateType(ctx, "order")
        val tables = PostgresEventLogTables(ctx).aggregate("order")
        PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order"))
        execute("""ALTER TABLE ${tables.log} RENAME CONSTRAINT "${tables.requestKey}" TO "${tables.base}_req_custom"""")

        val counted = CountedDataSource(dataSource)
        val log = PostgresEventLog(
            counted.dataSource,
            ctx,
            PARTITIONS,
            options = PostgresEventLogOptions(ddl = Ddl.VALIDATE),
        ).also { it.createSchema() }

        val first = stream("o-1", 1, requestId = "req-1", aggregate = order)
        log.append(first).assert().isInstanceOf(AppendOutcome.Committed::class.java)

        val beforeFirstConflict = counted.begin()
        val duplicate = log.append(stream("o-1", 2, requestId = "req-1", aggregate = order))
        duplicate.assert().isInstanceOf(AppendOutcome.AlreadyCommitted::class.java)
        val existing = (duplicate as AppendOutcome.AlreadyCommitted).existing
        existing.version.assert().isEqualTo(1)
        existing.requestId.assert().isEqualTo("req-1")
        counted.since(beforeFirstConflict).count { "pg_index" in it }.assert().isEqualTo(1)

        val beforeSecondConflict = counted.begin()
        log.append(stream("o-1", 2, requestId = "req-1", aggregate = order))
            .assert().isInstanceOf(AppendOutcome.AlreadyCommitted::class.java)
        counted.since(beforeSecondConflict).count { "pg_index" in it }.assert().isZero()

        log.assertVoidsMeet(order)
    }

    @Test
    fun `single append classifies a renamed version key on concurrent insert as Conflict`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("ukey")
        val order = AggregateType(ctx, "order")
        val tables = PostgresEventLogTables(ctx).aggregate("order")
        PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order"))
        execute("""ALTER TABLE ${tables.log} RENAME CONSTRAINT "${tables.versionKey}" TO "${tables.base}_ver_custom"""")

        val log = PostgresEventLog(
            dataSource,
            ctx,
            PARTITIONS,
            options = PostgresEventLogOptions(ddl = Ddl.VALIDATE),
        ).also { it.createSchema() }
        log.createTable("order")

        val outcome = racingVersionConflict(tables.log, "o-race") {
            log.append(stream("o-race", 1, requestId = "req-racer", aggregate = order))
        }

        outcome.assert().isEqualTo(AppendOutcome.Conflict(1))
    }

    private suspend fun <T> racingVersionConflict(
        quotedTable: String,
        aggregateId: String,
        action: suspend () -> T,
    ): T = coroutineScope {
        dataSource.connection.use { blocker ->
            blocker.autoCommit = false
            val blockerPid = blocker.createStatement().use { statement ->
                statement.executeQuery("SELECT pg_backend_pid()").use { rows ->
                    check(rows.next())
                    rows.getInt(1)
                }
            }
            blocker.prepareStatement(
                """
                INSERT INTO $quotedTable (partition, sequence, tenant_id, aggregate_id, version, command_id,
                    request_id, command_type, commit_time, append_id, events, headers)
                VALUES (0, 999, 'tenant', ?, 1, 'cmd-blocker', 'req-blocker', 'act', 1, 'append-blocker',
                    '[]'::jsonb, '{}')
                """.trimIndent(),
            ).use {
                it.setString(1, aggregateId)
                it.executeUpdate()
            }

            val racing = async(Dispatchers.IO) { action() }
            awaitBlockedBy(blockerPid, quotedTable)
            blocker.commit()
            racing.await()
        }
    }

    private suspend fun awaitBlockedBy(blockerPid: Int, quotedTable: String) {
        val mark = TimeSource.Monotonic.markNow()
        while (mark.elapsedNow() < 10.seconds) {
            val blocked = dataSource.connection.use { probe ->
                probe.prepareStatement(
                    "SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))",
                ).use { query ->
                    query.setInt(1, blockerPid)
                    query.executeQuery().use { it.next() }
                }
            }
            if (blocked) return
            delay(20.milliseconds)
        }
        error("Concurrent append did not block on unique index lock for $quotedTable (blocker pid $blockerPid).")
    }

    @Test
    fun `group append classifies renamed request and version keys as definite aborts and commits siblings`(): Unit =
        runBlocking {
            val ctx = PostgresFixture.newContext("ukey")
            val order = AggregateType(ctx, "order")
            val cart = AggregateType(ctx, "cart")
            val orderTable = PostgresEventLogTables(ctx).aggregate("order")
            PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order", "cart"))
            execute(
                """ALTER TABLE ${orderTable.log} RENAME CONSTRAINT "${orderTable.versionKey}" TO "${orderTable.base}_v_uq"""",
            )
            execute(
                """ALTER TABLE ${orderTable.log} RENAME CONSTRAINT "${orderTable.requestKey}" TO "${orderTable.base}_r_uq"""",
            )

            val counted = CountedDataSource(dataSource)
            val log = PostgresEventLog(
                counted.dataSource,
                ctx,
                PARTITIONS,
                options = PostgresEventLogOptions(ddl = Ddl.NONE),
            ).also { it.createSchema() }

            val normalMark = counted.begin()
            val seed = log.append(stream("o-1", 1, requestId = "req-seed", aggregate = order))
            seed.assert().isInstanceOf(AppendOutcome.Committed::class.java)
            counted.since(normalMark).count { "pg_index" in it }.assert().isEqualTo(1)

            val steadyMark = counted.begin()
            log.append(stream("o-0", 1, requestId = "req-o0", aggregate = order))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            counted.since(steadyMark).count { "pg_index" in it }.assert().isZero()
            log.append(stream("c-0", 1, requestId = "req-c0", aggregate = cart))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)

            val reqMark = counted.begin()
            val reqOutcomes = log.appendAll(
                listOf(
                    Append.of(stream("o-1", 2, requestId = "req-seed", aggregate = order)),
                    Append.of(stream("c-1", 1, requestId = "req-c1", aggregate = cart)),
                ),
            )
            reqOutcomes[0].assert().isInstanceOf(AppendOutcome.AlreadyCommitted::class.java)
            reqOutcomes[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            // Group fallback and single retry share the cached lookup: one catalog query total.
            counted.since(reqMark).count { "pg_index" in it }.assert().isEqualTo(1)

            val verMark = counted.begin()
            val verOutcomes = racingVersionConflict(orderTable.log, "o-2") {
                log.appendAll(
                    listOf(
                        Append.of(stream("o-2", 1, requestId = "req-o2-a", aggregate = order)),
                        Append.of(stream("c-2", 1, requestId = "req-c2", aggregate = cart)),
                    ),
                )
            }
            verOutcomes[0].assert().isEqualTo(AppendOutcome.Conflict(1))
            verOutcomes[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            counted.since(verMark).count { "pg_index" in it }.assert().isEqualTo(1)
        }

    @Test
    fun `standalone unique indexes with reversed column order work for single and group appends`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("ukey")
        val order = AggregateType(ctx, "order")
        val cart = AggregateType(ctx, "cart")
        val orderTable = PostgresEventLogTables(ctx).aggregate("order")
        PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order", "cart"))
        execute("""ALTER TABLE ${orderTable.log} DROP CONSTRAINT "${orderTable.versionKey}"""")
        execute("""ALTER TABLE ${orderTable.log} DROP CONSTRAINT "${orderTable.requestKey}"""")
        execute(
            """CREATE UNIQUE INDEX "${orderTable.base}_idx_ver" ON ${orderTable.log} (version, aggregate_id, tenant_id)""",
        )
        execute("""CREATE UNIQUE INDEX "${orderTable.base}_idx_req" ON ${orderTable.log} (request_id, tenant_id)""")

        val log = PostgresEventLog(
            dataSource,
            ctx,
            PARTITIONS,
            options = PostgresEventLogOptions(ddl = Ddl.VALIDATE),
        ).also { it.createSchema() }

        log.append(stream("o-1", 1, requestId = "req-1", aggregate = order))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.append(stream("o-1", 2, requestId = "req-1", aggregate = order))
            .assert().isInstanceOf(AppendOutcome.AlreadyCommitted::class.java)

        val outcomes = racingVersionConflict(orderTable.log, "o-2") {
            log.appendAll(
                listOf(
                    Append.of(stream("o-2", 1, requestId = "req-o2-1", aggregate = order)),
                    Append.of(stream("c-1", 1, requestId = "req-c1", aggregate = cart)),
                ),
            )
        }
        outcomes[0].assert().isEqualTo(AppendOutcome.Conflict(1))
        outcomes[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)

        log.assertVoidsMeet(order)
    }

    /**
     * A void arbitrates on the request key's columns, whatever its name or column order: it answers the stream that
     * holds the key, holds a fresh request's key, and refuses that request's append.
     */
    private suspend fun PostgresEventLog.assertVoidsMeet(order: AggregateType) {
        val held = stream("o-1", 1, requestId = "req-1", aggregate = order)
        (voidRequest(held.ref, "req-1", null) as EventStreamRecord).version.assert().isEqualTo(1)
        val voided = stream("o-void", 1, requestId = "req-void", aggregate = order)
        voidRequest(voided.ref, "req-void", null).assert().isEqualTo(RequestLookup.Voided.of(null))
        voidRequest(voided.ref, "req-void", null).assert().isEqualTo(RequestLookup.Voided.of(null))
        append(voided).assert().isEqualTo(AppendOutcome.Voided.of(null))
    }

    @Test
    fun `default Wow constraint names query no catalog on 23505`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("ukey")
        val order = AggregateType(ctx, "order")
        val cart = AggregateType(ctx, "cart")
        PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order", "cart"))

        val counted = CountedDataSource(dataSource)
        val log = PostgresEventLog(
            counted.dataSource,
            ctx,
            PARTITIONS,
            options = PostgresEventLogOptions(ddl = Ddl.NONE),
        ).also { it.createSchema() }

        log.append(stream("o-1", 1, requestId = "req-1", aggregate = order))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.append(stream("c-0", 1, requestId = "req-c0", aggregate = cart))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)

        val mark = counted.begin()
        log.append(stream("o-1", 2, requestId = "req-1", aggregate = order))
            .assert().isInstanceOf(AppendOutcome.AlreadyCommitted::class.java)
        val outcomes = log.appendAll(
            listOf(
                Append.of(stream("o-1", 2, requestId = "req-1", aggregate = order)),
                Append.of(stream("c-1", 1, requestId = "req-c1", aggregate = cart)),
            ),
        )
        outcomes[0].assert().isInstanceOf(AppendOutcome.AlreadyCommitted::class.java)
        outcomes[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        counted.since(mark).count { "pg_index" in it }.assert().isZero()
    }

    @Test
    fun `unrelated unique index violation stays Unknown on single and group appends`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("ukey")
        val order = AggregateType(ctx, "order")
        val cart = AggregateType(ctx, "cart")
        val orderTable = PostgresEventLogTables(ctx).aggregate("order")
        PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order", "cart"))
        execute("""CREATE UNIQUE INDEX "${orderTable.base}_cmd_uq" ON ${orderTable.log} (command_id)""")

        val log = PostgresEventLog(
            dataSource,
            ctx,
            PARTITIONS,
            options = PostgresEventLogOptions(ddl = Ddl.VALIDATE),
        ).also { it.createSchema() }

        val first = stream("o-1", 1, requestId = "req-1", aggregate = order).copyWith(commandId = "cmd-dup")
        log.append(first).assert().isInstanceOf(AppendOutcome.Committed::class.java)

        val second = stream("o-1", 2, requestId = "req-2", aggregate = order).copyWith(commandId = "cmd-dup")
        log.append(second).assert().isInstanceOf(AppendOutcome.Unknown::class.java)

        val third = stream("o-1", 2, requestId = "req-3", aggregate = order).copyWith(commandId = "cmd-dup")
        val sibling = stream("c-1", 1, requestId = "req-c1", aggregate = cart)
        val outcomes = log.appendAll(listOf(Append.of(third), Append.of(sibling)))
        outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }
        log.read(sibling.ref).toList().assert().isEmpty()
    }

    @Test
    fun `missing constraint returns OTHER without caching and forget clears cached unique keys`() {
        val ctx = PostgresFixture.newContext("ukey")
        val tables = PostgresEventLogTables(ctx)
        val orderTable = tables.aggregate("order")
        PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order"))
        val renamed = "${orderTable.base}_req_renamed"
        execute("""ALTER TABLE ${orderTable.log} RENAME CONSTRAINT "${orderTable.requestKey}" TO "$renamed"""")

        val counted = CountedDataSource(dataSource)
        val catalog = PostgresLogCatalog(counted.dataSource, ctx, PARTITIONS, Ddl.VALIDATE, tables)

        counted.dataSource.connection.use { connection ->
            val missingMark = counted.begin()
            catalog.uniqueKeyOf(connection, orderTable, "no_such_constraint").assert().isEqualTo(LogUniqueKey.OTHER)
            catalog.uniqueKeyOf(connection, orderTable, "no_such_constraint").assert().isEqualTo(LogUniqueKey.OTHER)
            // Missing constraints are never cached, so both checks query pg_index.
            counted.since(missingMark).count { "pg_index" in it }.assert().isEqualTo(2)

            val resolvedMark = counted.begin()
            catalog.uniqueKeyOf(connection, orderTable, renamed).assert().isEqualTo(LogUniqueKey.REQUEST)
            catalog.uniqueKeyOf(connection, orderTable, renamed).assert().isEqualTo(LogUniqueKey.REQUEST)
            counted.since(resolvedMark).count { "pg_index" in it }.assert().isEqualTo(1)

            catalog.forget("order", orderTable)
            val afterForgetMark = counted.begin()
            catalog.uniqueKeyOf(connection, orderTable, renamed).assert().isEqualTo(LogUniqueKey.REQUEST)
            counted.since(afterForgetMark).count { "pg_index" in it }.assert().isEqualTo(1)
        }
    }
}
