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
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/**
 * A stamp of the events index reads whole documents and writes them back guarded: what it sends, and what it does with
 * a document that another write changed, that a copy behind its primary lacks, or that does not fit in memory.
 */
class ElasticsearchEventSinkStampTest {
    private val type = AggregateType("shop", "order")
    private val ref = type.ref("tenant", "o1")
    private val index = EventsIndexFake()
    private val sink = sink()

    private fun sink(maxBatch: Int = ElasticsearchEventSink.DEFAULT_MAX_BATCH) =
        ElasticsearchEventSink(index.client, ElasticsearchNames("p"), type, Ddl.NONE, null, maxBatch = maxBatch)

    private fun access(department: String) =
        AccessValues.ofStream(mapOf("department" to department), Scope("alice"))

    private fun record(version: Int, department: String) = StateEventRecord.of(
        ref,
        version,
        commandId = "c-$version",
        requestId = "r-$version",
        commandType = "shop.order.Edit",
        commitTime = 1_000L + version,
        events = listOf(StateEventPayload.of("shop.order.Edited", 1, WowJson.mapper.readTree("""{"amount":1.10}"""))),
        scope = Scope("alice"),
        access = access(department),
        accessVersion = version,
    )

    private fun id(version: Int) = "6:tenant:o1@$version"

    /** The index holds the streams of [versions], each stamped with [department] by its own commit. */
    private fun hold(versions: IntRange, department: String = "sales") {
        versions.forEach { index.put(id(it), ElasticsearchEventDocuments.document(record(it, department))) }
    }

    /** The department and the version of the attributes each document of [versions] holds. */
    private fun departments(versions: IntRange): List<Pair<String, Int>> = versions.map { version ->
        val source = index.documents.getValue(id(version)).source
        source.path("access").path("department").stringValue() to source.path("access_version").intValue()
    }

    private suspend fun stamp(department: String, asOf: Int, until: Int, sink: ElasticsearchEventSink = this.sink) =
        sink.stamp(ref, access(department), asOf, from = 1, until = until)

    @Test
    fun `a stamp writes back what it read whole by its id, guarded, at most a write's batch at a time`(): Unit =
        runBlocking {
            hold(1..2)
            hold(3..3, "eng")
            hold(4..4)
            val read = (1..4).map { index.documents.getValue(id(it)) }
            // 3 holds the stamp's attributes as of its version already.
            stamp("eng", asOf = 3, until = 5, sink(maxBatch = 2)).assert().isEqualTo(2)
            departments(1..4).assert().containsExactly("eng" to 3, "eng" to 3, "eng" to 3, "sales" to 4)
            index.wholeReads().assert().containsExactly(listOf(id(1), id(2)), listOf(id(3)), listOf(id(4)))
            val written = index.bulks.single()
            written.refresh().assert().isNull()
            written.requireAlias().assert().isEqualTo(true)
            written.operations().map { it.index<ObjectNode>() }.forEachIndexed { at, write ->
                write.id().assert().isEqualTo(id(at + 1))
                write.ifSeqNo().assert().isEqualTo(read[at].seqNo)
                write.ifPrimaryTerm().assert().isEqualTo(1L)
                val document = write.document()
                document.path("access_present").propertyNames().toList().assert().containsExactly("owner", "department")
                document.path("events").assert().isEqualTo(read[at].source.path("events"))
                document.propertyNames().toList().assert().isEqualTo(read[at].source.propertyNames().toList())
            }
        }

    @Test
    fun `a stamp holds at most 200 whole documents at a time`(): Unit = runBlocking {
        hold(1..402)
        stamp("eng", asOf = 403, until = 403).assert().isEqualTo(402)
        index.wholeReads().map { it.size }.assert().containsExactly(200, 200, 1, 1)
    }

    @Test
    fun `an empty stamp sends nothing`(): Unit = runBlocking {
        sink.stamp(ref, access("eng"), asOf = 3, from = 3, until = 3).assert().isEqualTo(0)
        sink.stampAll(emptyList()).assert().isEqualTo(0)
        index.reads.assert().isEmpty()
        index.bulks.assert().isEmpty()
    }

