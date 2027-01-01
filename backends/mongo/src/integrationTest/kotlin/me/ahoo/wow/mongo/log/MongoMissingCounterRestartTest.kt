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

package me.ahoo.wow.mongo.log

import com.mongodb.client.model.Filters
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.Partitioner
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * #8736: a missing partition counter under surviving entries is a damaged store, never an empty partition starting at
 * sequence 0. Starting a [MongoEventLog] over a missing counter document (or dropped/emptied counter collection) fails
 * fast without recreating the counter at 0, while genuinely empty partitions and fresh starts still succeed. The log
 * collections are those the database has, whether or not the registry lists them: a restore that lost the counters may
 * have lost the registry's documents too (#11102).
 */
class MongoMissingCounterRestartTest : MongoLogFixtures() {
    @Test
    fun `start refuses a missing partition counter when its partition still holds streams`(): Unit = runBlocking {
        val log = createLog(context, 1)
        for (version in 1..5) {
            log.append(stream("a-$version", 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

        val counters = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(countersCollection(context))
        counters.deleteOne(Filters.eq(MongoEventLog.ID, 0))

        val restarted = MongoEventLog(MongoLogFixture.client, MongoLogFixture.DATABASE, context, 1)
        val refusal = assertThrows<IllegalStateException> { restarted.createSchema() }
        refusal.message.assert()
            .contains(context)
            .contains("partition 0")
            .contains(collection(context, "aggregate"))
            .contains("sequence 5")
            .contains("refusing to recreate the counter at sequence 0")
        counters.find(Filters.eq(MongoEventLog.ID, 0)).first().assert().isNull()
    }

    @Test
    fun `start refuses a dropped counter collection under surviving entries across multiple partitions`(): Unit =
        runBlocking {
            val ctx = MongoLogFixture.newContext("missing-counters")
            val log = MongoLogFixture.log(4, ctx)
            val order = AggregateType(ctx, "order")
            val ref = order.ref("tenant", "o-1")
            val partition = Partitioner.partitionOf(ref, 4)
            log.append(stream(ref)).assert().isInstanceOf(AppendOutcome.Committed::class.java)

            val counters = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(countersCollection(ctx))
            counters.drop()

            val restarted = MongoEventLog(MongoLogFixture.client, MongoLogFixture.DATABASE, ctx, 4)
            val refusal = assertThrows<IllegalStateException> { restarted.createSchema() }
            refusal.message.assert()
                .contains(ctx)
                .contains("partition $partition")
                .contains(collection(ctx, "order"))
                .contains("sequence 1")
            counters.countDocuments().assert().isZero()
        }

    @Test
    fun `start refuses a missing counter when the partition holds only a placeholder`(): Unit = runBlocking {
        val ctx = MongoLogFixture.newContext("placeholder-only")
        val log = MongoLogFixture.log(1, ctx)
        val order = AggregateType(ctx, "order")
        // Voiding a request writes no sequence; appending that request allocates sequence 1, collides on the request
        // key, and leaves a failed placeholder at sequence 1 with no committed streams in the partition.
        log.voidRequest(order.ref("tenant", "a"), "req-void", null)
        log.append(
            stream("a", 1, requestId = "req-void", aggregate = order)
        ).assert().isEqualTo(AppendOutcome.Voided.of(null))

        val counters = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(countersCollection(ctx))
        counters.deleteOne(Filters.eq(MongoEventLog.ID, 0))

        val restarted = MongoEventLog(MongoLogFixture.client, MongoLogFixture.DATABASE, ctx, 1)
        val refusal = assertThrows<IllegalStateException> { restarted.createSchema() }
        refusal.message.assert()
            .contains(ctx)
            .contains("partition 0")
            .contains(collection(ctx, "order"))
            .contains("sequence 1")
        counters.find(Filters.eq(MongoEventLog.ID, 0)).first().assert().isNull()
    }

    @Test
    fun `start refuses an emptied counter collection under ddl validate and ddl none when entries survive`(): Unit =
        runBlocking {
            val ctx = MongoLogFixture.newContext("validate-empty")
            val log = MongoLogFixture.log(1, ctx)
            log.append(stream("a", 1, aggregate = AggregateType(ctx, "order")))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)

            val counters = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(countersCollection(ctx))
            counters.deleteMany(Filters.empty())

            listOf(Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                val restarted = MongoEventLog(
                    MongoLogFixture.client,
                    MongoLogFixture.DATABASE,
                    ctx,
                    1,
                    options = MongoEventLogOptions(ddl = ddl),
                )
                assertThrows<IllegalStateException> { restarted.createSchema() }.message.assert()
                    .contains(ctx)
                    .contains("partition 0")
                    .contains("refusing to recreate the counter at sequence 0")
                counters.countDocuments().assert().isZero()
            }
        }

    @Test
    fun `start recreates a missing counter for a genuinely empty partition while another partition holds entries`(): Unit =
        runBlocking {
            val ctx = MongoLogFixture.newContext("empty-partition")
            val log = MongoLogFixture.log(2, ctx)
            val order = AggregateType(ctx, "order")
            val ref = generateSequence(0) { it + 1 }.map { order.ref("tenant", "o-$it") }
                .first { Partitioner.partitionOf(it, 2) == 0 }
            log.append(stream(ref)).assert().isInstanceOf(AppendOutcome.Committed::class.java)

            // Partition 1 has no entries at all; deleting its counter can be recreated cleanly at sequence 0.
            val counters = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(countersCollection(ctx))
            counters.deleteOne(Filters.eq(MongoEventLog.ID, 1))

            val restarted = MongoEventLog(MongoLogFixture.client, MongoLogFixture.DATABASE, ctx, 2)
            restarted.createSchema()
            restarted.head(0).assert().isEqualTo(1L)
            restarted.head(1).assert().isNull()
        }

    @Test
    fun `start refuses a log that lost its registry documents and its counters while a collection holds entries`() {
        // A collection's name whole, then cut and hashed within its aggregate, then within its context.
        val order = AggregateType(MongoLogFixture.newContext("lost"), ORDER)
        val longAggregate = AggregateType(MongoLogFixture.newContext("lost"), "a".repeat(80))
        val longContext = AggregateType(longContext(), ORDER)
        listOf(order, longAggregate, longContext).forEach { type ->
            commit(type, versions = 2)
            loseRegistry(type.context)
            loseCounters(type.context)

            Ddl.entries.forEach { ddl -> refusedStart(type.context, ddl, collectionOf(type), "sequence 2") }
            counters(type.context).countDocuments().assert().isZero()
            // A refused start records no partition count: a restore that inserts what is missing would keep it.
            registry().find(Filters.eq("_id", marker(type.context))).first().assert().isNull()
        }
    }

    @Test
    fun `start refuses a log whose registry, counters and format records are gone, never telling to start with auto`() {
        val type = AggregateType(MongoLogFixture.newContext("lost"), ORDER)
        val database = MongoLogFixture.newContext("lost_formats")
        commit(type, database = database)
        listOf(MongoEventLog.REGISTRY, countersCollection(type.context), MongoFormat.COLLECTION).forEach {
            MongoLogFixture.client.getDatabase(database).getCollection(it).drop()
        }
        listOf(Ddl.VALIDATE, Ddl.NONE, Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
            refusedStart(type.context, ddl, collectionOf(type), "sequence 1", database = database)
        }
        MongoLogFixture.client.getDatabase(database).listCollectionNames().toList()
            .assert().doesNotContain(MongoEventLog.REGISTRY, countersCollection(type.context))
    }

    @Test
    fun `start refuses a missing counter for an entry of the one collection the registry lost`() {
        val context = MongoLogFixture.newContext("partial")
        MongoLogFixture.log(1, context, listOf(ORDER))
        val cart = AggregateType(context, "cart")
        commit(cart)
        registry().deleteOne(Filters.eq("_id", collectionOf(cart))).deletedCount.assert().isOne()
        loseCounters(context)

        Ddl.entries.forEach { ddl -> refusedStart(context, ddl, collectionOf(cart), "sequence 1") }
        counters(context).countDocuments().assert().isZero()
    }

    @Test
    fun `start names a lost counter under entries as that, not as another partition count`(): Unit = runBlocking {
        val type = AggregateType(MongoLogFixture.newContext("lost-one"), ORDER)
        val last = type.refOf(partition = 1)
        MongoLogFixture.log(2, type.context).append(stream(last))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        loseRegistry(type.context)
        counters(type.context).deleteOne(Filters.eq("_id", 1)).deletedCount.assert().isOne()

        refusedStart(type.context, Ddl.AUTO, collectionOf(type), "partition 1", partitions = 2)
        registry().find(Filters.eq("_id", marker(type.context))).first().assert().isNull()

        // Nor does a start of fewer partitions than the log had pass over the entries of those it does not name.
        loseCounters(type.context)
        refusedStart(type.context, Ddl.AUTO, collectionOf(type), "partition 1", partitions = 1)
        counters(type.context).countDocuments().assert().isZero()
    }

    @Test
    fun `start with fewer partitions refuses a lost trailing counter and marker while higher-partition entries survive`():
        Unit = runBlocking {
        val type = AggregateType(MongoLogFixture.newContext("lost-trailing"), ORDER)
        val first = type.refOf(partition = 0)
        val last = type.refOf(partition = 1)
        val log = MongoLogFixture.log(2, type.context)
        log.append(stream(first)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.append(stream(last)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        loseRegistry(type.context)
        counters(type.context).deleteOne(Filters.eq("_id", 1)).deletedCount.assert().isOne()
        val before = sequences(type.context)
        before.keys.assert().isEqualTo(setOf(0))

        Ddl.entries.forEach { ddl ->
            refusedStart(
                type.context,
                ddl,
                collectionOf(type),
                "partition 1",
                partitions = 1,
                refusal = "refusing to start with 1 partitions",
            )
            registry().find(Filters.eq("_id", marker(type.context))).first().assert().describedAs("$ddl").isNull()
        }
        sequences(type.context).assert().isEqualTo(before)
    }

    @Test
    fun `start with fewer partitions refuses surviving higher-partition entries when format records were also lost`():
        Unit = runBlocking {
        val type = AggregateType(MongoLogFixture.newContext("lost-trailing-fmt"), ORDER)
        val database = MongoLogFixture.newContext("lost_trailing_fmt")
        val log = MongoEventLog(MongoLogFixture.client, database, type.context, 2).also { it.createSchema() }
        log.append(stream(type.refOf(partition = 1))).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val db = MongoLogFixture.client.getDatabase(database)
        db.getCollection(MongoEventLog.REGISTRY).drop()
        db.getCollection(MongoFormat.COLLECTION).drop()
        db.getCollection(countersCollection(type.context)).deleteOne(Filters.eq("_id", 1)).deletedCount.assert().isOne()

        listOf(Ddl.VALIDATE, Ddl.NONE, Ddl.AUTO).forEach { ddl ->
            refusedStart(
                type.context,
                ddl,
                collectionOf(type),
                "partition 1",
                partitions = 1,
                database = database,
                refusal = "refusing to start with 1 partitions",
            )
            db.getCollection(MongoEventLog.REGISTRY).find(Filters.eq("_id", marker(type.context))).first()
                .assert().describedAs("$ddl").isNull()
        }
    }

    @Test
    fun `start with intact counters and lost marker refuses a lower partition count as repartition`() {
        val type = AggregateType(MongoLogFixture.newContext("intact-no-marker"), ORDER)
        MongoLogFixture.log(4, type.context)
        registry().deleteOne(Filters.eq("_id", marker(type.context))).deletedCount.assert().isOne()

        val restarted = MongoEventLog(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context, 2)
        assertThrows<IllegalStateException> { restarted.createSchema() }.message.assert()
            .contains(type.context, "4 partitions, not 2")
        registry().find(Filters.eq("_id", marker(type.context))).first().assert().isNull()
    }

    @Test
    fun `start checks recorded format of counters and registry before reading them`() {
        val countersOnly = AggregateType(MongoLogFixture.newContext("future-ctrs"), ORDER)
        val database = MongoLogFixture.newContext("future_fmt")
        val db = MongoLogFixture.client.getDatabase(database)
        commit(countersOnly, database = database)
        val countersName = countersCollection(countersOnly.context)
        // Deleting the counter leaves surviving entries so checkNoSurvivingEntries would refuse first without checkRecorded.
        db.getCollection(countersName).deleteMany(Filters.empty()).deletedCount.assert().isPositive()
        db.getCollection(MongoFormat.COLLECTION).replaceOne(
            Filters.eq("_id", countersName),
            Document("_id", countersName).append("version", MongoEventLog.FORMAT + 1),
        )
        assertThrows<IllegalStateException> {
            MongoEventLog(MongoLogFixture.client, database, countersOnly.context, 1).createSchema()
        }.message.assert().contains("$countersName is stored in format 2")

        val registryFuture = AggregateType(MongoLogFixture.newContext("future-reg"), ORDER)
        val registryDb = MongoLogFixture.newContext("future_reg_db")
        val regDb = MongoLogFixture.client.getDatabase(registryDb)
        commit(registryFuture, database = registryDb)
        regDb.getCollection(countersCollection(registryFuture.context)).deleteMany(Filters.empty())
            .deletedCount.assert().isPositive()
        regDb.getCollection(MongoFormat.COLLECTION).replaceOne(
            Filters.eq("_id", MongoEventLog.REGISTRY),
            Document("_id", MongoEventLog.REGISTRY).append("version", MongoEventLog.FORMAT + 1),
        )
        assertThrows<IllegalStateException> {
            MongoEventLog(MongoLogFixture.client, registryDb, registryFuture.context, 1).createSchema()
        }.message.assert().contains("${MongoEventLog.REGISTRY} is stored in format 2")
    }

    @Test
    fun `start with fewer partitions refuses non-contiguous higher counter ids when the partition marker is lost`():
        Unit = runBlocking {
        val type = AggregateType(MongoLogFixture.newContext("non-contig-ctrs"), ORDER)
        MongoLogFixture.log(4, type.context)
        registry().deleteOne(Filters.eq("_id", marker(type.context))).deletedCount.assert().isOne()
        counters(type.context).deleteMany(Filters.`in`("_id", 0, 1)).deletedCount.assert().isEqualTo(2L)

        val restarted = MongoEventLog(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context, 2)
        assertThrows<IllegalStateException> { restarted.createSchema() }.message.assert()
            .contains(type.context, "4 partitions, not 2")
        counters(type.context).find(Filters.`in`("_id", 0, 1)).first().assert().isNull()
        registry().find(Filters.eq("_id", marker(type.context))).first().assert().isNull()
    }

    @Test
    fun `start with fewer partitions refuses a missing middle counter even when a higher counter still exists`():
        Unit = runBlocking {
        val type = AggregateType(MongoLogFixture.newContext("lost-middle"), ORDER)
        val log = MongoLogFixture.log(4, type.context)
        val inPartition1 = generateSequence(0) { it + 1 }.map { type.ref("tenant", "p1-$it") }
            .first { Partitioner.partitionOf(it, 4) == 1 }
        val inPartition2 = generateSequence(0) { it + 1 }.map { type.ref("tenant", "p2-$it") }
            .first { Partitioner.partitionOf(it, 4) == 2 }
        log.append(stream(inPartition1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.append(stream(inPartition2)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        loseRegistry(type.context)
        counters(type.context).deleteMany(Filters.`in`("_id", 1, 3)).deletedCount.assert().isEqualTo(2L)

        refusedStart(type.context, Ddl.AUTO, collectionOf(type), "partition 1", partitions = 1)
        registry().find(Filters.eq("_id", marker(type.context))).first().assert().isNull()
    }

    @Test
    fun `start writes the lost counters over collections that hold no entry, voids aside`(): Unit = runBlocking {
        val type = AggregateType(MongoLogFixture.newContext("lost-empty"), ORDER)
        MongoLogFixture.log(2, type.context, listOf(ORDER, "cart"))
            .voidRequest(type.ref("tenant", "void"), "req-void", null)
        loseRegistry(type.context)
        loseCounters(type.context)

        val restarted = MongoLogFixture.log(2, type.context)
        sequences(type.context).assert().isEqualTo(mapOf(0 to 0L, 1 to 0L))
        restarted.append(stream("a", 1, aggregate = type)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    @Test
    fun `start is not refused for the entries of another context's collection`() {
        val context = MongoLogFixture.newContext("siblings")
        // The name alone tells these from the context's own, so their registry documents are gone too.
        listOf("$context-other", "${context}x", "$context-a").forEach { other ->
            commit(AggregateType(other, ORDER))
            loseRegistry(other)
        }
        MongoLogFixture.log(2, context)
        sequences(context).assert().isEqualTo(mapOf(0 to 0L, 1 to 0L))

        // Cut and hashed within the context, two contexts' names are of one shape: the registry tells whose one is.
        val long = longContext()
        val sibling = AggregateType(long + "x", ORDER)
        commit(sibling)
        MongoLogFixture.log(2, long)
        sequences(long).assert().isEqualTo(mapOf(0 to 0L, 1 to 0L))

        // Without its document it cannot be told whose entries it holds, which is refused.
        loseRegistry(sibling.context)
        loseCounters(long)
        refusedStart(long, Ddl.AUTO, collectionOf(sibling), "sequence 1", partitions = 2)
        counters(long).countDocuments().assert().isZero()
    }

    /** A context so long that every log collection's name is cut and hashed within it. */
    private fun longContext() = MongoLogFixture.newContext("lost") + "-" + "c".repeat(40)

    private fun collectionOf(type: AggregateType) = MongoNames.of(MongoEventLog.PREFIX, type.context, type.name)

    private fun counters(context: String, database: String = MongoLogFixture.DATABASE) =
        MongoLogFixture.client.getDatabase(database).getCollection(countersCollection(context))

    private fun registry() =
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(MongoEventLog.REGISTRY)

    private fun marker(context: String) = countersCollection(context) + MongoEventLog.PARTITIONS_MARKER

    /** The sequence of each partition's counter. */
    private fun sequences(context: String): Map<Int, Long> =
        counters(context).find().toList().associate { it.getInteger("_id") to it.getLong("sequence") }

    /** An aggregate of this type in [partition] of two. */
    private fun AggregateType.refOf(partition: Int) = generateSequence(0) { it + 1 }.map { ref("tenant", "o-$it") }
        .first { Partitioner.partitionOf(it, 2) == partition }

    /** Commits [versions] streams of an aggregate of [type] to a log of one partition. */
    private fun commit(type: AggregateType, versions: Int = 1, database: String = MongoLogFixture.DATABASE) {
        val log = MongoEventLog(MongoLogFixture.client, database, type.context, 1).also { it.createSchema() }
        for (version in 1..versions) {
            runBlocking { log.append(stream("a", version, aggregate = type)) }
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
    }

    /** Deletes every document of [context] in the registry, its partition count among them. */
    private fun loseRegistry(context: String) {
        registry().deleteMany(
            Filters.or(Filters.eq(MongoEventLog.CONTEXT, context), Filters.eq("_id", marker(context))),
        ).deletedCount.assert().isGreaterThan(1)
    }

    private fun loseCounters(context: String) {
        counters(context).deleteMany(Filters.empty()).deletedCount.assert().isPositive()
    }

    /** A start of [context]'s log under [ddl] is refused, naming [collection] and [said], and never as a first start. */
    private fun refusedStart(
        context: String,
        ddl: Ddl,
        collection: String,
        said: String,
        partitions: Int = 1,
        database: String = MongoLogFixture.DATABASE,
        refusal: String = "refusing to recreate the counter at sequence 0",
    ) {
        val options = MongoEventLogOptions(ddl = ddl)
        val log = MongoEventLog(MongoLogFixture.client, database, context, partitions, options = options)
        assertThrows<IllegalStateException>("$context under $ddl") { log.createSchema() }.message.assert()
            .contains(context, collection, said, refusal)
            .doesNotContain("ddl auto")
    }

    private companion object {
        const val ORDER = "order"
    }
}
