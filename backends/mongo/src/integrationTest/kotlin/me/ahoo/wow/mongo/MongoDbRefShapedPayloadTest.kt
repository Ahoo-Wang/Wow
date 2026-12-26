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

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.query.MongoEventQueryStorage
import me.ahoo.wow.mongo.query.MongoSnapshotQueryStorage
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test

/**
 * #9194: event bodies, headers, and snapshot states holding DBRef-shaped sub-documents (`{"$ref", "$id"}`, with or
 * without `$db`, extra keys, non-string `$ref`/`$db`, null values, or inside arrays) round-trip as plain JSON through
 * MongoDB log reads, tails, snapshot loads, and event/snapshot queries.
 */
class MongoDbRefShapedPayloadTest {
    private val payloads = listOf(
        """{"ref":{"${'$'}ref":"x","${'$'}id":1}}""",
        """{"${'$'}ref":"x","${'$'}id":1}""",
        """{"ref":{"${'$'}id":1,"${'$'}ref":"x","${'$'}db":"other","extra":"kept"}}""",
        """{"items":[{"${'$'}ref":123,"${'$'}id":null,"${'$'}db":456},{"${'$'}ref":"a","${'$'}id":{"${'$'}ref":"b","${'$'}id":2.50}}]}""",
        """{"onlyRef":{"${'$'}ref":"x"},"onlyId":{"${'$'}id":1},"onlyDb":{"${'$'}db":"d"}}""",
    )

    @Test
    fun `log append, aggregate read, tail read and event queries round-trip DBRef-shaped event bodies and headers`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("dbref-log")
            val type = AggregateType(context, "order")
            val log = MongoLogFixture.log(PARTITIONS, context, listOf(type.name))

            val refSingle = type.ref("tenant-1", "o-single")
            val headers = mapOf("\$ref" to "h", "\$id" to "1", "\$db" to "d")
            val singleEvents = payloads.mapIndexed { index, body -> EventRecord.of("Recorded$index", 1, body) }
            val singleStream = EventStreamRecord.of(
                ref = refSingle,
                version = 1,
                commandId = "cmd-single",
                requestId = "req-single",
                commandType = "$context.order.Record",
                commitTime = 1_000L,
                events = singleEvents,
                scope = Scope.NONE,
                headers = headers,
            )
            (log.append(singleStream) is AppendOutcome.Committed).assert().isTrue()

            // Also cover appendAll (group appender path).
            val refBatch = type.ref("tenant-1", "o-batch")
            val batchStream = EventStreamRecord.of(
                ref = refBatch,
                version = 1,
                commandId = "cmd-batch",
                requestId = "req-batch",
                commandType = "$context.order.Record",
                commitTime = 2_000L,
                events = listOf(EventRecord.of("BatchRecorded", 1, payloads[0])),
                scope = Scope.NONE,
                headers = headers,
            )
            val batchOutcomes = log.appendAll(listOf(Append.of(batchStream)))
            (batchOutcomes.single() is AppendOutcome.Committed).assert().isTrue()

            // Aggregate read (the exact failing path reported in #9194).
            val loadedSingle = log.read(refSingle, 1).toList().single()
            loadedSingle.events.map { it.body }.assert().isEqualTo(payloads)
            loadedSingle.headers.assert().isEqualTo(headers)

            val loadedBatch = log.read(refBatch, 1).toList().single()
            loadedBatch.events.single().body.assert().isEqualTo(payloads[0])
            loadedBatch.headers.assert().isEqualTo(headers)

            // Tail read across partitions.
            val singlePartition = Partitioner.partitionOf(refSingle, PARTITIONS)
            val tailed = log.tail(singlePartition, null).first { it.stream.ref == refSingle }
            tailed.stream.events.map { it.body }.assert().isEqualTo(payloads)
            tailed.stream.headers.assert().isEqualTo(headers)

            // Event query storage.
            val storage = MongoEventQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
            val binding = checkNotNull(storage.binding(type))
            val schema = DefaultQueryModelSchemaProvider(
                QuerySchemaContext(QueryModelRef.Events(type)),
                emptyList(),
                binding.storage,
            ).schema()
            val filter = EqualFilter(QueryField("aggregateId"), WowJson.mapper.valueToTree(refSingle.id))
            val queried = binding.backend.list(
                QueryAdmission.Trusted.list(ListQuery(filter), schema),
            ).toList().single()
            val queriedBodies = buildList {
                queried.path("events").forEach { add(WowJson.mapper.writeValueAsString(it.path("body"))) }
            }
            queriedBodies.assert().isEqualTo(payloads)
        }

    @Test
    fun `snapshot save, load and snapshot queries round-trip DBRef-shaped state`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("dbref-snap")
        val type = AggregateType(context, "order")
        val snapshots = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
            .also { it.createCollection(type.name) }

        val refsAndStates = payloads.mapIndexed { index, state ->
            type.ref("tenant-1", "s-$index") to state
        }
        refsAndStates.forEach { (ref, state) ->
            snapshots.save(
                SnapshotRecord.of(
                    ref = ref,
                    version = 1,
                    schemaFingerprint = "fp-1",
                    state = state,
                    firstEventTime = 1_000L,
                    lastEventTime = 2_000L,
                ),
            ).written.assert().isTrue()

            val loaded = snapshots.load(ref)!!
            loaded.state.assert().isEqualTo(state)
        }

        val binding = checkNotNull(
            MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
                .binding(type)
        )
        val schema = DefaultQueryModelSchemaProvider(
            QuerySchemaContext(QueryModelRef.Snapshot(type)),
            emptyList(),
            binding.storage,
        ).schema()
        refsAndStates.forEach { (ref, state) ->
            val filter = EqualFilter(QueryField("aggregateId"), WowJson.mapper.valueToTree(ref.id))
            val queried = binding.backend.list(
                QueryAdmission.Trusted.list(ListQuery(filter), schema),
            ).toList().single()
            WowJson.mapper.writeValueAsString(queried.path("state")).assert().isEqualTo(state)
        }
    }

    private companion object {
        const val PARTITIONS = 4
    }
}
