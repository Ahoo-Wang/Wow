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
package me.ahoo.wow.mongo

import com.mongodb.client.MongoClients
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.query.MongoSnapshotQueryStorage
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.subscription.MongoCheckpointStore
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.testcontainers.mongodb.MongoDBContainer

/** A log needs a replica set or a sharded cluster outside development: it writes with majority. */
class MongoStandaloneTest {
    @Test
    fun `first checkpoints on a standalone mongod, which has no transactions, are stored and answered all the same`():
        Unit = runBlocking {
        MongoDBContainer(WowContainers.MONGO_IMAGE).use { standalone ->
            standalone.start()
            MongoClients.create(standalone.connectionString).use { client ->
                val store = MongoCheckpointStore(client, "standalone").also { it.createSchema() }
                val group = CheckpointGroup.of(LeaseGroup.of("svc", "g"))
                store.saveAll(group, listOf(Checkpoint.of("standing", 0, 7, leaderEpoch = 2)))
                val new = listOf(Checkpoint.of("new", 0, 0), Checkpoint.of("new", 1, 3))
                val expected = new + Checkpoint.of("standing", 0, 7, 2)
                val asked = new + Checkpoint.of("standing", 0, 9)
                repeat(2) { store.begin(group, asked).assert().containsExactlyInAnyOrderElementsOf(expected) }
                store.list(group).assert().containsExactlyInAnyOrderElementsOf(expected)

                // Snapshot table reads, contended saves, and index management fall back cleanly on standalone mongod.
                val snapshots = MongoSnapshotStore(client, "standalone", "shop")
                val order = AggregateType("shop", "order")
                snapshots.prepare(order)
                val claimed = SnapshotTable(
                    revision = 1,
                    accessSchema = "",
                    epoch = 1,
                    rebuilding = false,
                    backfilled = true,
                    fill = SnapshotFill.SUBSCRIPTION,
                )
                snapshots.replace(order, before = null, after = claimed).assert().isTrue()
                snapshots.table(order).assert().isEqualTo(claimed)
                val v1 = SnapshotRecord.of(
                    ref = order.ref("t", "o1"),
                    version = 1,
                    schemaFingerprint = "fp",
                    state = "{}",
                    firstEventTime = 1,
                    lastEventTime = 1,
                    epoch = 1,
                    appendId = "append-1",
                )
                snapshots.save(v1).assert().isEqualTo(SnapshotSaveOutcome.Written)
                snapshots.markStale(v1.ref).assert().isTrue()
                snapshots.save(v1.copyWith(version = 2)).assert().isEqualTo(SnapshotSaveOutcome.Written)
                snapshots.save(v1.copyWith(version = 2)).assert().isEqualTo(SnapshotSaveOutcome.Refused)
                MongoSnapshotQueryStorage(client, "standalone", "shop").manageIndexes("order", emptyList())
            }
        }
    }

    @Test
    fun `a log on a standalone mongod refuses to open, unless the node runs for development`() {
        MongoDBContainer(WowContainers.MONGO_IMAGE).use { standalone ->
            standalone.start()
            MongoClients.create(standalone.connectionString).use { client ->
                val refused = assertThrows<IllegalStateException> {
                    MongoStore(StoreConfig.of("main", MongoStoreProvider.TYPE), client, "standalone")
                        .log("standalone", 2)
                }
                refused.message.assert().contains(
                    "MongoDB needs a replica set or a sharded cluster: the log writes with majority",
                    "wow.stores.main",
                )
                MongoStore(StoreConfig.of("main", MongoStoreProvider.TYPE, development = true), client, "standalone")
                    .log("standalone", 2)
            }
        }
        // A replica set opens it.
        MongoStore(StoreConfig.of("main", MongoStoreProvider.TYPE), MongoLogFixture.client, MongoLogFixture.DATABASE)
            .log(MongoLogFixture.newContext("replicated"), 2)
    }
}
