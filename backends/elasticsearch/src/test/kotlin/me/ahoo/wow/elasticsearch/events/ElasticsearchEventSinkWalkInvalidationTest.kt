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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test

/**
 * [ElasticsearchEventSink]'s memory of an aggregate's last written attributes is invalidated when `stampAll` stamps
 * that stream or one before it on this node, whatever a write remembers meanwhile, and when a commit advances the claim
 * epoch (#7800).
 */
class ElasticsearchEventSinkWalkInvalidationTest {
    private val type = AggregateType("shop", "order")
    private val ref = type.ref("tenant", "o1")
    private val index = EventsIndexFake()
    private val sink = ElasticsearchEventSink(index.client, ElasticsearchNames("p"), type, Ddl.NONE, null)

    private fun access(department: String) =
        AccessValues.ofStream(mapOf("department" to department), Scope("alice"))

    private fun record(version: Int, department: String, epoch: Int = 1) = StateEventRecord.of(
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
        accessEpoch = epoch,
        appendId = "append-$version",
    )

    /** Another node's walk stamped the stream at [version] with [department] and [epoch]. */
    private fun walked(version: Int, department: String, epoch: Int) =
        index.put("6:tenant:o1@$version", ElasticsearchEventDocuments.document(record(version, department, epoch)))

    /** The streams stamped since the last call, by their ids. */
    private fun stamped(): List<String> = index.replaced().flatten().also { index.bulks.clear() }

    @Test
    fun `stampAll over the remembered head evicts memory so the next commit reads ES and stamps history`(): Unit =
        runBlocking {
            // 1. Sink writes o1@1 (sales) and remembers (1, sales, epoch=1).
            sink.write(listOf(record(1, "sales", epoch = 1)))
            // 2. Walk re-stamps o1@1 with eng (from=1 until=2 covers version 1).
            sink.stamp(AccessStamp(ref, access("eng"), asOf = 1, epoch = 1, from = 1, until = 2)).assert().isEqualTo(1)
            stamped()

            // 3. Commit o1@2 arrives with sales: must read o1@1 (eng) via mget and stamp o1@1 with sales.
            sink.write(listOf(record(2, "sales", epoch = 1)))
            index.looks().assert().containsExactly(listOf("6:tenant:o1@1"))
            stamped().assert().containsExactly("6:tenant:o1@1")
        }

    @Test
    fun `follow's own stamp of earlier versions leaves the latest version remembered without extra mget`(): Unit =
        runBlocking {
            sink.write(listOf(record(1, "sales", epoch = 1)))
            sink.write(listOf(record(2, "eng", epoch = 1)))
            stamped().assert().containsExactly("6:tenant:o1@1")

            // o1@3 keeps eng at epoch=1: last[o1]=(2, eng, epoch=1) was not evicted by follow's stamp of 1 until 2.
            sink.write(listOf(record(3, "eng", epoch = 1)))
            index.looks().assert().isEmpty()
            stamped().assert().isEmpty()
        }

    @Test
    fun `a commit at a higher claim epoch stamps history even when remembered attributes are equal`(): Unit =
        runBlocking {
            sink.write(listOf(record(1, "sales", epoch = 1)))
            // Another node's walk at epoch 2 stamped o1@1 with eng.
            walked(1, "eng", epoch = 2)

            // Commit o1@2 arrives at epoch 2 with sales: epoch comparison triggers stamping o1@1 without observeWalk.
            sink.write(listOf(record(2, "sales", epoch = 2)))
            stamped().assert().containsExactly("6:tenant:o1@1")
            val doc1 = index.documents.getValue("6:tenant:o1@1").source
            doc1.path("access").path("department").stringValue().assert().isEqualTo("sales")
            doc1.path("access_version").intValue().assert().isEqualTo(2)
            doc1.path("access_as_of_epoch").intValue().assert().isEqualTo(2)

            // Subsequent commit at the same epoch 2 with unchanged attributes hits memory cleanly.
            index.reads.clear()
            sink.write(listOf(record(3, "sales", epoch = 2)))
            index.looks().assert().isEmpty()
            stamped().assert().isEmpty()
        }

