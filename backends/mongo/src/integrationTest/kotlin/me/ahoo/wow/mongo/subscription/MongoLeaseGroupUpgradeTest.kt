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
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.testcontainers.images.builder.Transferable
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

    @Test
    fun `the published statement deletes the checkpoints of no incarnation of the groups a refusal names alone`(): Unit =
        runBlocking {
            WowContainers.newMongo().use { mongo ->
                mongo.start()
                MongoClients.create(mongo.replicaSetUrl).use { client ->
                    earlierStore(client, UNNAMED_DATABASE)
                    client.getDatabase(UNNAMED_DATABASE).getCollection(CHECKPOINTS).insertMany(
                        listOf(
                            // A topic subscription's, as the pre-release kept it (#8064), and a marker of this version.
                            checkpoint(TOPIC_GROUP, READER, 3),
                            checkpoint(TOPIC_GROUP, "wow.incarnation#$ID", 0),
                            checkpoint("$TOPIC_GROUP#$ID", READER, 9),
                            // The intake's, beside the log subscriptions' own under the context's log group.
                            checkpoint(GROUP, "wow.commands", 4),
                            checkpoint(GROUP, "wow.ledger.commands", 5),
                            checkpoint(OTHER_GROUP, "wow.commands", 6),
                            // Other services', which share the database, one whose name starts with this one's.
                            checkpoint("other-service/topic:wow.sales.order.state", READER, 1),
                            checkpoint("shop-serviceX/topic:wow.sales.order.state", READER, 2),
                            // The service's groups the refusal does not name: another topic's, another context's intake.
                            checkpoint(KEPT_TOPIC, READER, 7),
                            checkpoint(KEPT_INTAKE, "wow.commands", 8),
                        ),
                    )
                    mongosh(mongo, UNNAMED_DATABASE, STATEMENTS)
                    open(client, UNNAMED_DATABASE, Ddl.AUTO)

                    mongosh(mongo, UNNAMED_DATABASE, UNNAMED)

                    val checkpoints = MongoCheckpointStore(client, UNNAMED_DATABASE)
                    checkpoints.list(TOPIC_GROUP).map { it.subscription }.assert()
                        .containsExactly("wow.incarnation#$ID")
                    checkpoints.load("$TOPIC_GROUP#$ID", READER, 0).assert().isEqualTo(9L)
                    checkpoints.list(GROUP).map { it.subscription }.assert().containsExactly(SUBSCRIPTION)
                    checkpoints.list(OTHER_GROUP).map { it.subscription }.assert()
                        .containsExactlyInAnyOrder(SUBSCRIPTION, "wow.commands")
                    checkpoints.load("other-service/topic:wow.sales.order.state", READER, 0).assert().isEqualTo(1L)
                    checkpoints.load("shop-serviceX/topic:wow.sales.order.state", READER, 0).assert().isEqualTo(2L)
                    checkpoints.load(KEPT_TOPIC, READER, 0).assert().isEqualTo(7L)
                    checkpoints.load(KEPT_INTAKE, "wow.commands", 0).assert().isEqualTo(8L)
                }
            }
        }

    @Test
    fun `a topic's statement given a context's log group by mistake neither moves nor deletes its checkpoints`(): Unit =
        runBlocking {
            WowContainers.newMongo().use { mongo ->
                mongo.start()
                MongoClients.create(mongo.replicaSetUrl).use { client ->
                    // The earlier store's log subscription's checkpoint under the context's group, and the intake's.
                    earlierStore(client, MISNAMED_DATABASE)
                    client.getDatabase(MISNAMED_DATABASE).getCollection(CHECKPOINTS)
                        .insertOne(checkpoint(GROUP, "wow.commands", 5))
                    mongosh(mongo, MISNAMED_DATABASE, STATEMENTS)
                    open(client, MISNAMED_DATABASE, Ddl.AUTO)

                    // Each statement whole, with the intake's group where the topic's is: the intake's own rows go,
                    // or move, by the intake's statement; the log subscription's stay where they are.
                    listOf(ADOPT, UNNAMED).forEach { resource ->
                        val text = checkNotNull(javaClass.classLoader.getResource(resource)).readText()
                        check("'$TOPIC_GROUP'" in text) { "$resource names no topic group to put the intake's in." }
                        mongosh(mongo, MISNAMED_DATABASE, resource, text.replace("'$TOPIC_GROUP'", "'$GROUP'"))
                    }

                    MongoCheckpointStore(client, MISNAMED_DATABASE).list(GROUP).map { it.subscription }.assert()
                        .containsExactly(SUBSCRIPTION)
                }
            }
        }

    @Test
    fun `the published stamp adopts a topic's and an intake's checkpoints of no incarnation under its id, positions kept`(): Unit =
        runBlocking {
            WowContainers.newMongo().use { mongo ->
                mongo.start()
                MongoClients.create(mongo.replicaSetUrl).use { client ->
                    earlierStore(client, ADOPT_DATABASE)
                    client.getDatabase(ADOPT_DATABASE).getCollection(CHECKPOINTS).insertMany(
                        listOf(
                            // As the pre-release kept them (#8064), and the marker a refused node may leave.
                            checkpoint(TOPIC_GROUP, READER, 3),
                            checkpoint(TOPIC_GROUP, READER, 8).append("partition", 1),
                            checkpoint(TOPIC_GROUP, "wow.incarnation#$ID", 0),
                            checkpoint(GROUP, "wow.commands", 4),
                            checkpoint(GROUP, "wow.ledger.commands", 5).append("partition", 1),
                            checkpoint("other-service/topic:wow.sales.order.state", READER, 1),
                        ),
                    )
                    mongosh(mongo, ADOPT_DATABASE, STATEMENTS)
                    open(client, ADOPT_DATABASE, Ddl.AUTO)

                    mongosh(mongo, ADOPT_DATABASE, ADOPT)

                    val checkpoints = MongoCheckpointStore(client, ADOPT_DATABASE)
                    checkpoints.list(TOPIC_GROUP).map { it.subscription }.assert()
                        .containsExactly("wow.incarnation#$ID")
                    checkpoints.list("$TOPIC_GROUP#$ID").assert()
                        .containsExactlyInAnyOrder(Checkpoint.of(READER, 0, 3), Checkpoint.of(READER, 1, 8))
                    checkpoints.list(GROUP).map { it.subscription }.assert().containsExactly(SUBSCRIPTION)
                    checkpoints.list("$GROUP#$COMMANDS").assert().containsExactlyInAnyOrder(
                        Checkpoint.of("wow.commands", 0, 4),
                        Checkpoint.of("wow.ledger.commands", 1, 5),
                    )
                    checkpoints.load("other-service/topic:wow.sales.order.state", READER, 0).assert().isEqualTo(1L)
                    // Read back as a node reads them: the store's load of the groups TopicIncarnations names, as literals
                    // (TopicIncarnationsGroupsTest pins the same names on the runtime's side).
                    checkpoints.load(STAMPED_TOPIC, READER, 0).assert().isEqualTo(3L)
                    checkpoints.load(STAMPED_TOPIC, READER, 1).assert().isEqualTo(8L)
                    checkpoints.load(STAMPED_INTAKE, "wow.commands", 0).assert().isEqualTo(4L)
                    checkpoints.load(STAMPED_INTAKE, "wow.ledger.commands", 1).assert().isEqualTo(5L)
                }
            }
        }

    /** Runs the statements of the resource [statements] in `mongosh` on [database] of [mongo], as an operator does. */
    private fun mongosh(mongo: MongoDBContainer, database: String, statements: String, text: String? = null) {
        val script = "/tmp/" + statements.substringAfterLast('/')
        if (text == null) {
            mongo.copyFileToContainer(MountableFile.forClasspathResource(statements), script)
        } else {
            mongo.copyFileToContainer(Transferable.of(text), script)
        }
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

    private fun checkpoint(group: String, position: Long) = checkpoint(group, SUBSCRIPTION, position)

    private fun checkpoint(group: String, subscription: String, position: Long) = Document(EARLIER, group)
        .append("subscription", subscription).append("partition", 0).append("position", position)

    private companion object {
        const val STATEMENTS = "upgrade/lease-group.js"
        const val INDEXES = "upgrade/lease-group-indexes.js"
        const val UNNAMED = "upgrade/unnamed-checkpoints.js"
        const val UNNAMED_DATABASE = "wow_unnamed_checkpoints"
        const val ADOPT = "upgrade/adopt-checkpoints.js"
        const val ADOPT_DATABASE = "wow_adopt_checkpoints"
        const val MISNAMED_DATABASE = "wow_misnamed_checkpoints"
        const val COMMANDS = "Zt3k9JvXQyWmB2c8LwA1Rg"
        const val TOPIC_GROUP = "shop-service/topic:wow.sales.order.state"
        const val KEPT_TOPIC = "shop-service/topic:wow.stock.state"
        const val STAMPED_TOPIC = "shop-service/topic:wow.sales.order.state#qHN7g6eVTvKORde9xAkaOw"
        const val STAMPED_INTAKE = "shop-service/shop#Zt3k9JvXQyWmB2c8LwA1Rg"
        const val KEPT_INTAKE = "shop-service/stock"
        const val READER = "Board.onOrder"
        const val ID = "qHN7g6eVTvKORde9xAkaOw"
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
