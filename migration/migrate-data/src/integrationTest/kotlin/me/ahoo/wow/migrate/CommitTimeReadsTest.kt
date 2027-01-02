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

package me.ahoo.wow.migrate

import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.migrate.example.NineXExample
import org.bson.BsonTimestamp
import org.bson.Document
import org.bson.types.ObjectId
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.util.Date

/**
 * #10394: the passes that read a 9.x store by commit time, over what a person changed in it. A stream whose `createTime`
 * no range holds is read all the same: brought in when it can be, else refused by its name. One of an instance the map
 * excludes is not read, whatever it holds. Each pass ends, and reads no more of the store than its pages.
 */
@Timeout(60)
class CommitTimeReadsTest {
    private val database = NineXMongoStore.example()
    private val streams = database.getCollection("order_event_stream")
    private val source = MongoNineXEventSource(database)
    private val order = NineXAggregate("example-service", "order")
    private val log = InMemoryEventLog(4)
    private val checkpoints = InMemoryCheckpointRepository()
    private val excluding = NineXExample.planExcluding("changed")
    private val started = System.currentTimeMillis()

    private fun importer(plan: MigrationPlan = NineXExample.plan, pageSize: Int = 500) =
        EventStreamImporter(source, plan, { log }, checkpoints, ImportOptions(pageSize = pageSize))

    private fun coverage(plan: MigrationPlan = NineXExample.plan) =
        ImportCoverage(source, plan, { log }, checkpoints, CoverageOptions(marginMillis = 0))

    private fun insert(id: String, createTime: Any?, version: Any? = 1, streamId: Any = "s-$id") {
        NineXMongoStore.insert(database, NineXExample.resource("order-stream-v1.json")) {
            it.append(
                "_id",
                streamId
            ).append("aggregateId", id).append("commandId", "c-$id").append("requestId", "r-$id")
                .append("version", version).append("createTime", createTime)
            if (createTime == ABSENT) it.remove("createTime")
        }
    }

    private suspend fun versionsOf(id: String): List<Int> =
        log.read(NineXExample.orderModel.type.ref("(0)", id)).toList().map { it.version }

    @Test
    fun `a commit time that is no number is refused by its stream's name, in every pass`(): Unit = runBlocking {
        importer().importAll(order)
        importer().tailOnce(order)
        val noNumber = "not a whole number a Long holds."
        mapOf(
            null to " has no createTime.",
            ABSENT to " has no createTime.",
            Double.NaN to " has createTime \"NaN\", $noNumber",
            Double.POSITIVE_INFINITY to " has createTime \"Infinity\", $noNumber",
            Double.NEGATIVE_INFINITY to " has createTime \"-Infinity\", $noNumber",
            "2026" to " has createTime \"2026\", $noNumber",
            listOf(1L, started + 1) to " has createTime [1,${started + 1}], $noNumber",
            BsonTimestamp(3, 1) to ": Unsupported BSON value of type org.bson.BsonTimestamp",
        ).forEach { (createTime, why) ->
            insert("changed", createTime)
            listOf<suspend () -> Unit>(
                { importer().tailOnce(order) },
                { importer().importAll(order) },
                { coverage().check(order) },
            ).forEach { pass ->
                assertThrows<MigrationException> { runBlocking { pass() } }.message.assert().describedAs("$createTime")
                    .startsWith("9.x stream s-changed$why")
            }
            streams.deleteOne(Filters.eq("_id", "s-changed"))
        }
    }

    /** The import takes a date for the time it is, as it did; MongoDB holds it in no range of numbers. */
    @Test
    fun `a commit time that is a date is brought in, with every stream around it`(): Unit = runBlocking {
        importer().importAll(order)
        listOf(started - 9_000_000, started + 15, started + 99).forEachIndexed { run, time ->
            val ids = listOf("before-$run", "date-$run", "after-$run")
            insert(ids[0], started + 10)
            insert(ids[1], Date(time))
            insert(ids[2], started + 20)
            importer(pageSize = 3).tailOnce(order)
            ids.forEach { versionsOf(it).assert().describedAs(it).containsExactly(1) }
            coverage().check(order).missing.assert().isEqualTo(0)
        }
    }

    @Test
    fun `more dates than a page are refused, with the name of one`(): Unit = runBlocking {
        importer().importAll(order)
        listOf("a", "b", "c").forEach { insert(it, Date(started)) }
        assertThrows<MigrationException> { source.unplaced(order, 2, emptySet()) }.message.assert().isEqualTo(
            "More than 2 9.x streams of example-service.order, 9.x stream s-a among them, record a createTime that is " +
                "no number or an _id that is no text, as 9.x writes them: correct them in the 9.x store, or read them " +
                "all with a pageSize above their number.",
        )
        source.unplaced(order, 2, setOf("a")).map { it.id }.assert().containsExactlyInAnyOrder("s-b", "s-c")
    }

    /** As mongosh gives a stream inserted without its `_id`: it sorts after every text of its commit time. */
    @Test
    fun `a stream whose id is no text is brought in, and the pass ends`(): Unit = runBlocking {
        importer().importAll(order)
        insert("text", started + 1)
        insert("object", started + 1, streamId = ObjectId())
        listOf(1, 2, 500).forEach { pageSize ->
            importer(pageSize = pageSize).tailOnce(order)
            listOf("text", "object").forEach { versionsOf(it).assert().containsExactly(1) }
        }
        coverage().check(order).also {
            it.missing.assert().isEqualTo(0)
            it.instances.assert().isEqualTo(2)
            it.streams.assert().isEqualTo(2)
        }
        insert("number", started + 1, streamId = 5)
        assertThrows<MigrationException> { runBlocking { importer().tailOnce(order) } }.message.assert().isEqualTo(
            "A 9.x stream has the _id 5 (Integer), no text, as 9.x writes it: correct it in the 9.x store.",
        )
    }

