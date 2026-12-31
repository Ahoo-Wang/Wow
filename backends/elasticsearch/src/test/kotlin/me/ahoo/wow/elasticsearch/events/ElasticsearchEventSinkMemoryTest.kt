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
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.sink.SinkRefusedException
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Unresolved stamp doubt and eviction ordering in [ElasticsearchEventSinkMemory] across failed stamps, lower-version
 * replays, multi-aggregate batches, and an index that went missing.
 */
class ElasticsearchEventSinkMemoryTest {
    private val type = AggregateType("shop", "order")
    private val ref = type.ref("tenant", "o1")
    private val index = EventsIndexFake()
    private val clock = TestTimeSource()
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
        timeSource = clock,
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

    private fun hold(versions: IntRange, department: String = "sales") {
        versions.forEach { index.put(id(it), ElasticsearchEventDocuments.document(record(it, department))) }
    }

    private fun departments(versions: IntRange): List<Pair<String, Int>> = versions.map { version ->
        val source = index.documents.getValue(id(version)).source
        source.path("access").path("department").stringValue() to source.path("access_version").intValue()
    }

    @Test
    fun `a commit after one whose stamps were cut short stamps the whole history`(): Unit = runBlocking {
        hold(1..4)
        index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(2) } }
        assertThrownBy<StorageUnavailableException> { runBlocking { sink.write(listOf(record(5, "eng"))) } }
        departments(1..5).assert().containsExactly("eng" to 5, "sales" to 2, "eng" to 5, "sales" to 4, "eng" to 5)

        index.refusal = { null }
        // Commit 6 arrives without retrying 5: historical documents 2 and 4 must not retain revoked "sales".
        sink.write(listOf(record(6, "eng")))
        departments(1..6).assert().containsExactly(*Array(6) { "eng" to 6 })
    }

    @Test
    fun `a commit whose own stamps were cut short after another's stamps the whole history when it is retried`(): Unit =
        runBlocking {
            hold(1..4)
            index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(2) } }
            listOf(5, 6).forEach { version ->
                assertThrownBy<StorageUnavailableException> {
                    runBlocking { sink.write(listOf(record(version, "eng"))) }
                }
            }
            // 5, the last document before 6, holds eng since its own commit, and would tell nothing of 2.
            departments(1..6).assert()
                .containsExactly("eng" to 6, "sales" to 2, "eng" to 6, "eng" to 6, "eng" to 5, "eng" to 6)

            index.refusal = { null }
            sink.write(listOf(record(6, "eng")))
            departments(1..6).assert().containsExactly(*Array(6) { "eng" to 6 })
        }

    @Test
    fun `a commit after one whose documents could not be looked at stamps the whole history`(): Unit = runBlocking {
        hold(1..3)
        index.unreadable = { id -> "no_shard_available_action_exception".takeIf { id == id(3) } }
        assertThrownBy<StorageUnavailableException> { runBlocking { sink.write(listOf(record(4, "eng"))) } }
        departments(1..4).assert().containsExactly("sales" to 1, "sales" to 2, "sales" to 3, "eng" to 4)

        index.unreadable = { null }
        sink.write(listOf(record(5, "eng")))
        departments(1..5).assert().containsExactly(*Array(5) { "eng" to 5 })
    }

    @Test
    fun `an aggregate that owes no stamp stays remembered when another's in its write is cut short`(): Unit =
        runBlocking {
            val other = type.ref("tenant", "o2")
            sink.write(listOf(record(1, "sales"), record(1, "hr", ref = other)))
            index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(1) } }
            assertThrownBy<StorageUnavailableException> {
                runBlocking { sink.write(listOf(record(2, "eng"), record(2, "hr", ref = other))) }
            }
            index.refusal = { null }
            index.reads.clear()
            sink.write(listOf(record(3, "hr", ref = other)))
            index.reads.assert().isEmpty()
            // The one cut short owes its whole history, and is remembered again once that holds the stamp.
            sink.write(listOf(record(3, "eng")))
            departments(1..3).assert().containsExactly(*Array(3) { "eng" to 3 })
            index.reads.clear()
            sink.write(listOf(record(4, "eng")))
            index.reads.assert().isEmpty()
        }

    @Test
    fun `replaying an earlier version does not clear unresolved stamp doubt of a higher version`(): Unit = runBlocking {
        hold(1..4)
        index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(2) } }
        assertThrownBy<StorageUnavailableException> { runBlocking { sink.write(listOf(record(5, "eng"))) } }
        index.refusal = { null }

        // A replay of v1 succeeds on its own document, but must not clear the unresolved doubt on v5's history (2 & 4).
        sink.write(listOf(record(1, "sales")))
        sink.write(listOf(record(6, "eng")))
        departments(1..6).assert().containsExactly(*Array(6) { "eng" to 6 })
    }

    @Test
    fun `a commit after the index went missing goes by the documents of the one that came back`(): Unit = runBlocking {
        sink.write((1..5).map { record(it, "eng") })
        index.refusal = { 404 to "index_not_found_exception" }
        assertThrownBy<SinkRefusedException> { runBlocking { sink.write(listOf(record(6, "eng"))) } }

        // Restored from a backup taken before "sales" was revoked.
        index.documents.clear()
        hold(1..5)
        index.refusal = { null }
        clock += 1.seconds
        sink.write(listOf(record(6, "eng")))
        departments(1..6).assert().containsExactly(*Array(6) { "eng" to 6 })
    }

    @Test
    fun `another aggregate of the same write does not evict an unresolved stamp doubt before it is read`(): Unit =
        runBlocking {
            hold(1..4)
            val sink = sink(capacity = 1)
            index.refusal = { id -> (503 to "unavailable_shards_exception").takeIf { id == id(2) } }
            assertThrownBy<StorageUnavailableException> { runBlocking { sink.write(listOf(record(5, "eng"))) } }
            index.refusal = { null }

            // The other's claim takes the one place there is; 5's own document would tell nothing of 2 and 4.
            sink.write(listOf(record(1, "hr", ref = type.ref("tenant", "o2")), record(6, "eng")))
            departments(1..6).assert().containsExactly(*Array(6) { "eng" to 6 })
        }
}
