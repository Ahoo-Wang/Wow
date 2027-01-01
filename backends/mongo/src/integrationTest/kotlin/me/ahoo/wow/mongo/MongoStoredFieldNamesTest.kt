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

package me.ahoo.wow.mongo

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
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.query.MongoEventQueryStorage
import me.ahoo.wow.mongo.query.MongoSnapshotQueryStorage
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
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
import org.bson.Document
import org.junit.jupiter.api.Test

/**
 * #8543 (D488 ⑥): every stored document field in MongoDB uses `snake_case` (outside WowJson/user payload subtrees),
 * while snapshot and event queries continue to accept and return camelCase query records.
 */
class MongoStoredFieldNamesTest {
    private val operator = Operator.of("op-2", "op-tenant-2", actedElsewhere = true)
    private val firstOperator = Operator.of("op-1", "op-tenant-1", actedElsewhere = false)
    private val scope = Scope(ownerId = "owner-1", spaceId = "space-1")

    @Test
    fun `every stored log, snapshot and timer document uses snake_case keys`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("snake")
        val type = AggregateType(context, "order")
        val ref = type.ref("tenant-1", "o-1")
        val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)

        writeFixtures(context, type, ref)

        val rawLog = database.getCollection(MongoNames.of("wow_log", context, type.name))
            .find(Document("aggregate_id", ref.id)).first()!!
        val rawSnapshot = database.getCollection(MongoSnapshotStore.collectionName(context, type.name))
            .find(Document("aggregate_id", ref.id)).first()!!
        val rawTimer = database.getCollection(MongoNames.of("wow_timer", context, type.name))
            .find(Document("key", "remind")).first()!!

        camelCaseKeys(rawLog, skip = setOf("events.body", "access", "access_key", "headers")).assert().isEmpty()
        camelCaseKeys(rawSnapshot, skip = setOf("state", "access", "schedules")).assert().isEmpty()
        camelCaseKeys(rawTimer, skip = setOf("rule", "body", "headers")).assert().isEmpty()

        assertSnakeOperator(rawLog.get("operator", Document::class.java))
        assertSnakeOperator(rawSnapshot.get("operator", Document::class.java))
        assertSnakeOperator(rawSnapshot.get("first_operator", Document::class.java))
        rawSnapshot.getList("access_null", String::class.java).assert().containsExactly("region")
        rawSnapshot.containsKey("accessNull").assert().isFalse()
        assertSnakeOperator(rawTimer.get("operator", Document::class.java))
    }

    @Test
    fun `snapshot queries translate operator paths and return camelCase query records`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("snake-qs")
        val type = AggregateType(context, "order")
        val ref = type.ref("tenant-1", "o-1")
        writeFixtures(context, type, ref)

        val binding = checkNotNull(
            MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
                .binding(type)
        )
        val schema = DefaultQueryModelSchemaProvider(
            QuerySchemaContext(QueryModelRef.Snapshot(type)),
            emptyList(),
            binding.storage,
        ).schema()
        val filter = AndFilter(
            listOf(
                EqualFilter(QueryField("operator.tenantId"), WowJson.mapper.valueToTree("op-tenant-2")),
                EqualFilter(QueryField("operator.actedElsewhere"), WowJson.mapper.valueToTree(true)),
                EqualFilter(QueryField("firstOperator.tenantId"), WowJson.mapper.valueToTree("op-tenant-1")),
                EqualFilter(QueryField("firstOperator.actedElsewhere"), WowJson.mapper.valueToTree(false)),
            ),
        )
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

    @Test
    fun `event queries translate operator paths and return camelCase query records`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("snake-qe")
        val type = AggregateType(context, "order")
        val ref = type.ref("tenant-1", "o-1")
        writeFixtures(context, type, ref)

        val binding = checkNotNull(
            MongoEventQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
                .binding(type)
        )
        val schema = DefaultQueryModelSchemaProvider(
            QuerySchemaContext(QueryModelRef.Events(type)),
            emptyList(),
            binding.storage,
        ).schema()
        val filter = AndFilter(
            listOf(
                EqualFilter(QueryField("operator.tenantId"), WowJson.mapper.valueToTree("op-tenant-2")),
                EqualFilter(QueryField("operator.actedElsewhere"), WowJson.mapper.valueToTree(true)),
            ),
        )
        val projected = binding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(filter, projection = Projection(include = listOf(QueryField("operator.tenantId")))),
                schema,
            ),
        ).toList().single()
        projected.path("operator").path("tenantId").asString().assert().isEqualTo("op-tenant-2")
        projected.path("operator").has("tenant_id").assert().isFalse()
    }

    private suspend fun writeFixtures(context: String, type: AggregateType, ref: AggregateRef) {
        val log = MongoLogFixture.log(PARTITIONS, context, listOf(type.name))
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
            access = mapOf("owner" to scope.ownerId, "space" to scope.spaceId, "region" to "eu", "customTag" to "vip"),
            accessVersion = 1,
            appendId = "append-1",
        )
        (log.append(stream) is AppendOutcome.Committed).assert().isTrue()

        val snapshots = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
            .also { it.createCollection(type.name) }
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

        val timers = MongoTimerStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context, PARTITIONS)
            .also { it.createSchema() }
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

    private fun assertSnakeOperator(document: Document) {
        document.keys.assert().containsExactlyInAnyOrder("id", "tenant_id", "acted_elsewhere")
    }

    private fun camelCaseKeys(value: Any?, skip: Set<String>, path: String = ""): List<String> = when (value) {
        is Document -> value.entries.flatMap { (key, nested) ->
            val next = if (path.isEmpty()) key else "$path.$key"
            val own = if (key.any { it in 'A'..'Z' }) listOf(next) else emptyList()
            if (next in skip) own else own + camelCaseKeys(nested, skip, next)
        }
        is List<*> -> value.flatMap { camelCaseKeys(it, skip, path) }
        else -> emptyList()
    }

    private companion object {
        const val PARTITIONS = 4
    }
}
