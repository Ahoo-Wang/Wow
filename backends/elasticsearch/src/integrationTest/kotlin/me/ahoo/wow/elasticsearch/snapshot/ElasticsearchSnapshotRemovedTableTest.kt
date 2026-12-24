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

package me.ahoo.wow.elasticsearch.snapshot

import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test

/**
 * When an Elasticsearch snapshot store may record a table removed under its record, which is for good: never a table
 * that is only not made yet. A store that does not manage its indices (`none`) does not ask; a first claim running
 * meanwhile on another node is told from a removal by reading the record before the index; a page of the pending
 * snapshots that misses the index finds it removed, as a write does; a node's caches of its indices follow a miss,
 * a renewal and a round in each order.
 */
class ElasticsearchSnapshotRemovedTableTest {
    private val client = ElasticsearchFixture.client
    private val names = ElasticsearchFixture.names
    private val context = ElasticsearchFixture.newContext()
    private val type = AggregateType(context, "aggregate")
    private val alias = names.snapshots(context, type.name)

    private fun store(ddl: Ddl = Ddl.AUTO) =
        ElasticsearchSnapshotStore(client, names, context, ddl = ddl, refresh = ElasticsearchFixture.REFRESH)

    private fun snapshot(id: String, version: Int) = SnapshotRecord(
        ref = type.ref("tenant", id),
        version = version,
        schemaFingerprint = "fingerprint",
        state = """{"version":$version}""",
        scope = Scope("owner", "space"),
        deleted = false,
        firstEventTime = 1L,
        lastEventTime = version.toLong(),
        access = emptyMap(),
    )

    private suspend fun makeIndex() =
        ElasticsearchIndices(client).ensure(
            alias,
            ElasticsearchSnapshotIndex.KIND,
            ElasticsearchSnapshotIndex.FORMAT,
            ElasticsearchSnapshotIndex.DEFINITION,
            Ddl.AUTO,
        )

    @Test
    fun `under ddl none a write that misses the index should fail as before, and the index made late be served`():
        Unit = runBlocking {
        // The registry is made by a store that manages it; the operator makes the type's index, late.
        store().claim(AggregateType(context, "other"), 1, SnapshotFill.SUBSCRIPTION)
        val none = store(Ddl.NONE)
        none.claim(type, 1, SnapshotFill.SUBSCRIPTION)
        runCatching { none.save(snapshot("a", 1)) }.exceptionOrNull().assert().isNotNull()
        runCatching { none.pending(type, 2, limit = 10) }.exceptionOrNull().assert().isNotNull()
        checkNotNull(none.table(type)).removed.assert().isFalse()
        makeIndex()
        none.save(snapshot("a", 1)).assert().isTrue()
        checkNotNull(none.load(type.ref("tenant", "a"))).version.assert().isEqualTo(1)
        checkNotNull(store().table(type)).removed.assert().isFalse()
    }

    @Test
    fun `a record read while the index is there should not be removed, the claim of another node made it meanwhile`():
        Unit = runBlocking {
        val claimer = store()
        // This node found the alias missing; before it reads the record, another node's first claim makes the
        // index, then writes the record.
        val served = ElasticsearchIndices(client).ensure(
            alias,
            ElasticsearchSnapshotIndex.KIND,
            ElasticsearchSnapshotIndex.FORMAT,
            ElasticsearchSnapshotIndex.DEFINITION,
            Ddl.AUTO,
        ) {
            claimer.claim(type, 1, SnapshotFill.SUBSCRIPTION)
            ElasticsearchSnapshotTables.removedUnder(client, names, context, type.name)
        }
        served.assert().isEqualTo(ElasticsearchIndices.Ensured.PRESENT)
        checkNotNull(claimer.table(type)).removed.assert().isFalse()
        store().save(snapshot("a", 1)).assert().isTrue()
    }

    @Test
    fun `a page of the pending snapshots that misses the index of a running store should find it removed`(): Unit =
        runBlocking {
            val store = store()
            store.claim(type, 1, SnapshotFill.SUBSCRIPTION)
            store.save(snapshot("a", 1)).assert().isTrue()
            client.indices().delete { it.index(ElasticsearchIndices.concreteOf(alias)) }.await()
            store.pending(type, 2, limit = 10).assert().isEmpty()
            checkNotNull(store.table(type)).removed.assert().isTrue()
            store.save(snapshot("a", 2)).assert().isFalse()
        }