    @Test
    fun `the last document is written once every earlier one holds the stamp, so a change cut short is stamped again`(): Unit =
        runBlocking {
            hold(1..4)
            index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(2) } }
            val change = listOf(record(5, "eng"))
            assertThrownBy<StorageUnavailableException> { runBlocking { sink.write(change) } }
                .hasMessageContaining("1 of 3 access stamps")
            departments(1..4).assert().containsExactly("eng" to 5, "sales" to 2, "eng" to 5, "sales" to 4)
            index.refusal = { null }
            // Another node's Sink, which remembers nothing, is handed the same record.
            sink().write(change)
            departments(1..5).assert().containsExactly(*Array(5) { "eng" to 5 })
        }

    @Test
    fun `stamps of one aggregate are written one after another, the next only once the one before holds`(): Unit =
        runBlocking {
            hold(1..3)
            index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(2) } }
            val stamps = listOf(AccessStamp(ref, access("eng"), 4, 1, 3), AccessStamp(ref, access("eng"), 4, 3, 4))
            assertThrownBy<StorageUnavailableException> { runBlocking { sink.stampAll(stamps) } }
            departments(1..3).assert().containsExactly("eng" to 4, "sales" to 2, "sales" to 3)
            index.refusal = { null }
            sink.stampAll(stamps).assert().isEqualTo(2)
            departments(1..3).assert().containsExactly("eng" to 4, "eng" to 4, "eng" to 4)
        }

    @Test
    fun `stamps of distinct streams share their requests, the last document of each in the second`(): Unit =
        runBlocking {
            hold(1..3)
            val other = type.ref("tenant", "o2")
            (1..2).forEach { version ->
                index.put("6:tenant:o2@$version", ElasticsearchEventDocuments.document(record(version, "sales")))
            }
            sink.stampAll(
                listOf(AccessStamp(ref, access("eng"), 4, 1, 4), AccessStamp(other, access("eng"), 3, 1, 3)),
            ).assert().isEqualTo(5)
            index.replaced().assert().containsExactly(
                listOf(id(1), id(2), "6:tenant:o2@1"),
                listOf(id(3), "6:tenant:o2@2"),
            )
        }

    @Test
    fun `a document another write changed meanwhile is read and decided again`(): Unit = runBlocking {
        hold(1..3)
        index.afterRead = {
            index.afterRead = {}
            // A later stamp got to the first, an earlier one to the second.
            index.put(id(1), ElasticsearchEventDocuments.document(record(1, "ops")).apply { put("access_version", 9) })
            index.put(id(2), ElasticsearchEventDocuments.document(record(2, "hr")))
        }
        stamp("eng", asOf = 4, until = 4).assert().isEqualTo(2)
        departments(1..3).assert().containsExactly("ops" to 9, "eng" to 4, "eng" to 4)
    }

    @Test
    fun `a document that keeps changing under a stamp fails it as retryable`() {
        hold(1..1)
        index.afterRead = { hold(1..1) }
        assertThrownBy<StorageUnavailableException> { runBlocking { stamp("eng", asOf = 2, until = 2) } }
            .hasMessageContaining("1 documents of [p_wow_events__shop__order]")
            .hasMessageContaining(id(1))
        index.wholeReads().assert().hasSize(6)
    }

    @Test
    fun `a document the copy that was read lacks is stamped when its primary holds it`(): Unit = runBlocking {
        hold(1..3)
        index.behind = { id -> id == id(2) }
        index.afterRead = { index.behind = { false } }
        // 4 is held by none: not written yet, passed over.
        stamp("eng", asOf = 5, until = 5).assert().isEqualTo(3)
        departments(1..3).assert().containsExactly("eng" to 5, "eng" to 5, "eng" to 5)
        index.documents.keys.assert().doesNotContain(id(4))
        // A copy that stays behind fails the stamp instead of leaving the document out.
        index.afterRead = {}
        index.behind = { id -> id == id(2) }
        assertThrownBy<StorageUnavailableException> { runBlocking { stamp("ops", asOf = 6, until = 5) } }
            .hasMessageContaining(id(2))
    }

    @Test
    fun `documents too large to be read together are read fewer at a time`(): Unit = runBlocking {
        hold(1..21)
        index.fits = 5
        stamp("eng", asOf = 22, until = 22).assert().isEqualTo(21)
        departments(1..21).assert().containsExactly(*Array(21) { "eng" to 22 })
        index.wholeReads().maxOf { if (it.size > index.fits) 0 else it.size }.assert().isEqualTo(2)
    }

    @Test
    fun `a stamp the cluster rejects fails as busy, naming no value`() {
        hold(1..2)
        index.refusal = { 429 to "es_rejected_execution_exception" }
        assertThrownBy<StorageBusyException> { runBlocking { stamp("eng", asOf = 2, until = 2) } }
            .hasMessageContaining("1 of 1 access stamps")
            .hasMessageContaining("es_rejected_execution_exception")
            .hasMessageNotContaining("4111")
        // Beside a document another write changed, which would be read again.
        hold(3..3)
        index.refusal = { id -> (429 to "es_rejected_execution_exception").takeIf { id == id(2) } }
        index.afterRead = { hold(1..1) }
        assertThrownBy<StorageBusyException> { runBlocking { stamp("eng", asOf = 4, until = 4) } }
            .hasMessageContaining("1 of 2 access stamps")
    }

    @Test
    fun `a document that cannot be read fails the stamp by its type, naming no value`() {
        hold(1..2)
        index.unreadable = { id -> "no_shard_available_action_exception".takeIf { id == id(1) } }
        assertThrownBy<StorageUnavailableException> { runBlocking { stamp("eng", asOf = 3, until = 3) } }
            .hasMessageContaining("$ref at version 1: no_shard_available_action_exception")
            .hasMessageNotContaining("4111")
        index.bulks.assert().isEmpty()
    }

    @Test
    fun `a stamp through a missing alias fails naming it, its documents not passed over as missing`() {
        hold(1..1)
        val missing = "[p_wow_events__shop__order] does not exist"
        index.unreadable = { "index_not_found_exception" }
        assertThrownBy<IllegalStateException> { runBlocking { stamp("eng", asOf = 2, until = 2) } }
            .hasMessageContaining(missing)
        // Deleted between the read and the write.
        index.unreadable = { null }
        index.refusal = { 404 to "index_not_found_exception" }
        assertThrownBy<IllegalStateException> { runBlocking { stamp("eng", asOf = 2, until = 2) } }
            .hasMessageContaining(missing)
    }
}
