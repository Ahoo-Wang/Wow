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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.runtime.access.ClaimEpochs
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.hours

/**
 * The access attributes of a snapshot whose state a node computed without a field of the events, from which it would
 * derive others than the aggregate's: those the last stream holds, else none, whoever writes it; and what lacks less
 * stays, whatever attributes the two hold.
 */
class PartialSnapshotAccessTest {
    class Document(val id: String) {
        var department: String? = null
    }

    data class Moved(val department: String)

    /** The later release's event, of the name [Moved] has in the older one. */
    data class Relocated(val department: String, val effective: String? = null)

    private val department = AccessAttribute.single<Document, String>("department", String::class.java)

    private val older: AggregateModel<Document> = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        evolve<Moved>(MOVED) { department = it.department }
        access(department) { it.department }
    }

    private val newer: AggregateModel<Document> = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        evolve<Relocated>(MOVED) { department = it.effective ?: it.department }
        access(department) { it.department }
    }

    private val codec = EventCodec()
    private val log = InMemoryEventLog(partitions = 1)
    private val store = InMemorySnapshotStore()
    private val scope = Scope("alice")

    private fun ref(id: String) = older.type.ref("t", id)

    /** Appends the first stream of [id], a move to `sales`, in effect to [effective], stored with [access]. */
    private suspend fun moved(id: String, effective: String?, access: Map<String, Any?>?): EventStreamRecord {
        val body = effective?.let { """{"department":"sales","effective":"$it"}""" } ?: """{"department":"sales"}"""
        log.append(
            EventStreamRecord(
                ref = ref(id),
                version = 1,
                commandId = "c-$id",
                requestId = "r-$id",
                commandType = "office.document.Move",
                commitTime = 1,
                events = listOf(EventRecord(MOVED, 1, body)),
                scope = scope,
                access = access?.let { AccessValues.ofStream(it, scope) },
            ),
        )
        return log.read(ref(id)).first()
    }

    /** The snapshot `wow.snapshot` of the older release writes of [stream]. */
    private suspend fun writtenOf(stream: EventStreamRecord): SnapshotRecord {
        val subscription =
            SnapshotSubscription("office", listOf(older), store, Kernel(log, codec), log, codec).subscription
        subscription.handle(subscription.decoder.decode(stream, LogPosition(0, 1), null))
        return checkNotNull(store.load(stream.ref))
    }

    private suspend fun rebuiltBy(model: AggregateModel<*>, id: String): SnapshotRecord =
        RebuiltSnapshots(Kernel(log, codec), codec, log).recordOf(model, ref(id))!!

    @Test
    fun `a partial state's snapshot holds its stream's attributes when they are the model's, else none`(): Unit =
        runBlocking {
            val none = emptyMap<String, Any?>()
            val held = mapOf<String, Any?>("department" to "finance")
            val streams = listOf<Pair<Map<String, Any?>?, Map<String, Any?>>>(
                null to none,
                held to held,
                // Of another model of the type: names this one does not declare.
                mapOf<String, Any?>("region" to "eu") to none,
            )
            streams.forEachIndexed { index, (access, expected) ->
                val stream = moved("partial-$index", effective = "finance", access = access)
                writtenOf(stream).let {
                    it.incomplete.assert().isTrue()
                    it.access.assert().isEqualTo(expected)
                }
                rebuiltBy(older, "partial-$index").access.assert().isEqualTo(expected)
                // The release that knows the field derives the aggregate's own.
                rebuiltBy(newer, "partial-$index").access.assert().isEqualTo(held)
            }
        }

    @Test
    fun `a whole state's snapshot holds what the state derives, whatever its stream lacks`(): Unit = runBlocking {
        val stream = moved("whole", effective = null, access = null)
        writtenOf(stream).let {
            it.incomplete.assert().isFalse()
            it.access.assert().isEqualTo(mapOf("department" to "sales"))
        }
        rebuiltBy(older, "whole").access.assert().isEqualTo(mapOf("department" to "sales"))
    }

    /** The per-aggregate rebuild of a node of the older release. */
    private suspend fun rebuild(id: String): Boolean {
        val membership =
            ModelMembership(LeaseGroup.of("svc", "office"), "node", listOf(older), InMemoryLeaseStore(), 2.hours)
        membership.heartbeat()
        return SnapshotTargetRebuild(
            targets = SnapshotTargets.single(store),
            records = RebuiltSnapshots(Kernel(log, codec), codec, log),
            membership = membership,
            epochs = ClaimEpochs(),
            tables = ConcurrentHashMap(),
            matchesModel = { _, _ -> true },
        ).rebuildSingle(SnapshotTargets.DEFAULT_STORE, older, ref(id))
    }

    /** The table claimed and sealed, as the first node of the service left it. */
    private suspend fun claimed() {
        store.prepare(older.type)
        val table = SnapshotTable.of(
            revision = older.stateRevision,
            accessSchema = AccessSchema.of(older),
            rebuilding = false,
            backfilled = true,
            fill = SnapshotFill.SUBSCRIPTION,
        )
        store.replace(older.type, store.table(older.type), table).assert().isTrue()
    }

    @Test
    fun `a rebuild on an older node keeps the whole snapshot, and leaves it stale where the attributes differ`(): Unit =
        runBlocking {
            claimed()
            moved("d-1", effective = "finance", access = null)
            val whole = rebuiltBy(newer, "d-1").copyWith(epoch = 1)
            store.save(whole).written.assert().isTrue()

            rebuild("d-1").assert().isFalse()
            store.load(ref("d-1")).assert().isEqualTo(whole.copyWith(staleVersion = 1))
            store.table(older.type)!!.rebuilding.assert().isTrue()
        }

    @Test
    fun `a rebuild on an older node leaves a whole snapshot of the same attributes as it is`(): Unit = runBlocking {
        claimed()
        moved("d-1", effective = "finance", access = mapOf("department" to "finance"))
        val whole = rebuiltBy(newer, "d-1").copyWith(epoch = 1)
        store.save(whole).written.assert().isTrue()

        rebuild("d-1").assert().isFalse()
        store.load(ref("d-1")).assert().isEqualTo(whole)
        store.table(older.type)!!.rebuilding.assert().isFalse()
    }

    @Test
    fun `a rebuild on an older node before the table is claimed keeps the whole snapshot too`(): Unit = runBlocking {
        moved("d-1", effective = "finance", access = null)
        val whole = rebuiltBy(newer, "d-1")
        store.save(whole).written.assert().isTrue()

        rebuild("d-1").assert().isFalse()
        store.load(ref("d-1")).assert().isEqualTo(whole.copyWith(staleVersion = 1))
    }

    private companion object {
        const val MOVED = "office.document.Moved"
    }
}
