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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.postgres.query.PostgresQueryIndexes
import me.ahoo.wow.postgres.query.PostgresSnapshotQueryStorage
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.postgres.timer.PostgresTimerStore
import me.ahoo.wow.postgres.timer.PostgresTimerTables
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.timer.Timer
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * #8543 (D488 ⑥): every stored table column and snapshot operator JSONB key in PostgreSQL uses `snake_case`, while
 * snapshot queries and declared indexes continue to use camelCase logical paths and return camelCase records.
 */
class PostgresStoredFieldNamesTest {
    private val operator = Operator.of("op-2", "op-tenant-2", actedElsewhere = true)
    private val firstOperator = Operator.of("op-1", "op-tenant-1", actedElsewhere = false)
    private val scope = Scope(ownerId = "owner-1", spaceId = "space-1")

    @Test
    fun `every stored column and snapshot operator jsonb uses snake_case`(): Unit = runBlocking {
        val context = PostgresFixture.newContext("snake")
        val type = AggregateType(context, "order")
        val ref = type.ref("tenant-1", "o-1")
        writeFixtures(context, type, ref)

        val logTable = PostgresEventLogTables(context).aggregate(type.name).base
        val snapshotTable = PostgresSnapshotTables(context, type.name)
        val timerTable = PostgresTimerTables(context).aggregate(type.name).base

        PostgresFixture.dataSource.connection.use { connection ->
            listOf(logTable, snapshotTable.base, timerTable).forEach { table ->
                val columns = columnNames(connection, table)
                columns.assert().isNotEmpty()
                columns.filter { name -> name.any { it in 'A'..'Z' } }.assert().isEmpty()
            }

            connection.prepareStatement(
                "SELECT operator::text, first_operator::text FROM ${snapshotTable.snapshot} WHERE aggregate_id = ?",
            ).use { query ->
                query.setString(1, ref.id)
                query.executeQuery().use { rows ->
                    rows.next().assert().isTrue()
                    assertSnakeOperator(WowJson.mapper.readTree(rows.getString(1)))
                    assertSnakeOperator(WowJson.mapper.readTree(rows.getString(2)))
                }
            }
        }
    }