    @Test
    fun `a stream read apart is held to the check's end, counted once, and moves no checkpoint`(): Unit = runBlocking {
        importer().importAll(order)
        insert("placed", started + 1, streamId = ObjectId())
        insert("ahead", Date(started + 9_000_000))
        importer().tailOnce(order)
        checkpoints.load().of(order)!!.let { it.tailedTo.assert().isEqualTo(it.startedAt) }
        // Committed since the tail's pass, which the next one reads: the check ends before it.
        insert("later", started + 5_000, streamId = ObjectId())
        insert("later-date", Date(started + 5_000))
        coverage().check(order).also {
            it.missing.assert().isEqualTo(0)
            it.streams.assert().isEqualTo(1)
        }
        importer().tailOnce(order)
        listOf("placed", "ahead", "later", "later-date").forEach { versionsOf(it).assert().containsExactly(1) }
    }

    /** The parser reads an id that is no text as the empty one, and one mongosh made as its text. */
    @Test
    fun `an excluded id is left out however it is stored, and another that is no text is refused`(): Unit = runBlocking {
        val hex = "65f0c0c0c0c0c0c0c0c0c0c0"
        val exclusions = listOf(RefusedIds.EMPTY, hex).map {
            Exclusion(aggregate = "example-service.order", reason = "Broken", stream = it)
        }
        val plan = MigrationPlan(NineXExample.map.copy(excluded = exclusions), NineXExample.manifest)
        importer(plan).importAll(order)
        insert("later", started + 1)
        listOf(null, 5, true, Date(1), ObjectId(hex)).forEach { stored ->
            insert("changed", started + 2.5)
            streams.updateOne(Filters.eq("_id", "s-changed"), Updates.set("aggregateId", stored))
            importer(plan).tailOnce(order)
            versionsOf("later").assert().containsExactly(1)
            coverage(plan).check(order).missing.assert().isEqualTo(0)
            source.changedSince(order, started, plan.excludedIds(order)).keys.map { it.id }.assert()
                .containsExactly("later")
            streams.deleteOne(Filters.eq("_id", "s-changed"))
        }
        insert("changed", started + 2)
        streams.updateOne(Filters.eq("_id", "s-changed"), Updates.set("aggregateId", 5))
        assertThrows<MigrationException> { source.changedSince(order, started, emptySet()) }.message.assert().isEqualTo(
            "9.x stream s-changed has the aggregateId 5 (Integer), no text, as 9.x writes it: correct it in the 9.x store.",
        )
    }

    @Test
    fun `an excluded instance stops neither the tail nor compare`(): Unit = runBlocking {
        source.ensureCommitTimeIndex(order)
        importer(excluding).importAll(order)
        val printed = mutableListOf<String>()
        val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))
        val comparison = StateComparison(
            MongoNineXSnapshotSource(database),
            source,
            excluding,
            models,
            { log },
            checkpoints,
            codec = EventCodec(),
            report = { printed += it },
        )
        comparison.compare(order).passed.assert().isTrue()
        insert("later", started + 1)
        listOf<Pair<Any?, Any?>>(
            1 to null,
            1 to "2026",
            1 to started + 9_000.5,
            "3" to started + 2,
            2.5 to started + 2,
        ).forEach { (version, at) ->
            insert("changed", at, version)
            importer(excluding).tailOnce(order)
            versionsOf("later").assert().containsExactly(1)
            versionsOf("changed").assert().isEmpty()
            coverage(excluding).check(order).passed.assert().isTrue()
            printed.clear()
            comparison.compare(order).passed.assert().isTrue()
            printed.joinToString().assert().contains("compared again").doesNotContain("in full again")
            streams.deleteOne(Filters.eq("_id", "s-changed"))
        }
    }

    @Test
    fun `a stream that records no aggregate id is of the empty one, and excluded with it`(): Unit = runBlocking {
        val emptyExcluded = NineXExample.planExcluding(RefusedIds.EMPTY)
        importer(emptyExcluded).importAll(order)
        insert("later", started + 1)
        insert("changed", "2026")
        streams.updateOne(Filters.eq("_id", "s-changed"), Document("\$unset", Document("aggregateId", "")))
        importer(emptyExcluded).tailOnce(order).imported.assert().isEqualTo(1)
        source.changedSince(order, started, setOf("")).keys.map { it.id }.assert().containsExactly("later")
    }

    @Test
    fun `a page reads its own streams alone, and the look for what no range holds reads none`(): Unit = runBlocking {
        assumeFalse(NineXMongoStore.sharded, "a mongos keeps no profile")
        source.ensureCommitTimeIndex(order)
        for (at in 1..60) {
            insert("o-$at", started + at)
        }
        val until = source.lastCommitted(order)
        val after = NineXPosition(started + 30, "s-o-30")
        database.runCommand(Document("profile", 2))
        source.committedSince(order, started, after, 10, until, setOf("changed")).map { it.createTime - started }
            .assert().isEqualTo((31L..40L).toList())
        source.unplaced(order, 10, setOf("changed")).assert().isEmpty()
        database.runCommand(Document("profile", 0))
        database.getCollection("system.profile").find(Filters.eq("command.find", "order_event_stream")).toList()
            .map { it.getInteger("docsExamined") }.assert().hasSize(2).satisfiesExactly(
                { it.assert().isBetween(10, 12) },
                { it.assert().isEqualTo(0) },
            )
    }

    private companion object {
        /** The commit time of a stream whose document has none. */
        const val ABSENT = "(absent)"
    }
}
