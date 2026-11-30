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

package me.ahoo.wow.mongo.subscription

import com.mongodb.MongoException
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.testcontainers.mongodb.MongoDBContainer
import org.testcontainers.utility.MountableFile

/**
 * A store an earlier 10.0 beta wrote keeps its leases and checkpoints under the field `subscription_group`, which
 * this version names `lease_group`. Such a store is refused at start under `auto` and `validate`, naming the index
 * that differs; dropping the index alone, as that refusal suggests, is not enough for a renamed field: the new unique
 * index meets every document without the field. The statements Operate › Upgrades gives (`upgrade/lease-group.js`, the
 * page's sample), run by `mongosh` as an operator runs them, carry the store over: `auto` then makes the new indexes,
 * or `upgrade/lease-group-indexes.js` does for `validate`, and the stores read every checkpoint and lease it held, a
 * lease's epoch included.
 *
 * It runs on a replica set of its own, whose `mongosh` runs the statements, whatever store the other tests use.
 */
class MongoLeaseGroupUpgradeTest {
    @Test
    fun `an earlier beta's store should be refused at start, and read whole once the published statements ran`(): Unit =
        runBlocking {
            WowContainers.newMongo().use { mongo ->
                mongo.start()
                MongoClients.create(mongo.replicaSetUrl).use { client ->
                    earlierStore(client, PARTIAL)
                    listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                        assertThrows<IllegalStateException> {
                            MongoLeaseStore(client, PARTIAL, ddl = ddl).createSchema()
                        }.message.assert().contains("The index lease_key of wow_lease is not the one")
                        assertThrows<IllegalStateException> {
                            MongoCheckpointStore(client, PARTIAL, ddl = ddl).createSchema()
                        }.message.assert().contains("The index checkpoint_key of wow_checkpoint is not the one")
                    }
                    // The index alone dropped, its new keys meet two leases of partition 0 without a lease_group.
                    client.getDatabase(PARTIAL).getCollection(LEASES).dropIndex(LEASE_KEY)
                    assertThrows<MongoException> { MongoLeaseStore(client, PARTIAL).createSchema() }
                        .code.assert().isEqualTo(DUPLICATE_KEY)

                    // The statements, then auto, which makes the indexes.
                    earlierStore(client, DATABASE)
                    mongosh(mongo, DATABASE, STATEMENTS)
                    listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl -> open(client, DATABASE, ddl) }
                    assertHeld(client, DATABASE)

                    // The statements and the indexes', then validate alone.
                    earlierStore(client, VALIDATED)
                    mongosh(mongo, VALIDATED, STATEMENTS)
                    mongosh(mongo, VALIDATED, INDEXES)
                    open(client, VALIDATED, Ddl.VALIDATE)
                    assertHeld(client, VALIDATED)
                }
            }
        }

    /** Runs the statements of the resource [statements] in `mongosh` on [database] of [mongo], as an operator does. */
    private fun mongosh(mongo: MongoDBContainer, database: String, statements: String) {
        val script = "/tmp/" + statements.substringAfterLast('/')
        mongo.copyFileToContainer(MountableFile.forClasspathResource(statements), script)
        val run = mongo.execInContainer("mongosh", "--quiet", database, script)
        run.exitCode.assert().describedAs(run.stderr).isEqualTo(0)
    }

    private fun open(client: MongoClient, database: String, ddl: Ddl) {
        MongoLeaseStore(client, database, ddl = ddl).createSchema()
        MongoCheckpointStore(client, database, ddl = ddl).createSchema()
    }

    /** Every checkpoint and the lease [earlierStore] wrote, read by this version's stores. */
    private suspend fun assertHeld(client: MongoClient, database: String) {
        val checkpoints = MongoCheckpointStore(client, database)
        checkpoints.load(GROUP, SUBSCRIPTION, 0).assert().isEqualTo(POSITION)
        checkpoints.load(OTHER_GROUP, SUBSCRIPTION, 0).assert().isEqualTo(OTHER_POSITION)
        MongoLeaseStore(client, database).owners(GROUP).assert()
            .containsExactly(Lease.of(GROUP, 0, OWNER, EPOCH, EXPIRES_AT))
    }

    /**
     * The collections an earlier 10.0 beta made in [database], with their format records and its indexes, holding a
     * lease and a checkpoint of two groups at one subscription and partition: this version's schema, recorded, with
     * both key indexes made again as that beta made them.
     */
    private fun earlierStore(client: MongoClient, database: String) {
        MongoLeaseStore(client, database).createSchema()
        MongoCheckpointStore(client, database).createSchema()
        val db = client.getDatabase(database)
        db.getCollection(LEASES).apply {
            dropIndex(LEASE_KEY)
            createIndex(Indexes.ascending(EARLIER, "partition"), IndexOptions().unique(true).name(LEASE_KEY))
            insertMany(listOf(GROUP, OTHER_GROUP).map { group -> lease(group) })
        }
        db.getCollection(CHECKPOINTS).apply {
            dropIndex(CHECKPOINT_KEY)
            createIndex(
                Indexes.ascending(EARLIER, "subscription", "partition"),
                IndexOptions().unique(true).name(CHECKPOINT_KEY),
            )
            insertMany(listOf(checkpoint(GROUP, POSITION), checkpoint(OTHER_GROUP, OTHER_POSITION)))
        }
    }

    private fun lease(group: String) = Document(EARLIER, group).append("partition", 0).append("owner", OWNER)
        .append("epoch", EPOCH).append("expires_at", EXPIRES_AT)

    private fun checkpoint(group: String, position: Long) = Document(EARLIER, group)
        .append("subscription", SUBSCRIPTION).append("partition", 0).append("position", position)

    private companion object {
        const val STATEMENTS = "upgrade/lease-group.js"
        const val INDEXES = "upgrade/lease-group-indexes.js"
        const val PARTIAL = "wow_lease_group_partial"
        const val DATABASE = "wow_lease_group"
        const val VALIDATED = "wow_lease_group_validated"
        const val LEASES = "wow_lease"
        const val CHECKPOINTS = "wow_checkpoint"
        const val LEASE_KEY = "lease_key"
        const val CHECKPOINT_KEY = "checkpoint_key"

        /** The field an earlier 10.0 beta named the group by. */
        const val EARLIER = "subscription_group"
        const val GROUP = "shop-service/shop"
        const val OTHER_GROUP = "shop-service/shop#topic"
        const val SUBSCRIPTION = "wow.snapshot"
        const val OWNER = "node-a"
        const val EPOCH = 5L
        const val POSITION = 42L
        const val OTHER_POSITION = 7L

        /** 2100-01-01, so the lease is held whatever the clock says. */
        const val EXPIRES_AT = 4_102_444_800_000L

        /** MongoDB's duplicate key error. */
        const val DUPLICATE_KEY = 11000
    }
}
