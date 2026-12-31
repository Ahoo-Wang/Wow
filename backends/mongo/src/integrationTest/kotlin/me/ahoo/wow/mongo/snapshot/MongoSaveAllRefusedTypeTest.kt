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

package me.ahoo.wow.mongo.snapshot

import com.mongodb.client.MongoClients
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * MongoDB-specific guard for #7898 (the per-type refusal isolation case itself runs in `SnapshotStoreSpec` via
 * `MongoSnapshotStoreTest.refusedTypeStore`): a closed client still fails the whole `saveAll` call as unavailable.
 */
class MongoSaveAllRefusedTypeTest {

    @Test
    fun `a batch on a closed client still fails the whole call as unavailable`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("refused")
        val closed = MongoClients.create(WowContainers.mongoUrl).also { it.close() }
        val store = MongoSnapshotStore(closed, MongoLogFixture.DATABASE, context, ddl = Ddl.VALIDATE)
        assertThrows<StorageUnavailableException> {
            runBlocking { store.saveAll(listOf(snapshot(AggregateType(context, "order"), "a", 1))) }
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
