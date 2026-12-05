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
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.testcontainers.utility.MountableFile

/**
 * The statements that keep a MongoDB store a pre-release before 10.0.0-beta.23 wrote (Operate > Upgrades, "A snapshot
 * table's record holds its generation", #7867): each record whose collection exists holds the generation 1 and is
 * served again, and each whose collection does not is deleted, the type's next claim recording it afresh.
 */
class MongoSnapshotTableUpgradeTest {
    @Test
    fun `the mongosh statements give each record its generation, or delete it over a missing collection`(): Unit =
        runBlocking {
            WowContainers.newMongo().use { mongo ->
                mongo.start()
                MongoClients.create(mongo.replicaSetUrl).use { client ->
                    val database = client.getDatabase(DATABASE)
                    val store = MongoSnapshotStore(client, DATABASE, CONTEXT)
                    store.claim(ORDER, 1, SnapshotFill.SUBSCRIPTION, lower = false)
                    val saved = SnapshotRecord.of(
                        ORDER.ref("tenant", "o-1"),
                        1,
                        "fingerprint",
                        "{}",
                        firstEventTime = 0,
                        lastEventTime = 1,
                    )
                    store.save(saved).assert().isTrue()
                    store.claim(CART, 1, SnapshotFill.SUBSCRIPTION, lower = false)
                    database.getCollection(MongoSnapshotStore.collectionName(CONTEXT, CART.name)).drop()
                    // Each record as 10.0.0-beta.22 wrote it.
                    database.getCollection(MongoSnapshotStore.TABLES).updateMany(
                        Filters.empty(),
                        Updates.combine(
                            Updates.unset("generation"),
                            Updates.unset("removed"),
                            Updates.unset(MongoSnapshotTables.NULLS_MARKED),
                        ),
                    )
                    assertThrownBy<IllegalStateException> {
                        runBlocking { MongoSnapshotStore(client, DATABASE, CONTEXT).table(ORDER) }
                    }.hasMessageContainingAll(MongoSnapshotStore.collectionName(CONTEXT, ORDER.name), " generation ")

                    val script = "/tmp/snapshot-table-generation.js"
                    mongo.copyFileToContainer(MountableFile.forClasspathResource(UPGRADE_SCRIPT), script)
                    // Run twice: a second run finds nothing left to change.
                    repeat(2) {
                        val run = mongo.execInContainer("mongosh", "--quiet", DATABASE, script)
                        run.exitCode.assert().describedAs(run.stderr).isEqualTo(0)
                    }

                    val upgraded = MongoSnapshotStore(client, DATABASE, CONTEXT)
                    val order = checkNotNull(upgraded.table(ORDER))
                    order.generation.assert().isEqualTo(1)
                    order.removed.assert().isFalse()
                    upgraded.load(ORDER.ref("tenant", "o-1"))?.version.assert().isEqualTo(1)
                    upgraded.table(CART).assert().isNull()
                    upgraded.claim(CART, 1, SnapshotFill.SUBSCRIPTION, lower = false).generation.assert().isEqualTo(1)
                    upgraded.table(CART)?.removed.assert().isFalse()
                }
            }
        }

    private companion object {
        const val DATABASE = "wow_upgrade_snapshot_table"
        const val CONTEXT = "shop"
        val ORDER = AggregateType(CONTEXT, "order")
        val CART = AggregateType(CONTEXT, "cart")
        const val UPGRADE_SCRIPT = "upgrade/snapshot-table-generation.js"
    }
}
