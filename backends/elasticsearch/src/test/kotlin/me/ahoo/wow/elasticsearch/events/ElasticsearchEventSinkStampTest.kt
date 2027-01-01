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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.ElasticsearchBulk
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

    private fun sink(
        maxBatch: Int = ElasticsearchEventSink.DEFAULT_MAX_BATCH,
        capacity: Int = ElasticsearchEventSink.DEFAULT_CAPACITY,
        maxBulkBytes: Int = ElasticsearchBulk.DEFAULT_MAX_BYTES,
    ) = ElasticsearchEventSink(
        index.client,
        ElasticsearchNames("p"),
        type,
        Ddl.NONE,
        null,
        capacity = capacity,
        maxBatch = maxBatch,
        maxBulkBytes = maxBulkBytes,
    )

    private fun access(department: String) =
        AccessValues.ofStream(mapOf("department" to department), Scope("alice"))

    private fun record(
        version: Int,
        department: String?,
        asOf: Int = version,
        epoch: Int = 0,
        ref: AggregateRef = this.ref,
    ) = StateEventRecord.of(
        ref,
        version,
        commandId = "c-$version",
        requestId = "r-$version",
        commandType = "shop.order.Edit",
        commitTime = 1_000L + version,
        events = listOf(StateEventPayload.of("shop.order.Edited", 1, WowJson.mapper.readTree("""{"amount":1.10}"""))),
        scope = Scope("alice"),
        access = department?.let(::access),
        accessVersion = asOf.takeIf { department != null },
        accessEpoch = epoch,
        appendId = "append-$version",
    )

    private fun id(version: Int) = "6:tenant:o1@$version"

    /** Every write of a document that is there already is refused, so a write stops once its records are created. */
    private fun refuseStamps() {
        index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id in index.documents } }
    }

    /** The index holds the streams of [versions], each stamped with [department] by its own commit. */
    private fun hold(versions: IntRange, department: String = "sales") {
        versions.forEach { index.put(id(it), ElasticsearchEventDocuments.document(record(it, department))) }
    }

    /** The department and the version of the attributes each document of [versions] holds. */
    private fun departments(versions: IntRange): List<Pair<String, Int>> = versions.map { version ->
        val source = index.documents.getValue(id(version)).source
        source.path("access").path("department").stringValue() to source.path("access_version").intValue()
    }

    private suspend fun stamp(
        department: String,
        asOf: Int,
        until: Int,
        sink: ElasticsearchEventSink = this.sink,
        epoch: Int = 0,
    ) = sink.stamp(AccessStamp(ref, access(department), asOf, epoch, from = 1, until = until))

    /** The department, version, and claim epoch of the attributes each document of [versions] holds. */
    private fun stamped(versions: IntRange): List<Triple<String, Int, Int>> = versions.map { version ->
        val source = index.documents.getValue(id(version)).source
        Triple(
            source.path("access").path("department").stringValue(),
            source.path("access_version").intValue(),
            source.path("access_as_of_epoch").intValue(),
        )
    }

    @Test
    fun `a stamp writes back what it read whole by its id, guarded, at most a write's batch at a time`(): Unit =
        runBlocking {
            hold(1..2)
            hold(3..3, "eng")
            hold(4..4)
            val read = (1..2).associateWith { index.documents.getValue(id(it)) }
            // 3 holds the stamp's attributes as of its version already.
            stamp("eng", asOf = 3, until = 5, sink(maxBatch = 2)).assert().isEqualTo(2)
            departments(1..4).assert().containsExactly("eng" to 3, "eng" to 3, "eng" to 3, "sales" to 4)
            // From the last version down, and the last that owes the stamp again once the others are written.
            index.wholeReads().assert().containsExactly(listOf(id(4), id(3)), listOf(id(2), id(1)), listOf(id(2)))
            index.replaced().assert().containsExactly(listOf(id(1)), listOf(id(2)))
            index.bulks.assert().hasSize(2)
            index.bulks.zip(1..2).forEach { (request, version) ->
                request.refresh().assert().isNull()
                request.requireAlias().assert().isEqualTo(true)
                val write = request.operations().single().index<ObjectNode>()
                val held = read.getValue(version)
                write.ifSeqNo().assert().isEqualTo(held.seqNo)
                write.ifPrimaryTerm().assert().isEqualTo(1L)
                val document = write.document()
                document.path("access_present").propertyNames().toList().assert().containsExactly("owner", "department")
                document.path("events").assert().isEqualTo(held.source.path("events"))
                document.propertyNames().toList().assert().isEqualTo(held.source.propertyNames().toList())
            }
        }

    @Test
    fun `a stamp holds at most 200 whole documents at a time`(): Unit = runBlocking {
        hold(1..402)
        stamp("eng", asOf = 403, until = 403).assert().isEqualTo(402)
        index.wholeReads().map { it.size }.assert().containsExactly(200, 200, 2, 1)
    }

    @Test
    fun `an empty stamp sends nothing`(): Unit = runBlocking {
        sink.stamp(AccessStamp(ref, access("eng"), asOf = 3, epoch = 0, from = 3, until = 3)).assert().isEqualTo(0)
        sink.stampAll(emptyList()).assert().isEqualTo(0)
        index.reads.assert().isEmpty()
        index.bulks.assert().isEmpty()
    }

    @Test
    fun `the last document is written once every earlier one holds the stamp, so a change cut short is stamped again`(): Unit =
        runBlocking {
            // The same record is handed to the same Sink, or to another node's, which remembers nothing.
            listOf(sink, sink()).forEach { again ->
                index.documents.clear()
                hold(1..4)
                index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(2) } }
                val change = listOf(record(5, "eng"))
                assertThrownBy<StorageUnavailableException> { runBlocking { sink.write(change) } }
                    .hasMessageContaining("1 of 3 access stamps")
                departments(1..4).assert().containsExactly("eng" to 5, "sales" to 2, "eng" to 5, "sales" to 4)
                index.refusal = { null }
                again.write(change)
                departments(1..5).assert().containsExactly(*Array(5) { "eng" to 5 })
            }
        }

    @Test
    fun `a stamp cut short is written whole when its record is read again with the attributes of a later version`(): Unit =
        runBlocking {
            hold(1..4)
            index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(4) } }
            assertThrownBy<StorageUnavailableException> { runBlocking { sink.write(listOf(record(5, "eng"))) } }
            departments(1..5).assert()
                .containsExactly("eng" to 5, "eng" to 5, "eng" to 5, "sales" to 4, "eng" to 5)
            index.refusal = { null }
            // Commit 6 went back to sales, and the log is stamped as of it before another node reads 5 again.
            val again = sink()
            again.write(listOf(record(5, "sales", asOf = 6)))
            departments(1..5).assert().containsExactly(*Array(5) { "sales" to 6 })
            again.write(listOf(record(6, "sales"), record(7, "sales")))
            departments(1..7).assert().containsExactly(*Array(6) { "sales" to 6 }, "sales" to 7)
        }

    @Test
    fun `a record read again with the attributes of a later version stamps its own document too`(): Unit =
        runBlocking {
            hold(1..4)
            sink.write(listOf(record(5, "eng")))
            departments(1..5).assert().containsExactly(*Array(5) { "eng" to 5 })
            val again = sink()
            again.write(listOf(record(5, "ops", asOf = 6), record(6, "ops")))
            departments(1..6).assert().containsExactly(*Array(6) { "ops" to 6 })
            // The first document of an aggregate, which has none before it, as any other.
            sink().write(listOf(record(1, "hr", asOf = 7)))
            departments(1..1).assert().containsExactly("hr" to 7)
        }

    @Test
    fun `a record read again stamps its own document when that one holds no attributes`(): Unit = runBlocking {
        // First read before the log was stamped.
        sink().write(listOf(record(1, null)))
        sink.write(listOf(record(1, "sales")))
        sink.write(listOf(record(2, "sales")))
        departments(1..2).assert().containsExactly("sales" to 1, "sales" to 2)
        // One that holds others of the same version keeps them.
        index.put(id(1), ElasticsearchEventDocuments.document(record(1, "ops")))
        sink().write(listOf(record(1, "sales")))
        departments(1..1).assert().containsExactly("ops" to 1)
    }

    @Test
    fun `a record read again stamps its own document also when those before it hold the later version`(): Unit =
        runBlocking {
            hold(1..5)
            index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(2) } }
            val change = record(6, "ops")
            assertThrownBy<StorageUnavailableException> { runBlocking { sink.write(listOf(change)) } }
            departments(1..6).assert()
                .containsExactly("ops" to 6, "sales" to 2, "ops" to 6, "ops" to 6, "sales" to 5, "ops" to 6)
            index.refusal = { null }
            // 4, the one before it, tells nothing of 2: its own document does.
            sink().write(listOf(record(5, "ops", asOf = 6), change))
            departments(1..6).assert().containsExactly(*Array(6) { "ops" to 6 })
        }

    @Test
    fun `a stamp cut short is written whole when its record is read again with the same attributes of a later version`(): Unit =
        runBlocking {
            hold(1..4)
            index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(2) } }
            // Commit 6 changed the attributes, and the log was stamped before 5 was read first.
            val record = record(5, "eng", asOf = 6)
            assertThrownBy<StorageUnavailableException> { runBlocking { sink.write(listOf(record)) } }
            departments(1..5).assert()
                .containsExactly("eng" to 6, "sales" to 2, "eng" to 6, "sales" to 4, "eng" to 6)
            index.refusal = { null }
            sink().write(listOf(record))
            departments(1..5).assert().containsExactly(*Array(5) { "eng" to 6 })
        }

    @Test
    fun `a record takes the later version's attributes its document holds, and stamps them over those before it`(): Unit =
        runBlocking {
            val sink = sink()
            sink.write((1..2).map { record(it, "sales") })
            // Another Sink read 3 once the log was stamped as of 5, and stopped as it had created its document.
            refuseStamps()
            assertThrownBy<StorageUnavailableException> {
                runBlocking { sink().write(listOf(record(3, "eng", asOf = 5))) }
            }
            index.refusal = { null }
            departments(1..3).assert().containsExactly("sales" to 1, "sales" to 2, "eng" to 5)
            sink.write(listOf(record(3, "sales")))
            departments(1..3).assert().containsExactly(*Array(3) { "eng" to 5 })
            // It remembers what the document holds: the commits up to 5 have nothing to look at or to stamp.
            index.reads.clear()
            sink.write(listOf(record(4, "eng", asOf = 5)))
            sink.write(listOf(record(5, "eng")))
            departments(1..5).assert().containsExactly(*Array(5) { "eng" to 5 })
            index.reads.assert().isEmpty()
        }

    @Test
    fun `of the records read again in one write the attributes of the latest version are stamped`(): Unit = runBlocking {
        hold(1..5)
        // The log was stamped as of 7, and its first streams as of 9 as well when they were read.
        sink.write(listOf(record(4, "eng", asOf = 9), record(5, "ops", asOf = 7)))
        departments(1..5).assert().containsExactly(*Array(5) { "eng" to 9 })
    }

    @Test
    fun `a record whose document the copy that was read lacks is retried, nothing stamped by it before`(): Unit =
        runBlocking {
            hold(1..2)
            // Another Sink created 3 with the attributes of a later version, and stopped before it stamped them.
            index.put(id(3), ElasticsearchEventDocuments.document(record(3, "eng", asOf = 5)))
            // The copy lags behind for the look at 3, and has caught up by a read of whole documents.
            index.behind = { id -> id == id(3) && index.wholeReads().isEmpty() }
            val again = listOf(record(3, "sales"))
            assertThrownBy<StorageUnavailableException> { runBlocking { sink.write(again) } }
                .hasMessageContaining(id(3))
                .hasMessageContaining("[p_wow_events__shop__order]")
            index.wholeReads().assert().isEmpty()

            index.behind = { false }
            sink.write(again)
            departments(1..3).assert().containsExactly(*Array(3) { "eng" to 5 })
        }

    @Test
    fun `a change stamps every document also when a walk stamped the last of them before`(): Unit = runBlocking {
        val sink = sink()
        sink.write(listOf(record(1, "sales")))
        // The walk stamps the log and the index as of 5, two streams at a time, 2 to 4 written in between.
        sink.stamp(AccessStamp(ref, access("eng"), asOf = 5, epoch = 1, from = 1, until = 3)).assert().isEqualTo(1)
        sink.write((2..4).map { record(it, "sales") })
        sink.stamp(AccessStamp(ref, access("eng"), asOf = 5, epoch = 1, from = 3, until = 5)).assert().isEqualTo(2)
        sink.write(listOf(record(5, "eng", epoch = 1)))
        departments(1..5).assert().containsExactly(*Array(5) { "eng" to 5 })
    }

    @Test
    fun `a change stamps every document also when a walk stamped the last of them as of a commit after it`(): Unit =
        runBlocking {
            // As of 5, which kept the attributes 4 changed; and as of 6, a commit that has no document.
            listOf(5 to listOf(record(4, "eng"), record(5, "eng")), 6 to listOf(record(4, "eng", asOf = 6)))
                .forEach { (head, records) ->
                    index.documents.clear()
                    hold(1..1)
                    sink().stamp(AccessStamp(ref, access("eng"), asOf = head, epoch = 0, from = 1, until = 3))
                    hold(2..3)
                    sink().stamp(AccessStamp(ref, access("eng"), asOf = head, epoch = 0, from = 3, until = head + 1))
                    val sink = sink()
                    records.forEach { sink.write(listOf(it)) }
                    departments(1..3).map { it.first }.assert().containsExactly("eng", "eng", "eng")
                }
        }

    @Test
    fun `the last document the index holds is written once the others are, whatever a stamp reaches past it`(): Unit =
        runBlocking {
            hold(1..3)
            index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(2) } }
            assertThrownBy<StorageUnavailableException> { runBlocking { stamp("eng", asOf = 5, until = 6) } }
            departments(1..3).assert().containsExactly("eng" to 5, "sales" to 2, "sales" to 3)
            index.refusal = { null }
            // So the records after it find the stamp cut short, also those read once the log was stamped.
            sink.write(listOf(record(4, "eng", asOf = 5), record(5, "eng")))
            departments(1..5).assert().containsExactly(*Array(5) { "eng" to 5 })
        }

    @Test
    fun `a record of a later version stamps the documents that hold an earlier one's, equal attributes among them`(): Unit =
        runBlocking {
            hold(1..2)
            sink.write(listOf(record(3, "sales")))
            // Another node stamped the index as of 5, ahead of this Sink, which remembers 3 as it wrote it.
            stamp("eng", asOf = 5, until = 6, sink()).assert().isEqualTo(3)
            sink.write(listOf(record(4, "sales", asOf = 6)))
            departments(1..4).assert().containsExactly(*Array(4) { "sales" to 6 })
            // A stamp ahead that was cut short.
            index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(2) } }
            assertThrownBy<StorageUnavailableException> { runBlocking { stamp("ops", asOf = 7, until = 8, sink()) } }
            index.refusal = { null }
            sink().write(listOf(record(5, "sales", asOf = 8)))
            departments(1..5).assert().containsExactly(*Array(5) { "sales" to 8 })
        }

    @Test
    fun `a write stamps each aggregate by what its own documents hold`(): Unit = runBlocking {
        val other = type.ref("tenant", "o2")
        hold(1..3)
        index.put("6:tenant:o2@1", ElasticsearchEventDocuments.document(record(1, "hr", ref = other)))
        index.put("6:tenant:o2@2", ElasticsearchEventDocuments.document(record(2, "hr", ref = other)))
        // One is read again as of a later version, the other's commit changed its attributes.
        sink.write(listOf(record(3, "ops", asOf = 4), record(3, "eng", ref = other)))
        departments(1..3).assert().containsExactly(*Array(3) { "ops" to 4 })
        index.replaced().assert().containsExactly(
            listOf(id(2), id(1), "6:tenant:o2@1"),
            listOf(id(3), "6:tenant:o2@2"),
        )
    }

    @Test
    fun `a stamp cut short before a version without a document is written whole from any record read again`(): Unit =
        runBlocking {
            // The commit of 5 had no event to write.
            hold(1..4)
            index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(2) } }
            val change = record(6, "eng")
            assertThrownBy<StorageUnavailableException> { runBlocking { sink.write(listOf(change)) } }
            index.refusal = { null }
            sink().write(listOf(record(4, "eng", asOf = 6), change))
            departments(1..4).assert().containsExactly(*Array(4) { "eng" to 6 })
        }

    @Test
    fun `the last document that owes a stamp is written after the others, also before one that holds it already`(): Unit =
        runBlocking {
            hold(1..3)
            hold(4..4, "eng")
            index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(1) } }
            assertThrownBy<StorageUnavailableException> { runBlocking { stamp("eng", asOf = 4, until = 5) } }
            departments(1..4).assert().containsExactly("sales" to 1, "eng" to 4, "sales" to 3, "eng" to 4)
            index.refusal = { null }
            // So the record at 4 finds it cut short.
            sink().write(listOf(record(4, "eng")))
            departments(1..4).assert().containsExactly(*Array(4) { "eng" to 4 })
        }

    @Test
    fun `the last document is written after the others also when the copy that was read lacks it`(): Unit = runBlocking {
        hold(1..3)
        index.behind = { id -> id == id(3) }
        index.afterRead = { index.behind = { false } }
        stamp("eng", asOf = 4, until = 4).assert().isEqualTo(3)
        index.replaced().assert().containsExactly(listOf(id(1)), listOf(id(2)), listOf(id(3)))
    }

    @Test
    fun `a replay of records of one version into an index sends one request a write`(): Unit = runBlocking {
        val replay = sink()
        (1..9).map { record(it, "sales", asOf = 9) }.chunked(3).forEach { replay.write(it) }
        departments(1..9).assert().containsExactly(*Array(9) { "sales" to 9 })
        index.bulks.assert().hasSize(3)
        index.reads.assert().isEmpty()
    }

    @Test
    fun `a replay over the documents an index holds looks at them once a write, and stamps nothing`(): Unit =
        runBlocking {
            val held = (1..9).map { record(it, "sales", asOf = 9) }
            held.forEach { index.put(id(it.version), ElasticsearchEventDocuments.document(it)) }
            val replay = sink()
            // Resumed past the first: the stream before it is among those it looks at.
            held.drop(1).chunked(4).forEach { replay.write(it) }
            index.bulks.assert().hasSize(2)
            index.looks().assert().containsExactly((1..5).map(::id), (6..9).map(::id))
            index.wholeReads().assert().isEmpty()
            index.replaced().assert().isEmpty()
        }

    @Test
    fun `a replay over documents of their own version looks at them once a write, and stamps nothing`(): Unit = runBlocking {
        hold(1..6)
        val replay = sink()
        (1..6).map { record(it, "sales") }.chunked(3).forEach { replay.write(it) }
        index.bulks.assert().hasSize(2)
        index.looks().assert().containsExactly((1..3).map(::id), (4..6).map(::id))
        index.wholeReads().assert().isEmpty()
    }

    @Test
    fun `a replay into an index looks at one document of a stream the Sink does not remember`(): Unit = runBlocking {
        val replay = sink(capacity = 0)
        (1..9).map { record(it, "sales", asOf = 9) }.chunked(3).forEach { replay.write(it) }
        index.bulks.assert().hasSize(3)
        index.looks().assert().containsExactly(listOf(id(3)), listOf(id(6)))
        index.wholeReads().assert().isEmpty()
    }

    @Test
    fun `stamps of one aggregate are written one after another, the next only once the one before holds`(): Unit =
        runBlocking {
            hold(1..3)
            index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(2) } }
            val stamps = listOf(
                AccessStamp(ref, access("eng"), asOf = 4, epoch = 0, from = 1, until = 3),
                AccessStamp(ref, access("eng"), asOf = 4, epoch = 0, from = 3, until = 4),
            )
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
                listOf(
                    AccessStamp(ref, access("eng"), asOf = 4, epoch = 0, from = 1, until = 4),
                    AccessStamp(other, access("eng"), asOf = 3, epoch = 0, from = 1, until = 3),
                ),
            ).assert().isEqualTo(5)
            index.replaced().assert().containsExactly(
                listOf(id(2), id(1), "6:tenant:o2@1"),
                listOf(id(3), "6:tenant:o2@2"),
            )
        }

    @Test
    fun `of two stamps of one version, the later claim's stays and equal-content higher epoch still writes`(): Unit =
        runBlocking {
            hold(1..3)
            stamp("west", asOf = 3, until = 4, epoch = 2).assert().isEqualTo(3)
            // Lower epoch at the same version is refused even when attributes differ.
            stamp("east", asOf = 3, until = 4, epoch = 1).assert().isEqualTo(0)
            stamped(1..3).assert().containsExactly(*Array(3) { Triple("west", 3, 2) })
            // Exact same (asOf, epoch) with identical attributes skips.
            stamp("west", asOf = 3, until = 4, epoch = 2).assert().isEqualTo(0)
            // Strictly higher epoch with identical attributes still writes so access_as_of_epoch advances.
            stamp("west", asOf = 3, until = 4, epoch = 3).assert().isEqualTo(3)
            stamped(1..3).assert().containsExactly(*Array(3) { Triple("west", 3, 3) })
            // Strictly higher version with lower epoch advances lexicographically.
            stamp("north", asOf = 4, until = 4, epoch = 1).assert().isEqualTo(3)
            stamped(1..3).assert().containsExactly(*Array(3) { Triple("north", 4, 1) })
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
    fun `every document is stamped also when the cluster refuses a whole request as too large`(): Unit = runBlocking {
        hold(1..3)
        // Another Sink writes 4 and 5 once the stamp did not find them.
        index.afterRead = {
            index.afterRead = {}
            hold(4..5)
        }
        // The request after that, in which 5 is the last in place of 3.
        index.refusesWhole = { index.bulks.size == 2 }
        stamp("eng", asOf = 5, until = 6).assert().isEqualTo(5)
        departments(1..5).assert().containsExactly(*Array(5) { "eng" to 5 })
        index.wholeReads().map { it.size }.assert().containsExactly(5, 2, 1, 1, 1, 1)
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
        // Deleted between the read and the write, of a Sink that does not back off yet.
        index.unreadable = { null }
        index.refusal = { 404 to "index_not_found_exception" }
        assertThrownBy<IllegalStateException> { runBlocking { stamp("eng", asOf = 2, until = 2, sink()) } }
            .hasMessageContaining(missing)
        index.bulks.assert().hasSize(1)
    }

    @Test
    fun `stampAll splits stamp writes by maxBulkBytes while preserving item order and conflict retries (#10754)`():
        Unit = runBlocking {
        hold(1..5)
        val doc = index.documents.getValue(id(1)).source
        val oneBytes = ElasticsearchBulk.entryBytes(doc, id(1)).toInt()
        // Allow at most 2 stamped documents per _bulk request so a 4-doc stamp splits into [2, 2], then last doc [1].
        val maxBulkBytes = oneBytes * 2 + 64
        var mutatedOnce = false
        index.afterRead = {
            if (!mutatedOnce) {
                mutatedOnce = true
                // Bump seqNo on doc 2 (which lands in chunk 2) to verify conflict tracking across chunks.
                index.put(id(2), ElasticsearchEventDocuments.document(record(2, "sales")))
            }
        }
        stamp("eng", asOf = 6, until = 6, sink = sink(maxBulkBytes = maxBulkBytes)).assert().isEqualTo(5)
        departments(1..5).assert().containsExactly(*Array(5) { "eng" to 6 })
        // Page 1 reads [5..1]: holds back 5, writes [4, 3] then [2, 1] (2 conflicts -> retried alone), then writes [5].
        index.replaced().assert().containsExactly(
            listOf(id(4), id(3)),
            listOf(id(2), id(1)),
            listOf(id(2)),
            listOf(id(5)),
        )
    }

    @Test
    fun `stampAll preserves written count from earlier chunks when a later chunk hits circuit breaker (#10754)`():
        Unit = runBlocking {
        hold(1..5)
        val doc = index.documents.getValue(id(1)).source
        val oneBytes = ElasticsearchBulk.entryBytes(doc, id(1)).toInt()
        val maxBulkBytes = oneBytes * 2 + 64
        // Chunk 1 writes [4, 3] (2 written); chunk 2 ([2, 1]) is refused whole by circuit breaker -> page shrinks to 1.
        index.refusesWhole = { index.bulks.size == 2 }
        stamp("eng", asOf = 6, until = 6, sink = sink(maxBulkBytes = maxBulkBytes)).assert().isEqualTo(5)
        departments(1..5).assert().containsExactly(*Array(5) { "eng" to 6 })
    }
}
