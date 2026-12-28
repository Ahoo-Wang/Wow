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

package me.ahoo.wow.spring.boot.store

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.junit.jupiter.api.Test

/** Unit coverage for [QueriedSnapshotStore.rebuilds] `retract` mirroring and `committedAfter` delegation (L95). */
class HostStoresQueriedSnapshotRetractTest {
    private val type = AggregateType("shop", "order")

    private fun snapshot(id: String, version: Int, lastEventTime: Long = 1_000L + version) = SnapshotRecord(
        ref = type.ref("t1", id),
        version = version,
        schemaFingerprint = "fp-$version",
        state = """{"id":"$id","v":$version}""",
        firstEventTime = 1_000L,
        lastEventTime = lastEventTime,
        epoch = 1,
    )

    @Test
    fun `retract mirrors lower version and removal to InMemoryQueryStorage only when store retracts`(): Unit =
        runBlocking {
            val queries = InMemoryQueryStorage()
            val store = QueriedSnapshotStore(InMemorySnapshotStore(), queries)
            val a = snapshot("a", version = 5, lastEventTime = 5_000L)
            val b = snapshot("b", version = 4, lastEventTime = 2_000L)
            store.save(a)
            store.save(b)

            // committedAfter delegates cleanly.
            store.rebuilds.committedAfter(type, 3_000L, limit = 10).assert().containsExactly(a.ref)

            // Refused retract (unmarked) leaves queries untouched.
            val cleanTag = checkNotNull(store.load(a.ref)).tag
            store.rebuilds.retract(a.ref, cleanTag, snapshot("a", 2)).assert().isFalse()
            queries.records(type).first { it.path("aggregateId").stringValue() == "a" }
                .path("version").intValue().assert().isEqualTo(5)

            // Accepted lower-version retract mirrors to queries.
            store.rebuilds.markStale(a.ref).assert().isTrue()
            val staleA = checkNotNull(store.load(a.ref)).tag
            store.rebuilds.retract(a.ref, staleA, snapshot("a", 2, lastEventTime = 2_000L)).assert().isTrue()
            queries.records(type).first { it.path("aggregateId").stringValue() == "a" }
                .path("version").intValue().assert().isEqualTo(2)

            // Accepted null retract removes the row from queries.
            store.rebuilds.markStale(b.ref).assert().isTrue()
            val staleB = checkNotNull(store.load(b.ref)).tag
            store.rebuilds.retract(b.ref, staleB, null).assert().isTrue()
            queries.records(type).map { it.path("aggregateId").stringValue() }.assert().containsExactly("a")
        }

    /** [memory], whose retract returns only once [meanwhile] ran: another writer between the store and its mirror. */
    private class RacedStore(
        private val memory: InMemorySnapshotStore,
        private val meanwhile: suspend () -> Unit,
    ) : SnapshotStore by memory {
        override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by memory.rebuilds {
            override suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean =
                memory.rebuilds.retract(ref, before, snapshot).also { if (it) meanwhile() }
        }
    }

    @Test
    fun `a save between the store's retract and its mirror is what the queries end with`(): Unit = runBlocking {
        // Over a row moved back a later commit's snapshot, over a row removed a new first commit's.
        listOf(snapshot("a", 2) to snapshot("a", 7), null to snapshot("a", 1)).forEach { (older, saved) ->
            val queries = InMemoryQueryStorage()
            lateinit var store: QueriedSnapshotStore
            val raced = RacedStore(InMemorySnapshotStore()) { store.save(saved).written.assert().isTrue() }
            store = QueriedSnapshotStore(raced, queries)
            store.save(snapshot("a", 5))
            store.rebuilds.markStale(saved.ref).assert().isTrue()
            val stale = checkNotNull(store.load(saved.ref)).tag

            store.rebuilds.retract(saved.ref, stale, older).assert().isTrue()

            store.load(saved.ref).assert().isEqualTo(saved)
            queries.records(type).map { it.path("version").intValue() }.assert().containsExactly(saved.version)
        }
    }
}
