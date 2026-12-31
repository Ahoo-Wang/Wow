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

package me.ahoo.wow.elasticsearch.snapshot

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * The append of a snapshot's last stream ([SnapshotRecord.appendId]) as Elasticsearch keeps it: a field of the store's
 * own, which no query reads, and without which no document is read as a snapshot.
 */
class ElasticsearchAppendIdentityTest {
    private val order = AggregateType("shop", "order")

    private val document: ObjectNode = ElasticsearchSnapshotDocuments.document(
        SnapshotRecord(
            ref = order.ref("t", "o-1"),
            version = 2,
            schemaFingerprint = "fp",
            state = """{"id":"o-1"}""",
            firstEventTime = 10L,
            lastEventTime = 20L,
            appendId = "append-2",
        ),
    )

    @Test
    fun `a document without its append is refused, naming the field and the snapshot, in every read`() {
        ElasticsearchSnapshotDocuments.snapshot(order, document)!!.appendId.assert().isEqualTo("append-2")
        ElasticsearchSnapshotDocuments.newestSnapshot(order, document).appendId.assert().isEqualTo("append-2")
        val unnamed = listOf(
            document.deepCopy().apply { remove("append_id") },
            document.deepCopy().putNull("append_id"),
            document.deepCopy().put("append_id", 2),
            document.deepCopy().put("append_id", ""),
            document.deepCopy().put("append_id", " "),
        )
        unnamed.forEach { held ->
            listOf(ElasticsearchSnapshotDocuments::snapshot, ElasticsearchSnapshotDocuments::newestSnapshot)
                .forEach { read ->
                    assertThrows<IllegalStateException> { read(order, held) }
                        .message.assert().contains("append_id", "shop.order/t/o-1")
                }
        }
    }

    @Test
    fun `a document without its append is refused before its schedules are found unreadable`() {
        listOf("""[{"key":"remind","rule":{"type":"es_future_rule_102"}}]""", "{}").forEach { schedules ->
            val named = document.deepCopy().apply { set("schedules", WowJson.mapper.readTree(schedules)) }
            ElasticsearchSnapshotDocuments.snapshot(order, named).assert().isNull()
            ElasticsearchSnapshotDocuments.newestSnapshot(order, named).schedules.assert().isEmpty()
            val unnamed = named.deepCopy().apply { remove("append_id") }
            listOf(ElasticsearchSnapshotDocuments::snapshot, ElasticsearchSnapshotDocuments::newestSnapshot)
                .forEach { read ->
                    assertThrows<IllegalStateException> { read(order, unnamed) }
                        .message.assert().contains("append_id", "shop.order/t/o-1")
                }
        }
    }

    @Test
    fun `the field is kept and not indexed, and no query model has it`() {
        val mapped = WowJson.mapper.readTree(ElasticsearchSnapshotIndex.MAPPINGS)["properties"]["append_id"]
        mapped.toString().assert().isEqualTo("""{"type":"keyword","index":false,"doc_values":false}""")
        ElasticsearchSnapshotDocuments.PHYSICAL.values.assert().doesNotContain("append_id")
        ElasticsearchSnapshotDocuments.record(document).toString().assert().doesNotContain("append")
    }
}
