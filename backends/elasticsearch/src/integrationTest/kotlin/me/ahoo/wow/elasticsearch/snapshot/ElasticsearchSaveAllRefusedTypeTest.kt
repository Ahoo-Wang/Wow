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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.apache.hc.core5.http.HttpHost
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Elasticsearch-specific guard for #7898 (the per-type refusal isolation case itself runs in `SnapshotStoreSpec` via
 * `ElasticsearchSnapshotStoreTest.refusedTypeStore`): an unreachable cluster still fails the whole `saveAll` call as
 * unavailable.
 */
class ElasticsearchSaveAllRefusedTypeTest {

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

    private fun snapshot(type: AggregateType, id: String, version: Int) = SnapshotRecord(
        ref = type.ref("tenant", id),
        version = version,
        schemaFingerprint = "fingerprint-1",
        state = """{"id":"$id"}""",
        firstEventTime = 1_000L,
        lastEventTime = 2_000L,
        appendId = "append-$version",
    )
}