    @Test
    fun `snapshot queries and indexes translate operator paths and return camelCase records`(): Unit = runBlocking {
        val context = PostgresFixture.newContext("snake-q")
        val type = AggregateType(context, "order")
        val ref = type.ref("tenant-1", "o-1")
        writeFixtures(context, type, ref)

        val binding = checkNotNull(PostgresSnapshotQueryStorage(PostgresFixture.dataSource, context).binding(type))
        val schema = DefaultQueryModelSchemaProvider(
            QuerySchemaContext(QueryModelRef.Snapshot(type)),
            emptyList(),
            binding.storage,
        ).schema()

        val planned = PostgresQueryIndexes.plan(
            context,
            type.name,
            QueryIndexPlan.of(
                schema,
                listOf(
                    QueryIndexDeclaration("by_operator_tenant", listOf("operator.tenantId")),
                    QueryIndexDeclaration("by_first_acted", listOf("firstOperator.actedElsewhere")),
                ),
            ),
        )
        planned.map { it.ddl }.let { ddls ->
            ddls.any { "{tenant_id}" in it && "operator" in it }.assert().isTrue()
            ddls.any { "{acted_elsewhere}" in it && "first_operator" in it }.assert().isTrue()
            ddls.none { "{tenantId}" in it || "{actedElsewhere}" in it }.assert().isTrue()
        }

        val filter = operatorFilter()
        val full = binding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(filter, sort = listOf(Sort(QueryField("operator.tenantId"), Sort.Direction.ASC))),
                schema,
            ),
        ).toList().single()
        full.path("operator").let { op ->
            op.path("id").asString().assert().isEqualTo("op-2")
            op.path("tenantId").asString().assert().isEqualTo("op-tenant-2")
            op.path("actedElsewhere").booleanValue().assert().isTrue()
            op.has("tenant_id").assert().isFalse()
            op.has("acted_elsewhere").assert().isFalse()
        }
        full.path("firstOperator").path("tenantId").asString().assert().isEqualTo("op-tenant-1")

        val projected = binding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    filter,
                    projection = Projection(
                        include = listOf(QueryField("operator.tenantId"), QueryField("firstOperator.actedElsewhere")),
                    ),
                ),
                schema,
            ),
        ).toList().single()
        projected.path("operator").path("tenantId").asString().assert().isEqualTo("op-tenant-2")
        projected.path("firstOperator").path("actedElsewhere").booleanValue().assert().isFalse()
    }

    private fun operatorFilter() = AndFilter(
        listOf(
            EqualFilter(QueryField("operator.tenantId"), WowJson.mapper.valueToTree("op-tenant-2")),
            EqualFilter(QueryField("operator.actedElsewhere"), WowJson.mapper.valueToTree(true)),
            EqualFilter(QueryField("firstOperator.tenantId"), WowJson.mapper.valueToTree("op-tenant-1")),
            EqualFilter(QueryField("firstOperator.actedElsewhere"), WowJson.mapper.valueToTree(false)),
        ),
    )

    private suspend fun writeFixtures(context: String, type: AggregateType, ref: AggregateRef) {
        val log = PostgresFixture.log(PARTITIONS, context, listOf(type.name))
        val stream = EventStreamRecord.of(
            ref = ref,
            version = 1,
            commandId = "cmd-1",
            requestId = "req-1",
            commandType = "$context.order.Place",
            commitTime = 1_000L,
            events = listOf(EventRecord.of("Placed", 1, """{"displayName":"Widget"}""")),
            scope = scope,
            operator = operator,
            access = mapOf("owner" to scope.ownerId, "space" to scope.spaceId, "region" to "eu"),
            accessVersion = 1,
            appendId = "append-1",
        )
        (log.append(stream) is AppendOutcome.Committed).assert().isTrue()

        val snapshots = PostgresFixture.snapshotStore(context)
        snapshots.save(
            SnapshotRecord.of(
                ref = ref,
                version = 1,
                schemaFingerprint = "fp-1",
                state = """{"displayName":"Widget"}""",
                scope = scope,
                access = mapOf("region" to null, "customTag" to "vip"),
                firstEventTime = 1_000L,
                lastEventTime = 2_000L,
                operator = operator,
                firstOperator = firstOperator,
                schedules = mapOf("remind" to ScheduleRule.At.of(3_000L)),
                appendId = "append-1",
            ),
        ).written.assert().isTrue()
        snapshots.markStale(ref).assert().isTrue()

        val timers = PostgresTimerStore(PostgresFixture.dataSource, context).also { it.createSchema() }
        timers.put(
            Timer.of(
                id = "timer-1",
                owner = ref,
                key = "remind",
                version = 1,
                partition = Partitioner.partitionOf(ref, PARTITIONS),
                rule = ScheduleRule.At.of(3_000L),
                dueAt = 3_000L,
                target = ref,
                commandType = "$context.order.Remind",
                body = """{"displayName":"Widget"}""",
                sourceRequestId = "req-timer-1",
                sourceAppendId = "append-1",
                scope = scope,
                operator = operator,
            ),
        ).assert().isTrue()
    }

    private fun assertSnakeOperator(node: JsonNode) {
        camelCaseKeys(node).assert().isEmpty()
        node.propertyNames().assert().containsExactlyInAnyOrder("id", "tenant_id", "acted_elsewhere")
    }

    private fun columnNames(connection: java.sql.Connection, table: String): List<String> =
        connection.prepareStatement(
            "SELECT column_name FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = ?",
        ).use { query ->
            query.setString(1, table)
            query.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.getString(1)) }
            }
        }

    private fun camelCaseKeys(node: JsonNode, path: String = ""): List<String> = when {
        node.isObject -> node.properties().flatMap { (key, value) ->
            val next = if (path.isEmpty()) key else "$path.$key"
            val own = if (key.any { it in 'A'..'Z' }) listOf(next) else emptyList()
            own + camelCaseKeys(value, next)
        }
        node.isArray -> node.flatMap { camelCaseKeys(it, path) }
        else -> emptyList()
    }

    private companion object {
        const val PARTITIONS = 4
    }
}
