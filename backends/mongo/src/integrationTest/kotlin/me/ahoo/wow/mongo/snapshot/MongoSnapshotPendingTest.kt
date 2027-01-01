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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.snapshot.PendingSnapshots
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import org.bson.Document
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.random.Random

/**
 * [MongoSnapshotStore.pending] passes a collection of snapshots already rewritten in steps along its key (#10695): no
 * command reads more documents than its step asks for, so none grows with the collection and each ends within the
 * store's operation timeout. The collections here are larger than two steps, at the store's own step.
 */
class MongoSnapshotPendingTest {
    private val name = "wow_snap_pending_${UUID.randomUUID().toString().take(8)}"
    private val database = MongoLogFixture.client.getDatabase(name)
    private val type = AggregateType("shop", "order")
    private val store = MongoSnapshotStore(MongoLogFixture.client, name, type.context)

    /** The keys of the collection, in the store's order: three tenants', so a step crosses from one to the next. */
    private val keys: List<AggregateRef> =
        (0 until SNAPSHOTS).map { index ->
            val tenant = index * TENANTS / SNAPSHOTS
            type.ref("tenant-$tenant", "id-%05d".format(index))
        }

    @AfterEach
    fun drop() {
        database.drop()
    }

    /** Saves a snapshot of each key, at epoch 1 those [pending] says and at epoch 2 the others, in any order. */
    private suspend fun stored(pending: (Int) -> Boolean) {
        store.prepare(type)
        store.replace(
            type,
            before = null,
            after = SnapshotTable(
                revision = 2,
                accessSchema = "",
                epoch = 2,
                rebuilding = true,
                backfilled = false,
                fill = SnapshotFill.SUBSCRIPTION,
            ),
        ).assert().isTrue()
        val snapshots = keys.mapIndexed { index, ref ->
            SnapshotRecord(
                ref = ref,
                version = 1,
                schemaFingerprint = "fingerprint",
                state = STATE,
                firstEventTime = 0,
                lastEventTime = 0,
                stateRevision = if (pending(index)) 1 else 2,
                epoch = if (pending(index)) 1 else 2,
                appendId = "append-1",
            )
        }
        store.saveAll(snapshots.shuffled(Random(SNAPSHOTS))).assert().allMatch { it.written }
    }

    /**
     * The reads of the collection [block] runs, as the profiler recorded them, each a step's whole read; none on a
     * sharded cluster, whose mongos keeps no profile.
     */
    private fun profiled(block: () -> Unit): List<Document> {
        if (MongoLogFixture.sharded) {
            block()
            return emptyList()
        }
        database.runCommand(Document("profile", 2))
        try {
            block()
        } finally {
            database.runCommand(Document("profile", 0))
        }
        val collection = "$name.${MongoSnapshotStore.collectionName(type.context, type.name)}"
        val reads = Document("\$in", listOf("query", "getmore"))
        return database.getCollection("system.profile")
            .find(Document("op", reads).append("ns", collection)).sort(Document("\$natural", 1)).toList()
    }

    /** That every step the store took read, along `_id`, no more documents than it asked for, in one command. */
    private fun assertStepsBounded(steps: List<Document>) {
        steps.forEach { step ->
            val limit = step.get("command", Document::class.java)["limit"] as Int
            listOf("docsExamined", "keysExamined").forEach {
                (step[it] as Number).toInt().assert().describedAs("$it of ${step.toJson()}").isLessThanOrEqualTo(limit)
            }
            step.getString("op").assert().isEqualTo("query")
            step.getString("planSummary").assert().isEqualTo("IXSCAN { _id: 1 }")
            step.getBoolean("hasSortStage", false).assert().isFalse()
        }
    }

    @Test
    fun `the last snapshot of a rewritten collection is found from the first key, no command reading past its step`():
        Unit = runBlocking {
        stored { it == SNAPSHOTS - 1 }
        var found = emptyList<AggregateRef>()

        val steps = profiled { found = runBlocking { store.pending(type, 2, limit = PAGE).map { it.ref } } }

        found.assert().containsExactly(keys.last())
        assertStepsBounded(steps)
        if (!MongoLogFixture.sharded) {
            steps.map { it.get("command", Document::class.java)["limit"] }.assert().isEqualTo(STEPS)
            steps.sumOf { (it["docsExamined"] as Number).toInt() }.assert().isEqualTo(SNAPSHOTS)
        }
    }

    @Test
    fun `the pages of a collection partly rewritten list every pending snapshot once, in key order`(): Unit =
        runBlocking {
            val sparse = { index: Int -> index % 7 == 0 || index in 2_500..2_900 }
            stored(sparse)
            var pages = emptyList<List<AggregateRef>>()

            val steps = profiled {
                pages = generateSequence(runBlocking { store.pending(type, 2, limit = PAGE).map { it.ref } }) { page ->
                    page.lastOrNull()?.let { last ->
                        runBlocking { store.pending(type, 2, last, PAGE).map { it.ref } }
                    }
                }.toList()
            }

            pages.dropLast(2).assert().allMatch { it.size == PAGE }
            pages.flatten().assert().isEqualTo(keys.filterIndexed { index, _ -> sparse(index) })
            assertStepsBounded(steps)
        }

    private companion object {
        /** The first step, two whole ones of the store's own size, and a last one that finds the table's end. */
        const val SNAPSHOTS = 2 * PendingSnapshots.STEP + 300
        const val TENANTS = 3

        /** A rebuild's page. */
        const val PAGE = 100

        /** What the steps past a rewritten table ask for: the page alone first, all it takes while each is pending. */
        val STEPS = listOf(PAGE) + List(3) { PendingSnapshots.STEP }

        const val STATE = """{"status":"PAID","total":42,"note":"a state of an ordinary size, as an order's would be"}"""
    }
}
