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

import com.mongodb.ConnectionString
import com.mongodb.client.MongoClients
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.Sorts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.reservation.MongoReservationStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.bson.types.MaxKey
import org.bson.types.MinKey
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.minutes

/**
 * The log, the snapshots, the reservations and the timers on a sharded cluster (decisions D277, D307, D308), when
 * `wow-test.mongo.url` names a mongos (`test/mongo-cluster/cluster.sh test sharded`); skipped otherwise.
 */
class MongoShardingTest {
    private val client = MongoLogFixture.client
    private val config = client.getDatabase("config")

    @BeforeEach
    fun onSharded() {
        assumeTrue(MongoLogFixture.sharded, "Runs on a sharded cluster: -Dwow-test.mongo.url of a mongos.")
    }

    @Test
    fun `a new log collection is sharded by partition, two contiguous ranges a shard, spread over the shards`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val log = MongoLogFixture.log(PARTITIONS, context, aggregates = listOf("order"))
        val namespace = "${MongoLogFixture.DATABASE}.${MongoNames.of("wow_log", context, "order")}"
        keyOf(namespace).assert().isEqualTo(Document("partition", 1))
        assertSplitInRanges(namespace, PARTITIONS)

        // The log works across them: an append in each partition, each read back by its aggregate and its tail.
        val type = AggregateType(context, "order")
        val ids = idsForAllPartitions(type)
        ids.size.assert().isEqualTo(PARTITIONS)
        ids.forEach { id ->
            log.append(stream(type, id)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.read(type.ref("tenant", id)).toList().single().ref.id.assert().isEqualTo(id)
            log.tail(Partitioner.partitionOf(type.ref("tenant", id), PARTITIONS), null).first().stream.ref.id
                .assert().isEqualTo(id)
        }
    }

    @Test
    fun `a new log collection of the default partitions is split into two ranges a shard, not a chunk a partition`() {
        val context = MongoLogFixture.newContext()
        MongoLogFixture.log(MongoEventLog.DEFAULT_PARTITIONS, context, aggregates = listOf("order"))
        val namespace = "${MongoLogFixture.DATABASE}.${MongoNames.of("wow_log", context, "order")}"
        assertSplitInRanges(namespace, MongoEventLog.DEFAULT_PARTITIONS)
    }

