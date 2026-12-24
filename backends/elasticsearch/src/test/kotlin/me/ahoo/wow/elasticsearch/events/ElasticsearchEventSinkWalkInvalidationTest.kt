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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test

/**
 * [ElasticsearchEventSink]'s memory of an aggregate's last written attributes is invalidated when a walk re-stamps
 * that stream (on this node via `stampAll` or across nodes via `observeWalk` / `forget`) (#7800).
 */
class ElasticsearchEventSinkWalkInvalidationTest {
    private val type = AggregateType("shop", "order")
    private val ref = type.ref("tenant", "o1")
    private val index = EventsIndexFake()
    private val sink = ElasticsearchEventSink(index.client, ElasticsearchNames("p"), type, Ddl.NONE, null)

    private fun access(department: String) =
        AccessValues.ofStream(mapOf("department" to department), Scope("alice"))

    private fun record(version: Int, department: String) = StateEventRecord.of(
        ref,
        version,
        commandId = "c-$version",
        requestId = "r-$version",
        commandType = "shop.order.Edit",
        commitTime = 1_000L + version,
        events = listOf(StateEventPayload.of("shop.order.Edited", 1, WowJson.mapper.createObjectNode())),
        scope = Scope("alice"),
        access = access(department),
        accessVersion = version,
    )

    /** Another node's walk stamped the stream at [version] with [department]. */
    private fun walked(version: Int, department: String) =
        index.put("6:tenant:o1@$version", ElasticsearchEventDocuments.document(record(version, department)))

    /** The streams stamped since the last call, by their ids. */
    private fun stamped(): List<String> = index.replaced().flatten().also { index.bulks.clear() }

    @Test
    fun `stampAll over the remembered head evicts memory so the next commit reads ES and stamps history`(): Unit =
        runBlocking {
            // 1. Sink writes o1@1 (sales) and remembers (1, sales).
            sink.write(listOf(record(1, "sales")))
            // 2. Walk re-stamps o1@1 with eng (from=1 until=2 covers version 1).
            sink.stamp(ref, access("eng"), asOf = 1, from = 1, until = 2).assert().isEqualTo(1)
            stamped()

            // 3. Commit o1@2 arrives with sales: must read o1@1 (eng) via mget and stamp o1@1 with sales.
            sink.write(listOf(record(2, "sales")))
            index.looks().assert().containsExactly(listOf("6:tenant:o1@1"))
            stamped().assert().containsExactly("6:tenant:o1@1")
        }

    @Test
    fun `follow's own stamp of earlier versions leaves the latest version remembered without extra mget`(): Unit =
        runBlocking {
            sink.write(listOf(record(1, "sales")))
            sink.write(listOf(record(2, "eng")))
            stamped().assert().containsExactly("6:tenant:o1@1")

            // o1@3 keeps eng: last[o1]=(2, eng) was not overwritten by follow's stamp of 1 until 2.
            sink.write(listOf(record(3, "eng")))
            index.looks().assert().isEmpty()
            stamped().assert().isEmpty()
        }

    @Test
    fun `while a walk is pending, follow bypasses and does not populate memory`(): Unit = runBlocking {
        var pending = true
        sink.write(listOf(record(1, "sales")))
        sink.observeWalk { pending }
        walked(1, "eng")

        // While pending, o1@2 bypasses memory, reads eng via mget, and stamps o1@1 with sales.
        sink.write(listOf(record(2, "sales")))
        index.looks().assert().hasSize(1)
        stamped().assert().containsExactly("6:tenant:o1@1")

        // Even once pending flips false, o1@2 was not cached while pending, so o1@3 still reads ES once.
        pending = false
        walked(1, "eng")
        walked(2, "eng")
        sink.write(listOf(record(3, "sales")))
        index.looks().assert().hasSize(2)
        stamped().assert().containsExactly("6:tenant:o1@1", "6:tenant:o1@2")
    }

    @Test
    fun `forget clears memory for matching type only so another node's walk invalidates cached head`(): Unit =
        runBlocking {
            var pending = false
            sink.observeWalk { pending }
            sink.write(listOf(record(1, "sales")))
            // Another type's forget leaves this sink's memory intact.
            sink.forget(AggregateType("shop", "cart"))
            sink.write(listOf(record(2, "sales")))
            index.looks().assert().isEmpty()

            // Forgetting this sink's type evicts (2, sales); next commit reads eng via mget and stamps 1..2.
            walked(1, "eng")
            walked(2, "eng")
            sink.forget(type)
            sink.write(listOf(record(3, "sales")))
            index.looks().assert().containsExactly(listOf("6:tenant:o1@2"))
            stamped().assert().containsExactly("6:tenant:o1@1", "6:tenant:o1@2")
        }
}
