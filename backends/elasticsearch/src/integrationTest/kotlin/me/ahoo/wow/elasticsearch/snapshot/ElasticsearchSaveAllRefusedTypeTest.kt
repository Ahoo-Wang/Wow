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

import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import org.apache.hc.core5.http.HttpHost
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * #7898: a batch whose one aggregate type's index the store refuses (missing under `ddl: validate`) fails that type's
 * snapshots alone, each as its save would, and the other types' are written; the cluster unreachable still fails the
 * whole call.
 */
class ElasticsearchSaveAllRefusedTypeTest {
    @Test
    fun `a batch fails the refused type's snapshots alone and writes the others`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val served = AggregateType(context, "order")
        val forgotten = AggregateType(context, "refund")
        // A migration made order's index and forgot refund's.
        store(context, Ddl.AUTO).createIndex(served.name)
        val store = store(context, Ddl.VALIDATE)
        val alone = assertThrows<IllegalStateException> { runBlocking { store.save(snapshot(forgotten, "x", 1)) } }

        // The refused ref twice: in the first round and the second, both answered by the one refusal.
        val batch = listOf(snapshot(served, "a", 1), snapshot(forgotten, "a", 1), snapshot(served, "b", 1))
            .plus(snapshot(forgotten, "a", 2))
        val outcomes = store.saveAll(batch)

        outcomes.size.assert().isEqualTo(batch.size)
        outcomes[0].assert().isEqualTo(SnapshotSaveOutcome.Written)
        outcomes[2].assert().isEqualTo(SnapshotSaveOutcome.Written)
        listOf(outcomes[1], outcomes[3]).forEach { outcome ->
            val cause = (outcome as SnapshotSaveOutcome.Failed).cause
            cause.assert().isInstanceOf(IllegalStateException::class.java)
            cause.message.assert().isEqualTo(alone.message)
        }
        store.load(batch[0].ref).assert().isNotNull()
        store.load(batch[2].ref).assert().isNotNull()
    }

    @Test
    fun `a batch on an unreachable cluster still fails the whole call as unavailable`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        Rest5Client.builder(HttpHost.create("http://127.0.0.1:1")).build().use { rest ->
            val store = ElasticsearchSnapshotStore(
                ElasticsearchStore.client(rest),
                ElasticsearchFixture.names,
                context,
                ddl = Ddl.VALIDATE,
            )
            assertThrows<StorageUnavailableException> {
                runBlocking { store.saveAll(listOf(snapshot(AggregateType(context, "order"), "a", 1))) }
            }
        }
    }

    private fun store(context: String, ddl: Ddl) = ElasticsearchSnapshotStore(
        ElasticsearchFixture.client,
        ElasticsearchFixture.names,
        context,
        ddl = ddl,
        refresh = ElasticsearchFixture.REFRESH,
    )

    private fun snapshot(type: AggregateType, id: String, version: Int) = SnapshotRecord(
        ref = type.ref("tenant", id),
        version = version,
        schemaFingerprint = "fingerprint-1",
        state = """{"id":"$id"}""",
        firstEventTime = 1_000L,
        lastEventTime = 2_000L,
    )
}