    @Test
    fun `a read by aggregate and a tail target one shard`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        MongoLogFixture.log(PARTITIONS, context, aggregates = listOf("order"))
        val log = client.getDatabase(MongoLogFixture.DATABASE).getCollection(MongoNames.of("wow_log", context, "order"))
        val byAggregate = Document("partition", 3).append("aggregate_id", "a").append("tenant_id", "t")
            .append("version", Document("\$gte", 1))
        val tail = Filters.and(
            Filters.eq("partition", 3),
            Filters.gt("_id", MongoEventLog.positionId(3, 0)),
            Filters.lt("_id", MongoEventLog.positionId(4, 0)),
        )
        listOf(byAggregate, tail).forEach { filter ->
            shardsOf(log.find(filter).explain()).assert().hasSize(1)
        }
        // Multi-partition `$or` tail-window filter and single-partition descending `limit(1)` used by MongoLogHeads
        // target only the shard(s) owning those partitions and use `_id` index scans with no blocking SORT (#10715).
        val namespace = "${MongoLogFixture.DATABASE}.${MongoNames.of("wow_log", context, "order")}"
        val sameShardPartitions = chunksOf(namespace)
            .groupBy { it.getString("shard") }
            .values
            .first { it.size >= 2 }
            .take(2)
            .map { (it.get("min", Document::class.java)["partition"] as? Int) ?: 0 }
        val singleWindow = Filters.and(
            Filters.eq("partition", sameShardPartitions.first()),
            Filters.gte("_id", MongoEventLog.positionId(sameShardPartitions.first(), 0)),
            Filters.lte("_id", MongoEventLog.positionId(sameShardPartitions.first(), MongoEventLog.BLOCK)),
            Filters.exists("version"),
        )
        val multiPartitionWindow = Filters.or(
            sameShardPartitions.map { partition ->
                Filters.and(
                    Filters.eq("partition", partition),
                    Filters.gte("_id", MongoEventLog.positionId(partition, 0)),
                    Filters.lte("_id", MongoEventLog.positionId(partition, MongoEventLog.BLOCK)),
                    Filters.exists("version"),
                )
            },
        )
        val explainedMulti = log.find(multiPartitionWindow).hint(Document("_id", 1)).explain()
        shardsOf(explainedMulti).assert().hasSize(1)
        explainedMulti.toJson().let { json ->
            json.assert().contains("\"stage\": \"IXSCAN\"")
            json.assert().contains("\"indexName\": \"_id_\"")
            json.assert().doesNotContain("\"stage\": \"SORT\"")
        }
        val explainedSingle = log.find(singleWindow).sort(Sorts.descending("_id")).limit(1)
            .hint(Document("_id", 1)).explain()
        shardsOf(explainedSingle).assert().hasSize(1)
        explainedSingle.toJson().let { json ->
            json.assert().contains("\"stage\": \"IXSCAN\"")
            json.assert().contains("\"indexName\": \"_id_\"")
            json.assert().doesNotContain("\"stage\": \"SORT\"")
        }
    }

    @Test
    fun `a new snapshot collection is sharded by tenant and the aggregate id's hash`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val store = MongoSnapshotStore(client, MongoLogFixture.DATABASE, context).also { it.createCollection("order") }
        val collectionName = MongoSnapshotStore.collectionName(context, "order")
        val namespace = "${MongoLogFixture.DATABASE}.$collectionName"
        keyOf(namespace).assert().isEqualTo(Document("tenant_id", 1).append("aggregate_id", "hashed"))
        val type = AggregateType(context, "order")
        val refZ1 = type.ref("tenant-z", "order-1")

        // Split the snapshot collection inside `tenant-a` (by hashed aggregate_id at 0L) and at `tenant-m`, moving the
        // upper `tenant-a` hash half to the second shard so `tenant-a` itself spans both shards (#10716).
        val admin = client.getDatabase("admin")
        val shards = admin.runCommand(Document("listShards", 1))
            .getList("shards", Document::class.java)
            .map { it.getString("_id") }
        val initialShard = chunksOf(namespace).single().getString("shard")
        val otherShard = shards.first { it != initialShard }
        admin.runCommand(
            Document("split", namespace)
                .append("middle", Document("tenant_id", "tenant-a").append("aggregate_id", 0L)),
        )
        admin.runCommand(
            Document("split", namespace)
                .append("middle", Document("tenant_id", "tenant-m").append("aggregate_id", 0L)),
        )
        admin.runCommand(
            Document("moveChunk", namespace)
                .append("find", Document("tenant_id", "tenant-a").append("aggregate_id", 1L))
                .append("to", otherShard),
        )
        chunksOf(namespace).mapTo(HashSet()) { it.getString("shard") }.assert().hasSize(2)

        val collection = client.getDatabase(MongoLogFixture.DATABASE).getCollection(collectionName)
        // Find two `tenant-a` refs on `initialShard` and one on `otherShard` so hashed `aggregate_id` pruning is real.
        val tenantARefs = (1..100).map { type.ref("tenant-a", "order-$it") }
            .groupBy { shardsOf(collection.find(store.loadFilter(it)).explain()).single() }
        val refA1 = tenantARefs.getValue(initialShard)[0]
        val refA2 = tenantARefs.getValue(initialShard)[1]
        val refAOther = tenantARefs.getValue(otherShard)[0]
        store.save(snapshot(refA1, 1)).written.assert().isTrue()
        store.save(snapshot(refA1, 1)).written.assert().isFalse()
        store.save(snapshot(refA2, 1)).written.assert().isTrue()
        store.save(snapshot(refAOther, 1)).written.assert().isTrue()
        store.save(snapshot(refZ1, 1)).written.assert().isTrue()
        store.load(refA1)?.version.assert().isEqualTo(1)

        val sameShardRefs = listOf(refA1, refA2)
        // Control: `_id: { $in: [...] }` alone scatter-gathers across both shards.
        val idOnly = Filters.`in`(MongoSnapshotStore.ID, sameShardRefs.map(MongoSnapshotStore::keyOf))
        shardsOf(collection.find(idOnly).explain()).assert().hasSize(2)
        // Fix (#10716): `loadAllFilter` includes `tenant_id` and `aggregate_id` so `mongos` targets only `initialShard`
        // even though `tenant-a` spans both shards.
        shardsOf(collection.find(store.loadAllFilter(sameShardRefs)).explain()).assert().containsExactly(initialShard)
        store.loadAll(sameShardRefs).keys.assert().containsExactlyInAnyOrder(refA1, refA2)
        // Cross-shard multi-tenant batch returns exact refs with zero cross-product leak (refA1/refA2 excluded).
        store.loadAll(listOf(refAOther, refZ1)).keys.assert().containsExactlyInAnyOrder(refAOther, refZ1)
    }

    @Test
    fun `a type's timer collection stays unsharded, its puts and reads working all the same`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val store = MongoTimerStore(client, MongoLogFixture.DATABASE, context, PARTITIONS)
            .also { it.createSchema() }
        val type = AggregateType(context, "order")
        val owners = idsForAllPartitions(type).map { type.ref("tenant", it) }
        owners.size.assert().isEqualTo(PARTITIONS)
        owners.forEach { store.put(timer(it)).assert().isTrue() }
        assertUnshardedTimers(store)
        store.due((0 until PARTITIONS).toSet(), Long.MAX_VALUE, 100).map { it.owner }.assert()
            .containsExactlyInAnyOrderElementsOf(owners)
        owners.forEach { store.find(it, "k")?.owner.assert().isEqualTo(it) }
    }

    @Test
    fun `a timer collection its operators sharded by partition keeps serving, a read by owner on one shard`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val store = MongoTimerStore(client, MongoLogFixture.DATABASE, context, PARTITIONS)
                .also { it.createSchema() }
            val type = AggregateType(context, "order")
            val owners = idsForAllPartitions(type).map { type.ref("tenant", it) }
            owners.forEach { store.put(timer(it)).assert().isTrue() }
            val timers = client.getDatabase(MongoLogFixture.DATABASE).getCollection(store.collectionName("order"))
            MongoShards.shardLog(client, client.getDatabase(MongoLogFixture.DATABASE), timers, PARTITIONS)
            val namespace = "${MongoLogFixture.DATABASE}.${store.collectionName("order")}"
            keyOf(namespace).assert().isEqualTo(Document("partition", 1))
            // It held timers already, so it is one chunk: split and moved in halves, the timers are on both shards.
            val admin = client.getDatabase("admin")
            val middle = Document("partition", PARTITIONS / 2)
            admin.runCommand(Document("split", namespace).append("middle", middle))
            val here = chunksOf(namespace).first().getString("shard")
            val other = admin.runCommand(Document("listShards", 1)).getList("shards", Document::class.java)
                .map { it.getString("_id") }.first { it != here }
            admin.runCommand(Document("moveChunk", namespace).append("find", middle).append("to", other))
            chunksOf(namespace).mapTo(HashSet()) { it.getString("shard") }.assert().hasSize(2)

            // A start checks its shard key's index, and serves it.
            val restarted = MongoTimerStore(client, MongoLogFixture.DATABASE, context, PARTITIONS)
                .also { it.createSchema() }
            restarted.due((0 until PARTITIONS).toSet(), Long.MAX_VALUE, 100).map { it.owner }.assert()
                .containsExactlyInAnyOrderElementsOf(owners)
            // A read by owner names the owner's partition: it targets one shard.
            val owner = owners.first()
            restarted.find(owner, "k")?.owner.assert().isEqualTo(owner)
            val byOwner = Filters.and(
                Filters.eq("partition", Partitioner.partitionOf(owner, PARTITIONS)),
                Filters.eq("aggregate.tenant_id", owner.tenantId),
                Filters.eq("aggregate.id", owner.id),
                Filters.eq("key", "k"),
            )
            shardsOf(timers.find(byOwner).explain()).assert().hasSize(1)
        }

    @Test
    fun `a new reservation collection is sharded by tenant and the hash of the key's digest, a key read on one shard`(): Unit =
        runBlocking {
            val type = AggregateType(MongoLogFixture.newContext(), "user")
            val store = MongoReservationStore(client, MongoLogFixture.DATABASE)
            val scope = ReservationScope.of(type, "tenant", "name")
            store.replace(scope, scope.digestOf("ahoo"), null, "row").assert().isTrue()
            val name = MongoNames.of("wow_reservation", type.context, type.name)
            keyOf("${MongoLogFixture.DATABASE}.$name").assert()
                .isEqualTo(Document("tenant_id", 1).append("key_digest", "hashed"))
            val collection = client.getDatabase(MongoLogFixture.DATABASE).getCollection(name)
            val byKey = Filters.and(
                Filters.eq("_id", Document("t", "tenant").append("n", "name").append("k", scope.digestOf("ahoo"))),
                Filters.eq("tenant_id", "tenant"),
                Filters.eq("key_digest", scope.digestOf("ahoo")),
            )
            shardsOf(collection.find(byKey).explain()).assert().hasSize(1)
        }

    @Test
    fun `concurrent reserves of the same keys through two routers leave each key one owner`(): Unit = runBlocking {
        val hosts = ConnectionString(WowContainers.mongoUrl).hosts
        assumeTrue(hosts.size > 1, "Needs two mongos routers in wow-test.mongo.url.")
        val routers = hosts.take(2).map { MongoClients.create("mongodb://$it/") }
        try {
            val type = AggregateType(MongoLogFixture.newContext(), "user")
            val stores = routers.map { MongoReservationStore(it, MongoLogFixture.DATABASE) }
            val scope = ReservationScope.of(type, "tenant", "name")
            val keys = (1..KEYS).map { scope.digestOf("key-$it") }
            val won = keys.flatMap { key ->
                (1..OWNERS).map { owner ->
                    async(Dispatchers.IO) {
                        val row = "row of u-$owner"
                        val inserted = stores[owner % stores.size].replace(scope, key, null, row)
                        if (inserted) key to row else null
                    }
                }
            }.awaitAll().filterNotNull()
            won.groupBy({ it.first }, { it.second }).forEach { (key, rows) ->
                rows.assert().hasSize(1)
                stores.forEach { it.read(scope, key, majority = true).assert().isEqualTo(rows.single()) }
            }
            won.map { it.first }.toSet().assert().isEqualTo(keys.toSet())
        } finally {
            routers.forEach { it.close() }
        }
    }

    @Test
    fun `with sharding off a store leaves its collections unsharded`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        MongoEventLog(
            client,
            MongoLogFixture.DATABASE,
            context,
            PARTITIONS,
            options = MongoEventLogOptions(sharding = MongoSharding.NONE),
        )
            .also { it.createSchema() }.createCollection("order")
        MongoSnapshotStore(client, MongoLogFixture.DATABASE, context, sharding = MongoSharding.NONE)
            .createCollection("order")
        keyOf("${MongoLogFixture.DATABASE}.${MongoNames.of("wow_log", context, "order")}").assert().isNull()
        keyOf("${MongoLogFixture.DATABASE}.${MongoSnapshotStore.collectionName(context, "order")}").assert().isNull()
    }

    @Test
    fun `sharding auto refuses a collection whose existing shard_key index differs from Wow's`() {
        val context = MongoLogFixture.newContext()
        MongoSnapshotStore(client, MongoLogFixture.DATABASE, context, sharding = MongoSharding.NONE)
            .createCollection("order")
        val collectionName = MongoSnapshotStore.collectionName(context, "order")
        val collection = client.getDatabase(MongoLogFixture.DATABASE).getCollection(collectionName)
        collection.createIndex(
            Indexes.ascending("tenant_id", "aggregate_id"),
            IndexOptions().name(MongoShards.SHARD_KEY),
        )

        assertThrows<IllegalStateException> {
            MongoSnapshotStore(client, MongoLogFixture.DATABASE, context).createCollection("order")
        }.message.assert().contains("The index shard_key of $collectionName", "its key is")
    }

    private fun keyOf(namespace: String): Document? =
        config.getCollection("collections").find(Filters.eq("_id", namespace)).first()?.get("key", Document::class.java)

    private fun chunksOf(namespace: String): List<Document> {
        val uuid = config.getCollection("collections").find(Filters.eq("_id", namespace)).first()!!["uuid"]
        return config.getCollection("chunks").find(Filters.eq("uuid", uuid)).sort(Sorts.ascending("min")).toList()
    }

    /**
     * The chunks of [namespace], a new log collection of [partitions] partitions, are its ranges
     * ([MongoShards.logChunkBounds]), the first from `MinKey` and the last to `MaxKey`, as many on each shard.
     */
    private fun assertSplitInRanges(namespace: String, partitions: Int) {
        val shardCount = client.getDatabase("admin").runCommand(Document("listShards", 1))
            .getList("shards", Document::class.java).size
        val bounds = MongoShards.logChunkBounds(partitions, shardCount)
        bounds.size.assert().isEqualTo(shardCount * MongoShards.CHUNKS_PER_SHARD)
        val chunks = chunksOf(namespace)
        chunks.map { it.get("min", Document::class.java)["partition"] }.assert()
            .isEqualTo(listOf<Any>(MinKey()) + bounds.drop(1))
        chunks.map { it.get("max", Document::class.java)["partition"] }.assert()
            .isEqualTo(bounds.drop(1) + listOf<Any>(MaxKey()))
        chunks.groupingBy { it.getString("shard") }.eachCount().values.assert()
            .hasSize(shardCount).containsOnly(MongoShards.CHUNKS_PER_SHARD)
    }

    /** [store]'s collection of orders is whole on the database's primary shard, with no index of a shard key. */
    private fun assertUnshardedTimers(store: MongoTimerStore) {
        val name = store.collectionName("order")
        keyOf("${MongoLogFixture.DATABASE}.$name").assert().isNull()
        client.getDatabase(MongoLogFixture.DATABASE).getCollection(name).listIndexes().map { it.getString("name") }
            .toList().assert().isNotEmpty().doesNotContain(MongoShards.SHARD_KEY)
    }

    /** The shards a sharded `find`'s plan reads. */
    private fun shardsOf(explain: Document): List<String> =
        explain.get("queryPlanner", Document::class.java).get("winningPlan", Document::class.java)
            .getList("shards", Document::class.java).map { it.getString("shardName") }

    private fun stream(type: AggregateType, id: String) = EventStreamRecord(
        ref = type.ref("tenant", id),
        version = 1,
        commandId = "command-$id",
        requestId = "request-$id",
        commandType = "${type.context}.order.Create",
        commitTime = 1L,
        events = listOf(EventRecord("${type.context}.order.Created", 1, "{}")),
        scope = Scope.NONE,
        appendId = "append-$id",
    )

    private fun timer(owner: AggregateRef) = Timer(
        id = "$owner#k@1",
        owner = owner,
        key = "k",
        version = 1,
        partition = Partitioner.partitionOf(owner, PARTITIONS),
        rule = ScheduleRule.At(5),
        dueAt = 5,
        target = owner,
        commandType = "${owner.type.context}.order.Cancel",
        body = "{}",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
    )

    private fun snapshot(ref: AggregateRef, version: Int) = SnapshotRecord(
        ref = ref,
        version = version,
        schemaFingerprint = "fingerprint",
        state = "{}",
        firstEventTime = 1L,
        lastEventTime = 1L,
        appendId = "append-$version",
    )

    /** One aggregate id per partition of [type], probing lazily until all [PARTITIONS] are covered. */
    private fun idsForAllPartitions(type: AggregateType): List<String> =
        generateSequence(1) { it + 1 }
            .take(MAX_ID_PROBE)
            .map { "o-$it" }
            .distinctBy { Partitioner.partitionOf(type.ref("tenant", it), PARTITIONS) }
            .take(PARTITIONS)
            .toList()

    private companion object {
        const val PARTITIONS = 8
        const val MAX_ID_PROBE = 10_000
        const val KEYS = 32
        const val OWNERS = 4
        val TTL = 1.minutes
    }
}