    @Test
    fun `the table registry deleted under a running store should be made again by its next use, removing nothing`():
        Unit = runBlocking {
        val store = store()
        store.claim(type, 1, SnapshotFill.SUBSCRIPTION)
        client.indices().delete { it.index(ElasticsearchIndices.concreteOf(names.snapshotTables)) }.await()
        val later = AggregateType(context, "later")
        // The write that misses the registry fails, naming its alias; the next use makes it again, empty.
        runCatching { store.claim(later, 1, SnapshotFill.SUBSCRIPTION) }.exceptionOrNull().assert().isNotNull()
        store.claim(later, 1, SnapshotFill.SUBSCRIPTION).removed.assert().isFalse()
        store.save(snapshot("a", 1)).assert().isTrue()
    }

    /** Deletes [type]'s concrete index under its alias, as an operator would. */
    private suspend fun drop() {
        client.indices().delete { it.index(ElasticsearchIndices.concreteOf(alias)) }.await()
    }

    // A node's caches of its indices (`removed`, `ensured`) under a miss, a renewal and a round, in each order: none is
    // left wrong past the node's next round, which reads every table's record.

    @Test
    fun `a node that missed the index, before a renewal, should serve it again at its next round`(): Unit =
        runBlocking {
            val node = store()
            node.claim(type, 1, SnapshotFill.SUBSCRIPTION)
            node.save(snapshot("a", 1)).assert().isTrue()
            drop()
            node.save(snapshot("a", 2)).assert().isFalse()
            checkNotNull(store().renew(type, 2)).removed.assert().isFalse()
            // Until its round it holds the table removed: the window a renewal's backfill covers.
            node.save(snapshot("a", 3)).assert().isFalse()
            checkNotNull(node.table(type)).removed.assert().isFalse()
            node.save(snapshot("a", 4)).assert().isTrue()
            checkNotNull(node.load(type.ref("tenant", "a"))).version.assert().isEqualTo(4)
        }

    @Test
    fun `a node that never missed the index should write to the one a renewal made, after another node's removal`():
        Unit = runBlocking {
        val node = store()
        node.claim(type, 1, SnapshotFill.SUBSCRIPTION)
        node.save(snapshot("a", 1)).assert().isTrue()
        drop()
        checkNotNull(store().table(type)).removed.assert().isTrue()
        checkNotNull(store().renew(type, 2)).removed.assert().isFalse()
        // The alias it made sure of is the renewed index's.
        node.save(snapshot("a", 2)).assert().isTrue()
        checkNotNull(node.table(type)).removed.assert().isFalse()
    }

    @Test
    fun `a node that only reads an index deleted under it should find the removal at its first write`(): Unit =
        runBlocking {
            val node = store()
            node.claim(type, 1, SnapshotFill.SUBSCRIPTION)
            node.save(snapshot("a", 1)).assert().isTrue()
            drop()
            // A load reads nothing, and the log is read; the round asks the alias only on a miss, as the store does.
            node.load(type.ref("tenant", "a")).assert().isNull()
            checkNotNull(node.table(type)).removed.assert().isFalse()
            node.save(snapshot("a", 2)).assert().isFalse()
            checkNotNull(node.table(type)).removed.assert().isTrue()
            checkNotNull(store().table(type)).removed.assert().isTrue()
        }

    @Test
    fun `a node should follow a table removed again after a renewal it served`(): Unit = runBlocking {
        val node = store()
        node.claim(type, 1, SnapshotFill.SUBSCRIPTION)
        node.save(snapshot("a", 1)).assert().isTrue()
        drop()
        store().renew(type, 2)
        checkNotNull(node.table(type)).removed.assert().isFalse()
        node.save(snapshot("a", 2)).assert().isTrue()
        drop()
        checkNotNull(store().table(type)).removed.assert().isTrue()
        checkNotNull(node.table(type)).removed.assert().isTrue()
        node.save(snapshot("a", 3)).assert().isFalse()
        store().renew(type, 3)
        checkNotNull(node.table(type)).removed.assert().isFalse()
        node.save(snapshot("a", 4)).assert().isTrue()
    }
}
