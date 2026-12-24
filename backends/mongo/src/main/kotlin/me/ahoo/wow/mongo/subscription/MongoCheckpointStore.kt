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

import com.mongodb.ErrorCategory
import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoException
import com.mongodb.ReadConcern
import com.mongodb.ReadPreference
import com.mongodb.TransactionOptions
import com.mongodb.WriteConcern
import com.mongodb.client.ClientSession
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.UpdateOneModel
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.Updates
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoIndexDefinition
import me.ahoo.wow.mongo.MongoTimeouts
import me.ahoo.wow.mongo.MongoTopology
import me.ahoo.wow.mongo.MongoUniqueKeys
import me.ahoo.wow.mongo.conditionalUpsert
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.mapClosing
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.RecordedIncarnation
import org.bson.Document
import org.bson.conversions.Bson
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

/**
 * The [CheckpointStore] on MongoDB: one document per (service, group, incarnation, subscription, partition) in
 * `wow_checkpoint`, each part of the group a field of its own, keyed by a unique index; and one document per (service,
 * group, incarnation) recorded in `wow_topic_incarnation`, keyed the same way.
 *
 * A save is one conditional upsert whose filter admits only a lower stored position, so concurrent saves leave the
 * highest and a lower one changes nothing (see [conditionalUpsert]); under `ddl: none` the first save of a process
 * first makes sure of the key ([MongoUniqueKeys]). First checkpoints alone are written in a transaction ([begin]).
 * Calls run on [dispatcher], virtual threads by default.
 */
