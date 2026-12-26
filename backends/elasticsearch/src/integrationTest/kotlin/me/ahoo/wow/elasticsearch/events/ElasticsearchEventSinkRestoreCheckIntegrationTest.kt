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
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test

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
    ) = ElasticsearchEventSink(
        client = ElasticsearchFixture.client,
        names = ElasticsearchFixture.names,
        type = type,
        ddl = ddl,
        refresh = refresh,
        sinkCheckpoints = checkpoints(held, advanced),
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
}
