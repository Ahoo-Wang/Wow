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

package me.ahoo.wow.elasticsearch.events

import co.elastic.clients.elasticsearch._types.Refresh
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Live Elasticsearch integration test of [ElasticsearchEventSink.startupRefusal] when the event log is restored to an
 * earlier backup while the Elasticsearch events index still holds later or diverged commits (#10329).
 */
class ElasticsearchEventSinkRestoreCheckIntegrationTest {
    private fun record(ref: AggregateRef, version: Int, commandId: String, commitTime: Long): StateEventRecord =
        StateEventRecord.of(
            ref = ref,
            version = version,
            commandId = commandId,
            requestId = "req-$commandId",
            commandType = "shop.order.Place",
            commitTime = commitTime,
            events = listOf(
                StateEventPayload.of("shop.order.Placed", 1, WowJson.mapper.readTree("""{"n":$version}""")),
            ),
            scope = Scope.NONE,
            appendId = "append-$commandId",
        )

    private fun checkpoints(
        held: Map<Pair<AggregateRef, Int>, Pair<String, Long>>,
        advanced: Boolean = true,
    ): SinkCheckpoints =
        object : SinkCheckpoints {
            override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced

            override suspend fun holds(ref: AggregateRef, version: Int, commandId: String, commitTime: Long): Boolean =
                held[ref to version] == (commandId to commitTime)
        }

    private fun sinkOf(
        type: AggregateType,
        ddl: Ddl,
        held: Map<Pair<AggregateRef, Int>, Pair<String, Long>>,
        refresh: Refresh? = null,
        advanced: Boolean = true,
        processor: String = ElasticsearchEventSinks.PROCESSOR,
        checkpoints: SinkCheckpoints = checkpoints(held, advanced),
    ) = ElasticsearchEventSink(
        client = ElasticsearchFixture.client,
        names = ElasticsearchFixture.names,
        type = type,
        ddl = ddl,
        refresh = refresh,
        processor = processor,
        sinkCheckpoints = checkpoints,
    )

    @Test
    fun `startupRefusal refuses an events index ahead of or diverged from the log under every ddl`(): Unit =
        runBlocking {
            val type = AggregateType(ElasticsearchFixture.newContext(), "order")
            val ref = type.ref("tenant", "order-1")
            val fullHistory = mapOf(
                (ref to 1) to ("cmd-1" to 1_000L),
                (ref to 2) to ("cmd-2" to 2_000L),
                (ref to 3) to ("cmd-3" to 3_000L),
            )
            val writer = sinkOf(type, Ddl.AUTO, fullHistory, Refresh.True, advanced = false)
            writer.prepare()
            writer.write(
                listOf(
                    record(ref, 1, "cmd-1", 1_000L),
                    record(ref, 2, "cmd-2", 2_000L),
                    record(ref, 3, "cmd-3", 3_000L),
                ),
            )
            ElasticsearchFixture.client.indices().refresh { it.index(writer.index) }.await()

            listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                sinkOf(type, ddl, fullHistory).startupRefusal().assert().isNull()
            }

            val restoredToV1 = mapOf((ref to 1) to ("cmd-1" to 1_000L))
            listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                val refusal = sinkOf(type, ddl, restoredToV1).startupRefusal()
                refusal.assert().isNotNull()
                refusal!!.assert().contains(writer.index)
                refusal.assert().contains(type.toString())
                refusal.assert().contains("$ref@3")
                refusal.assert().contains("delete the concrete index")
                refusal.assert().contains("sink.generation")
            }

            val divergedAtV3 = fullHistory + ((ref to 3) to ("cmd-3-diverged" to 3_000L))
            val divergedRefusal = sinkOf(type, Ddl.AUTO, divergedAtV3).startupRefusal()
            divergedRefusal.assert().isNotNull()
            divergedRefusal!!.assert().contains("$ref@3")
            divergedRefusal.assert().contains("sink.generation")
        }

    @Test
    fun `raising generation alone still refuses, prepare repeats undecided check, and deleting index allows rebuild`(): Unit =
        runBlocking {
            val type = AggregateType(ElasticsearchFixture.newContext(), "order")
            val ref = type.ref("tenant", "order-1")
            val fullHistory = mapOf(
                (ref to 1) to ("cmd-1" to 1_000L),
                (ref to 2) to ("cmd-2" to 2_000L),
                (ref to 3) to ("cmd-3" to 3_000L),
            )
            val writer = sinkOf(type, Ddl.AUTO, fullHistory, Refresh.True, advanced = false)
            writer.prepare()
            writer.write(
                listOf(
                    record(ref, 1, "cmd-1", 1_000L),
                    record(ref, 2, "cmd-2", 2_000L),
                    record(ref, 3, "cmd-3", 3_000L),
                ),
            )
            ElasticsearchFixture.client.indices().refresh { it.index(writer.index) }.await()

            val restoredToV1 = mapOf((ref to 1) to ("cmd-1" to 1_000L))
            listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                val gen2Refusal = sinkOf(
                    type,
                    ddl,
                    restoredToV1,
                    advanced = false,
                    processor = ElasticsearchEventSinks.processorOf(2),
                ).startupRefusal()
                gen2Refusal.assert().isNotNull()
                gen2Refusal!!.assert().contains("$ref@3")
            }

            val failingFirst = AtomicBoolean(true)
            val flakyCheckpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = true
                override suspend fun holds(
                    ref: AggregateRef,
                    version: Int,
                    commandId: String,
                    commitTime: Long,
                ): Boolean {
                    if (failingFirst.compareAndSet(true, false)) throw IllegalStateException("log unavailable")
                    return restoredToV1[ref to version] == (commandId to commitTime)
                }
            }
            val flakySink = sinkOf(type, Ddl.AUTO, restoredToV1, checkpoints = flakyCheckpoints)
            assertThrows<IllegalStateException> { flakySink.startupRefusal() }
            assertThrows<ElasticsearchEventsIndexAheadException> { flakySink.prepare() }
            assertThrows<ElasticsearchEventsIndexAheadException> { flakySink.prepare() }

            val concrete = ElasticsearchIndices.concreteOf(writer.index)
            ElasticsearchFixture.client.indices().delete { it.index(concrete) }.await()
            val rebuilt = sinkOf(
                type,
                Ddl.AUTO,
                restoredToV1,
                advanced = false,
                processor = ElasticsearchEventSinks.processorOf(2),
            )
            rebuilt.startupRefusal().assert().isNull()
            rebuilt.prepare()
            ElasticsearchFixture.client.indices().exists { it.index(concrete) }.await().value().assert().isTrue()
        }

    @Test
    fun `an index that never refreshes by itself is refused by its newest stream all the same`(): Unit = runBlocking {
        val type = AggregateType(ElasticsearchFixture.newContext(), "order")
        val ref = type.ref("tenant", "order-1")
        val fullHistory = mapOf(
            (ref to 1) to ("cmd-1" to 1_000L),
            (ref to 2) to ("cmd-2" to 2_000L),
            (ref to 3) to ("cmd-3" to 3_000L),
        )
        val writer = sinkOf(type, Ddl.AUTO, fullHistory, advanced = false)
        writer.prepare()
        ElasticsearchFixture.client.indices().putSettings { request ->
            request.index(writer.index).settings { settings -> settings.refreshInterval { it.time(NEVER) } }
        }.await()
        writer.write(listOf(record(ref, 1, "cmd-1", 1_000L)))
        ElasticsearchFixture.client.indices().refresh { it.index(writer.index) }.await()
        writer.write(listOf(record(ref, 2, "cmd-2", 2_000L), record(ref, 3, "cmd-3", 3_000L)))
        // 2 and 3 are written, and no search has seen them yet: the newest one it finds is 1, which the log holds.
        ElasticsearchFixture.client.count { it.index(writer.index) }.await().count().assert().isEqualTo(1L)

        val restoredToV1 = mapOf((ref to 1) to ("cmd-1" to 1_000L))
        sinkOf(type, Ddl.AUTO, restoredToV1).startupRefusal()!!.assert().contains("$ref@3")
        assertThrows<ElasticsearchEventsIndexAheadException> { sinkOf(type, Ddl.AUTO, restoredToV1).prepare() }
        sinkOf(type, Ddl.AUTO, fullHistory).startupRefusal().assert().isNull()
    }

    private companion object {
        /** The refresh interval of an index only a request refreshes. */
        const val NEVER = "-1"
    }
}