    @Test
    fun `replaying a lower-epoch record over a higher-epoch document keeps the higher epoch`(): Unit = runBlocking {
        walked(1, "eng", epoch = 2)
        sink.write(listOf(record(1, "sales", epoch = 1)))
        val doc1 = index.documents.getValue("6:tenant:o1@1").source
        doc1.path("access").path("department").stringValue().assert().isEqualTo("eng")
        doc1.path("access_as_of_epoch").intValue().assert().isEqualTo(2)
    }

    @Test
    fun `a stamp below the remembered head is not masked by it`(): Unit = runBlocking {
        sink.write(listOf(record(1, "sales", epoch = 1), record(2, "sales", epoch = 1)))
        // External walk stamps [1, 2) below the remembered head (2) with eng at epoch 1.
        sink.stamp(AccessStamp(ref, access("eng"), asOf = 1, epoch = 1, from = 1, until = 2)).assert().isEqualTo(1)
        stamped()

        // Next commit at version 3 (sales) must not trust remembered head (2, sales) and leave doc 1 as eng.
        sink.write(listOf(record(3, "sales", epoch = 1)))
        val doc1 = index.documents.getValue("6:tenant:o1@1").source
        doc1.path("access").path("department").stringValue().assert().isEqualTo("sales")
        doc1.path("access_version").intValue().assert().isEqualTo(3)
    }

    /** The department each document of [versions] holds. */
    private fun departments(versions: IntRange): List<String> = versions.map { version ->
        index.documents.getValue("6:tenant:o1@$version").source.path("access").path("department").stringValue()
    }

    @Test
    fun `a record written while a stamp runs does not mask what that stamp wrote`(): Unit = runBlocking {
        sink.write(listOf(record(1, "sales"), record(2, "sales")))
        // Between the walk's read and its write, 3 is written, and stamps the documents before it.
        index.afterRead = {
            index.afterRead = {}
            runBlocking { sink.write(listOf(record(3, "sales"))) }
        }
        sink.stamp(AccessStamp(ref, access("eng"), asOf = 3, epoch = 1, from = 1, until = 3)).assert().isEqualTo(2)
        departments(1..3).assert().containsExactly("eng", "eng", "sales")

        // 4 changes nothing against 3, and must not trust it: the walk wrote 1 and 2 after it.
        sink.write(listOf(record(4, "sales")))
        departments(1..4).assert().containsExactly("sales", "sales", "sales", "sales")
    }

    @Test
    fun `a stamp that is cut short is not masked by the remembered head either`(): Unit = runBlocking {
        sink.write(listOf(record(1, "sales"), record(2, "sales"), record(3, "sales")))
        index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == "6:tenant:o1@2" } }
        assertThrownBy<StorageUnavailableException> {
            runBlocking {
                sink.stamp(AccessStamp(ref, access("eng"), asOf = 3, epoch = 1, from = 1, until = 4))
            }
        }
        index.refusal = { null }
        departments(1..3).assert().containsExactly("eng", "sales", "sales")
        sink.write(listOf(record(4, "sales")))
        departments(1..4).assert().containsExactly("sales", "sales", "sales", "sales")
    }

    @Test
    fun `an older claim's stamp of the whole history is not masked by the later document it passed over`(): Unit =
        runBlocking {
            sink.write(listOf(record(1, "sales", epoch = 2), record(2, "sales", epoch = 2)))
            // It writes 1, whose version is older than its own, and not 2, which a later claim wrote.
            sink.stamp(AccessStamp(ref, access("eng"), asOf = 2, epoch = 1, from = 1, until = 3)).assert().isEqualTo(1)
            departments(1..2).assert().containsExactly("eng", "sales")
            sink.write(listOf(record(3, "sales", epoch = 2)))
            departments(1..3).assert().containsExactly("sales", "sales", "sales")
        }

    @Test
    fun `a stamp above the remembered head leaves it remembered`(): Unit = runBlocking {
        sink.write(listOf(record(1, "sales"), record(2, "sales")))
        sink.stamp(AccessStamp(ref, access("eng"), asOf = 4, epoch = 1, from = 3, until = 5)).assert().isEqualTo(0)
        index.reads.clear()
        sink.write(listOf(record(3, "sales")))
        index.reads.assert().isEmpty()
    }
}
