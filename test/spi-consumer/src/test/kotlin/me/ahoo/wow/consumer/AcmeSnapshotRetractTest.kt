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

package me.ahoo.wow.consumer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test

/** Verifies [AcmeSnapshotStore] mirrors `retract` to its [InMemoryQueryStorage] and serves `committedAfter`. */
class AcmeSnapshotRetractTest {
    private val type = AggregateType("shop", "order")

    private fun snapshot(id: String, version: Int, lastEventTime: Long = 1_000L + version) = SnapshotRecord.of(
        ref = type.ref("t1", id),
        version = version,
        schemaFingerprint = "fp-$version",
        state = """{"id":"$id","v":$version}""",
        firstEventTime = 1_000L,
        lastEventTime = lastEventTime,
        epoch = 1,
    )

    @Test
    fun `retract updates or deletes mirrored query rows and committedAfter filters by lastEventTime`(): Unit =
        runBlocking {
            val queries = InMemoryQueryStorage()
            val store = AcmeSnapshotStore(queries)
            val a = snapshot("a", 6, lastEventTime = 6_000L)
            val b = snapshot("b", 4, lastEventTime = 4_000L)
            store.save(a)
            store.save(b)

            store.rebuilds.committedAfter(type, 4_000L, limit = 10).assert().containsExactly(a.ref)

            store.rebuilds.markStale(a.ref).assert().isTrue()
            val tagA = checkNotNull(store.load(a.ref)).tag
            store.rebuilds.retract(a.ref, tagA, snapshot("a", 3, lastEventTime = 3_000L)).assert().isTrue()
            queries.records(type).first { it.path("aggregateId").stringValue() == "a" }
                .path("version").intValue().assert().isEqualTo(3)

            store.rebuilds.markStale(b.ref).assert().isTrue()
            val tagB = checkNotNull(store.load(b.ref)).tag
            store.rebuilds.retract(b.ref, tagB, null).assert().isTrue()
            queries.records(type).map { it.path("aggregateId").stringValue() }.assert().containsExactly("a")
        }

    @Test
    fun `the queries end with what is stored, whichever order a save and a retract at once took`(): Unit = runBlocking {
        val queries = InMemoryQueryStorage()
        val store = AcmeSnapshotStore(queries)
        repeat(RACES) { race ->
            val id = "raced-$race"
            // Every other race removes the row, the save then being the aggregate's new first version.
            val (older, saved) = if (race % 2 == 0) snapshot(id, 2) to snapshot(id, 7) else null to snapshot(id, 1)
            store.save(snapshot(id, 5))
            store.rebuilds.markStale(saved.ref).assert().isTrue()
            val stale = checkNotNull(store.load(saved.ref)).tag

            listOf(
                async(Dispatchers.Default) { store.rebuilds.retract(saved.ref, stale, older) },
                async(Dispatchers.Default) { store.save(saved) },
            ).awaitAll()

            queries.records(type).filter { it.path("aggregateId").stringValue() == id }
                .map { it.path("version").intValue() }
                .assert().describedAs(id).isEqualTo(listOfNotNull(store.load(saved.ref)?.version))
        }
    }

    private companion object {
        const val RACES = 200
    }
}