@InternalWowApi
class MongoCheckpointStore(
    private val client: MongoClient,
    databaseName: String,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** How the store's collections and indexes are managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
    /** How long each of its calls may take (`wow.mongo.operation-timeout`, [MongoTimeouts]). */
    operationTimeout: Duration = MongoTimeouts.OPERATION,
) : CheckpointStore {
    private val database = MongoDatabases.of(client, databaseName, operationTimeout)
    private val checkpoints: MongoCollection<Document> = database.getCollection(COLLECTION)
    private val incarnations: MongoCollection<Document> = database.getCollection(INCARNATIONS)

    /** The key a save stands on, made sure of before the first save under `ddl: none`. */
    private val keys = MongoUniqueKeys(listOf(CHECKPOINT_INDEX), ddl)

    /** The key a record stands on, made sure of before the first record under `ddl: none`. */
    private val incarnationKeys = MongoUniqueKeys(listOf(INCARNATION_INDEX), ddl)

    /**
     * The transaction of a [begin]: its writes and its answer are a majority's, whatever the client's defaults, a read
     * preference a transaction may not have among them. The timeout bounds each transaction session (its internal
     * retries and commit); a duplicate-key retry opens a new session with its own timeout (at most [BEGIN_ATTEMPTS]
     * sessions), and `hello` and `keys.beforeWrite` use the store's operation timeout. Without a timeout on the
     * transaction options, the driver refuses the collection's.
     */
    private val beginning: TransactionOptions = TransactionOptions.builder()
        .readPreference(ReadPreference.primary())
        .readConcern(ReadConcern.MAJORITY)
        .writeConcern(WriteConcern.MAJORITY)
        .timeout(operationTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        .build()

    /**
     * Whether the server is a standalone mongod, which has no transactions: asked at the first [begin] alone, and again
     * by the next one when it could not be told.
     */
    private val standalone: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        MongoTopology.standalone(database.runCommand(Document("hello", 1)))
    }

    /** Claims the collections' format and creates their key indexes when missing. */
    fun createSchema() {
        MongoFormat.claim(database, COLLECTION, FORMAT, ddl)
        MongoFormat.index(checkpoints, CHECKPOINT_INDEX, ddl)
        MongoFormat.claim(database, INCARNATIONS, FORMAT, ddl)
        MongoFormat.index(incarnations, INCARNATION_INDEX, ddl)
    }

    override suspend fun load(group: CheckpointGroup, subscription: String, partition: Int): Long? =
        loadCheckpoint(group, subscription, partition)?.position

    override suspend fun loadCheckpoint(group: CheckpointGroup, subscription: String, partition: Int): Checkpoint? =
        dispatcher.mongo {
            checkpoints.find(keyFilter(group, subscription, partition)).first()?.let {
                Checkpoint.of(subscription, partition, it.getLong(POSITION), it.getInteger(LEADER_EPOCH))
            }
        }

    override suspend fun list(group: CheckpointGroup): List<Checkpoint> = dispatcher.mongo {
        checkpoints.find(groupFilter(group)).mapClosing(::checkpointOf)
    }

    /** One read of the key's prefix (group, subscription), the key index's leading fields. */
    override suspend fun list(group: CheckpointGroup, subscription: String): List<Checkpoint> = dispatcher.mongo {
        checkpoints.find(subscriptionFilter(group, subscription)).mapClosing {
            Checkpoint.of(
                subscription,
                it.getInteger(PARTITION),
                it.getLong(POSITION),
                it.getInteger(LEADER_EPOCH),
            )
        }
    }

    override suspend fun save(group: CheckpointGroup, subscription: String, partition: Int, position: Long) {
        save(group, subscription, partition, position, null)
    }

    override suspend fun save(
        group: CheckpointGroup,
        subscription: String,
        partition: Int,
        position: Long,
        leaderEpoch: Int?,
    ) {
        require(leaderEpoch == null || leaderEpoch >= 0) { "A leader epoch is never negative: $leaderEpoch." }
        dispatcher.mongo {
            keys.beforeWrite(checkpoints)
            val guarded = Filters.and(keyFilter(group, subscription, partition), advanceFilter(position, leaderEpoch))
            val update = advanceUpdate(position, leaderEpoch)
            keys.hinted(checkpoints) {
                conditionalUpsert { upsert ->
                    checkpoints.updateOne(guarded, update, keyed(upsert))
                }
            }
        }
    }

    /**
     * One unordered bulk write of the conditional upserts [save] makes one by one: one round trip. An upsert the key
     * index refuses (the guard failed on a stored checkpoint, or a concurrent insert won) is written again without
     * upsert, as [conditionalUpsert] does.
     */
    override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
        if (checkpoints.isEmpty()) {
            return
        }
        val merged = checkpoints.groupBy { it.subscription to it.partition }.values
            .map { same -> same.reduce { acc, next -> Checkpoint.advance(acc, next) ?: acc } }
        val saves = this.checkpoints
        dispatcher.mongo {
            keys.beforeWrite(saves)
            fun write(upsert: Boolean, of: List<Checkpoint>) = saves.bulkWrite(
                of.map {
                    UpdateOneModel<Document>(
                        Filters.and(
                            keyFilter(group, it.subscription, it.partition),
                            advanceFilter(it.position, it.leaderEpoch),
                        ),
                        advanceUpdate(it.position, it.leaderEpoch),
                        keyed(upsert),
                    )
                },
                UNORDERED,
            )
            keys.hinted(saves) {
                try {
                    write(upsert = true, merged)
                } catch (failure: MongoBulkWriteException) {
                    if (!failure.isDuplicateKeys()) {
                        throw failure
                    }
                    write(upsert = false, failure.writeErrors.map { merged[it.index] })
                }
            }
        }
    }

    /**
     * One transaction ([beginning]): a read of the checkpoints that stand, then one write that inserts the others, and
     * none when all of them stand. The key is made sure of before it, as a transaction may not list indexes. It runs
     * behind a mongos as on a replica set: Wow does not shard this collection, so one shard commits it alone, and each
     * upsert names its whole key.
     *
     * The write comes last: nothing but the commit may follow it (#11014). A [saveAll] whose insert meets the
     * transaction's uncommitted one is run again inside the server until the transaction ends; it keeps its write
     * ticket all the while and heeds no time limit (SERVER-66751, SERVER-103347). Once such saves hold every ticket,
     * another statement of the transaction would wait for one of them, and they for its end: no write of the whole
     * server goes on until the operation timeout. A commit needs no ticket.
     *
     * A key another node stores after the read fails the write as a write conflict, which the driver runs the
     * transaction again for, or, once the other one has committed, on the unique key, which runs it again here: the
     * next one reads what stands.
     *
     * A standalone mongod, which only development accepts, has no transactions: there the write comes first and may
     * store some and fail on others, and the read follows it, as what is read before a write may not stand after it.
     */
    override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
        val first = Checkpoint.inKeyOrder(checkpoints)
        if (first.isEmpty()) {
            return emptyList()
        }
        val stored = this.checkpoints
        return dispatcher.mongo {
            keys.beforeWrite(stored)
            keys.hinted(stored) { if (standalone) beginEach(group, first) else beginAtOnce(group, first) }
        }
    }

    private fun beginAtOnce(group: CheckpointGroup, first: List<Checkpoint>): List<Checkpoint> {
        var attempt = 1
        while (true) {
            try {
                return client.startSession().use { session ->
                    session.withTransaction({ beginIn(session, group, first) }, beginning)
                }
            } catch (failure: MongoBulkWriteException) {
                if (!failure.isDuplicateKeys() || attempt >= BEGIN_ATTEMPTS) {
                    throw failure
                }
                attempt++
            }
        }
    }

    /**
     * The statements of [beginAtOnce]'s transaction, whose write is the last of them ([begin]). Both see one snapshot,
     * so the write inserts each checkpoint the read did not find, as it was asked, or fails.
     */
    private fun beginIn(session: ClientSession, group: CheckpointGroup, first: List<Checkpoint>): List<Checkpoint> {
        val standing = standing(checkpoints.find(session, keysFilter(group, first)), first)
        val kept = standing.mapTo(HashSet()) { it.subscription to it.partition }
        val missing = first.filter { (it.subscription to it.partition) !in kept }
        if (missing.isNotEmpty()) {
            checkpoints.bulkWrite(session, missing.map { firstWrite(group, it) }, UNORDERED)
        }
        return standing + missing
    }

    private fun beginEach(group: CheckpointGroup, first: List<Checkpoint>): List<Checkpoint> {
        try {
            checkpoints.bulkWrite(first.map { firstWrite(group, it) }, UNORDERED)
        } catch (failure: MongoBulkWriteException) {
            // Another one stored it first: it stands.
            if (!failure.isDuplicateKeys()) {
                throw failure
            }
        }
        return standing(checkpoints.find(keysFilter(group, first)), first)
    }

    /** The upsert of [first], a first checkpoint, naming its key as its hint: it writes nothing when one stands. */
    private fun firstWrite(group: CheckpointGroup, first: Checkpoint): UpdateOneModel<Document> = UpdateOneModel(
        keyFilter(group, first.subscription, first.partition),
        Updates.combine(
            listOfNotNull(
                Updates.setOnInsert(POSITION, first.position),
                first.leaderEpoch?.let { Updates.setOnInsert(LEADER_EPOCH, it) },
            ),
        ),
        keyed(upsert = true),
    )

    /** Those of [found] whose key is one of [first]'s: [keysFilter] matches the other pairs of their parts too. */
    private fun standing(found: FindIterable<Document>, first: List<Checkpoint>): List<Checkpoint> {
        val asked = first.mapTo(HashSet()) { it.subscription to it.partition }
        return found.mapClosing(::checkpointOf).filter { (it.subscription to it.partition) in asked }
    }

    /** Whether nothing but the unique key refused writes of this bulk. */
    private fun MongoBulkWriteException.isDuplicateKeys(): Boolean = writeConcernError == null &&
        writeErrors.all { ErrorCategory.fromErrorCode(it.code) == ErrorCategory.DUPLICATE_KEY }

    /**
     * One upsert that sets [at] only when it inserts: a document already there stays as it is, and one a concurrent
     * record inserted first refuses this insert on the key, which leaves it, the first time, standing.
     */
    override suspend fun recordIncarnation(group: LeaseGroup, incarnation: String, at: Long) {
        dispatcher.mongo {
            incarnationKeys.beforeWrite(incarnations)
            try {
                incarnationKeys.hinted(incarnations) {
                    incarnations.updateOne(
                        Filters.and(leaseFilter(group), Filters.eq(INCARNATION, incarnation)),
                        Updates.setOnInsert(RECORDED_AT, at),
                        UpdateOptions().upsert(true).hintString(INCARNATION_KEY),
                    )
                }
            } catch (failure: MongoException) {
                if (!failure.isDuplicateKey()) {
                    throw failure
                }
            }
        }
    }

    override suspend fun incarnations(group: LeaseGroup): List<RecordedIncarnation> = dispatcher.mongo {
        incarnations.find(leaseFilter(group)).mapClosing {
            RecordedIncarnation.of(it.getString(INCARNATION), it.getLong(RECORDED_AT))
        }.sortedWith(compareBy({ it.recordedAt }, { it.incarnation }))
    }

    /** The checkpoints of [subscription] in [group]: the key's prefix. */
    internal fun subscriptionFilter(group: CheckpointGroup, subscription: String): Bson =
        Filters.and(groupFilter(group), Filters.eq(SUBSCRIPTION, subscription))

    /**
     * The checkpoints of [group] of any subscription and any partition of [first]: a range of the key each, where a
     * filter of every pair would name them all, thousands for a growth of a large service.
     */
    private fun keysFilter(group: CheckpointGroup, first: List<Checkpoint>): Bson = Filters.and(
        groupFilter(group),
        Filters.`in`(SUBSCRIPTION, first.map { it.subscription }.distinct()),
        Filters.`in`(PARTITION, first.map { it.partition }.distinct()),
    )

    private fun checkpointOf(stored: Document): Checkpoint = Checkpoint.of(
        stored.getString(SUBSCRIPTION),
        stored.getInteger(PARTITION),
        stored.getLong(POSITION),
        stored.getInteger(LEADER_EPOCH),
    )

    /** The documents of [group], checkpoints or incarnations: its service and name. */
    private fun leaseFilter(group: LeaseGroup): Bson =
        Filters.and(Filters.eq(SERVICE, group.service), Filters.eq(GROUP, group.name))

    /** The checkpoints of [group]: its three fields, the key's first. */
    internal fun groupFilter(group: CheckpointGroup): Bson =
        Filters.and(leaseFilter(group.group), Filters.eq(INCARNATION, group.incarnation))

    /** A checkpoint's write, [upsert] or not, naming its key as its hint, so it cannot succeed without it (#8171). */
    private fun keyed(upsert: Boolean): UpdateOptions = UpdateOptions().upsert(upsert).hintString(CHECKPOINT_KEY)

    private fun keyFilter(group: CheckpointGroup, subscription: String, partition: Int): Bson = Filters.and(
        groupFilter(group),
        Filters.eq(SUBSCRIPTION, subscription),
        Filters.eq(PARTITION, partition),
    )

    /** Guard admitting a write only when it moves forward without regressing [LEADER_EPOCH]. */
    private fun advanceFilter(position: Long, leaderEpoch: Int?): Bson = if (leaderEpoch == null) {
        Filters.lt(POSITION, position)
    } else {
        Filters.and(
            Filters.or(Filters.eq(LEADER_EPOCH, null), Filters.lte(LEADER_EPOCH, leaderEpoch)),
            Filters.or(
                Filters.lt(POSITION, position),
                Filters.and(
                    Filters.eq(POSITION, position),
                    Filters.or(Filters.eq(LEADER_EPOCH, null), Filters.lt(LEADER_EPOCH, leaderEpoch)),
                ),
            ),
        )
    }

    private fun advanceUpdate(position: Long, leaderEpoch: Int?): Bson = if (leaderEpoch == null) {
        Updates.set(POSITION, position)
    } else {
        Updates.combine(Updates.set(POSITION, position), Updates.set(LEADER_EPOCH, leaderEpoch))
    }

    private companion object {
        const val COLLECTION = "wow_checkpoint"

        /** The incarnations of a topic recorded for a lease group ([recordIncarnation]). */
        const val INCARNATIONS = "wow_topic_incarnation"

        /** The layout version of the collections. */
        const val FORMAT = 1
        const val CHECKPOINT_KEY = "checkpoint_key"
        const val INCARNATION_KEY = "topic_incarnation_key"
        const val SERVICE = "service"
        const val GROUP = "lease_group"
        const val INCARNATION = "incarnation"
        const val SUBSCRIPTION = "subscription"
        const val PARTITION = "partition"
        const val POSITION = "position"
        const val LEADER_EPOCH = "leader_epoch"
        const val RECORDED_AT = "recorded_at"

        /**
         * The key: one checkpoint a (service, group, incarnation, subscription, partition), so a lower save changes
         * nothing.
         */
        val CHECKPOINT_INDEX = MongoIndexDefinition(
            Indexes.ascending(SERVICE, GROUP, INCARNATION, SUBSCRIPTION, PARTITION),
            IndexOptions().unique(true).name(CHECKPOINT_KEY),
        )

        /** The key: one record a (service, group, incarnation), so the first time recorded stands. */
        val INCARNATION_INDEX = MongoIndexDefinition(
            Indexes.ascending(SERVICE, GROUP, INCARNATION),
            IndexOptions().unique(true).name(INCARNATION_KEY),
        )

        /** Each checkpoint of a [saveAll] is saved whatever happens to the others. */
        val UNORDERED: BulkWriteOptions = BulkWriteOptions().ordered(false)

        /** The transactions of a [begin] that the unique key refuses: the first and two more. */
        const val BEGIN_ATTEMPTS = 3
    }
}
