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

package me.ahoo.wow.tck.snapshot

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.tck.ExactJson
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * The [SnapshotStore] contract (documentation/designs/03-log-and-snapshot.md §3) every backend passes. A
 * backend's test extends it and supplies a fresh, empty store from [createStore].
 */
@WowSpi
abstract class SnapshotStoreSpec : SnapshotTableCases() {
    @Test
    fun `a snapshot loads back as saved`(): Unit = runBlocking {
        val store = createStore()
        val saved = snapshot("a", 3)
        store.save(saved).assert().isTrue()
        store.load(saved.ref).assertSameAs(saved)
    }

    @Test
    fun `a state with a NUL character loads back as saved, or is refused as a value`(): Unit = runBlocking {
        // PostgreSQL's jsonb refuses it, MongoDB keeps it. Admission refuses it first; a store that sees it all the
        // same keeps it or refuses it as a value (StorageRefusedException, so its aggregate is parked at once), never
        // as another failure.
        val store = createStore()
        val saved = snapshot("a", 1).copyWith(state = """{"name":"a\u0000b","n\u0000":1}""")
        val outcome = runCatching { store.save(saved) }
        val refused = outcome.exceptionOrNull()
        if (refused == null) {
            outcome.getOrNull().assert().isEqualTo(true)
            store.load(saved.ref).assertSameAs(saved)
        } else {
            refused.assert().isInstanceOf(StorageRefusedException::class.java)
            store.load(saved.ref).assert().isNull()
        }
    }

    @Test
    fun `state numbers load back exactly as saved`(): Unit = runBlocking {
        val store = createStore()
        val saved = snapshot("a", 1).copyWith(state = ExactJson.NUMBERS)
        store.save(saved).assert().isTrue()
        store.load(saved.ref).assertSameAs(saved)
    }

    @Test
    fun `state numbers in exponent form load back with their value`(): Unit = runBlocking {
        val store = createStore()
        // How Jackson writes a double: PostgreSQL JSONB gives `1.0E10` back as `10000000000`, with the same value.
        val state = """{"amount":1.0E10,"tiny":1.0E-7,"negative":-2.5E-3,"huge":1.0E21,"keys":{"b":1.5E2,"a":2}}"""
        val saved = snapshot("a", 1).copyWith(state = state)
        store.save(saved).assert().isTrue()
        val loaded = checkNotNull(store.load(saved.ref))
        ExactJson.valueOf(loaded.state).assert().isEqualTo(ExactJson.valueOf(state))
        loaded.copyWith(state = state).assert().isEqualTo(saved)
    }

    @Test
    fun `absent access facts and the deleted mark load back as saved`(): Unit = runBlocking {
        val store = createStore()
        val saved = snapshot(
            "a",
            1,
            scope = Scope.NONE,
            deleted = true,
            access = emptyMap(),
            operator = null,
            firstOperator = null,
            schedules = emptyMap(),
        )
        store.save(saved).assert().isTrue()
        store.load(saved.ref).assertSameAs(saved)
        val ownerOnly = snapshot("b", 1, scope = Scope(ownerId = "owner"))
        val spaceOnly = snapshot("c", 1, scope = Scope(spaceId = "space"))
        store.save(ownerOnly).assert().isTrue()
        store.save(spaceOnly).assert().isTrue()
        store.load(ownerOnly.ref).assertSameAs(ownerOnly)
        store.load(spaceOnly.ref).assertSameAs(spaceOnly)
    }

    @Test
    fun `only a higher version replaces a snapshot`(): Unit = runBlocking {
        val store = createStore()
        val second = snapshot("a", 2)
        store.save(second).assert().isTrue()
        store.save(snapshot("a", 1)).assert().isFalse()
        store.save(second.copyWith(state = """{"changed":true}""", scope = Scope(ownerId = "other"))).assert().isFalse()
        store.load(second.ref).assertSameAs(second)
        val third = snapshot("a", 3, scope = Scope(ownerId = "other"), deleted = true)
        store.save(third).assert().isTrue()
        store.load(third.ref).assertSameAs(third)
    }

    @Test
    fun `concurrent saves of different versions leave the highest`(): Unit = runBlocking {
        val store = createStore()
        val versions = (1..CONCURRENT_VERSIONS).shuffled()
        val written = coroutineScope {
            versions.map { version -> async(Dispatchers.Default) { store.save(snapshot("a", version)) } }.awaitAll()
        }
        written.assert().contains(true)
        store.load(type.ref("tenant", "a")).assertSameAs(snapshot("a", CONCURRENT_VERSIONS))
        store.save(snapshot("a", CONCURRENT_VERSIONS)).assert().isFalse()
    }

    @Test
    fun `an empty batch saves nothing`(): Unit = runBlocking {
        createStore().saveAll(emptyList()).assert().isEmpty()
    }

    @Test
    fun `a batch saves each snapshot as save would`(): Unit = runBlocking {
        val store = createStore()
        val other = AggregateType(context, "other")
        store.save(snapshot("a", 2)).assert().isTrue()
        store.save(snapshot("c", 5).copyWith(stateRevision = 2)).assert().isTrue()
        store.save(snapshot("d", 4)).assert().isTrue()
        val batch = listOf(
            snapshot("a", 3),
            snapshot("b", 1),
            // An old node of revision 1 cannot write over the revision 2 snapshot: it marks it stale.
            snapshot("c", 6),
            snapshot("d", 4).copyWith(state = """{"changed":true}"""),
            snapshot("d", 1, aggregate = other),
            snapshot("a", 7, tenant = "t2"),
        )
        store.saveAll(batch).assert().containsExactly(
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Refused,
            SnapshotSaveOutcome.Refused,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Written,
        )
        store.load(batch[0].ref).assertSameAs(batch[0])
        store.load(batch[1].ref).assertSameAs(batch[1])
        store.load(batch[2].ref).assertSameAs(snapshot("c", 5).copyWith(stateRevision = 2))
        store.load(batch[3].ref).assertSameAs(snapshot("d", 4))
        store.load(batch[4].ref).assertSameAs(batch[4])
        store.load(batch[5].ref).assertSameAs(batch[5])
        store.rebuild.pending(type, 2, limit = 10).assert().contains(batch[2].ref)
        store.rebuild.pending(type, 1, limit = 10).assert().containsExactly(batch[2].ref)
    }

    @Test
    fun `a batch holding a ref more than once saves its snapshots in order`(): Unit = runBlocking {
        val store = createStore()
        val batch = listOf(
            snapshot("a", 2),
            snapshot("a", 1),
            snapshot("b", 1),
            snapshot("a", 3),
            snapshot("a", 3).copyWith(state = """{"changed":true}"""),
            // In order, the revision 2 snapshot lands first and the later one of revision 1 marks it stale.
            snapshot("c", 5).copyWith(stateRevision = 2),
            snapshot("c", 6),
        )
        store.saveAll(batch).assert().containsExactly(
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Refused,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Refused,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Refused,
        )
        store.load(batch[3].ref).assertSameAs(batch[3])
        store.load(batch[2].ref).assertSameAs(batch[2])
        store.load(batch[5].ref).assertSameAs(batch[5])
        // A revision 2 snapshot is pending at revision 2 only when marked stale.
        store.rebuild.pending(type, 2, limit = 10).assert().contains(batch[5].ref)
    }

    @Test
    fun `a batch clears a stale mark up to each snapshot's version`(): Unit = runBlocking {
        val store = createStore()
        store.save(snapshot("b", 3).copyWith(stateRevision = 2)).assert().isTrue()
        store.save(snapshot("b", 5)).assert().isFalse()
        store.save(snapshot("c", 2).copyWith(stateRevision = 2)).assert().isTrue()
        store.save(snapshot("c", 6)).assert().isFalse()
        val b = type.ref("tenant", "b")
        val c = type.ref("tenant", "c")
        store.rebuild.pending(type, 2, limit = 10).assert().containsExactly(b, c)
        val batch = listOf(snapshot("b", 6).copyWith(stateRevision = 2), snapshot("c", 4).copyWith(stateRevision = 2))
        store.saveAll(batch).assert().containsExactly(SnapshotSaveOutcome.Written, SnapshotSaveOutcome.Written)
        // B's mark of version 5 is cleared by version 6; c's of version 6 stays over version 4.
        store.rebuild.pending(type, 2, limit = 10).assert().containsExactly(c)
        store.load(c).assertSameAs(batch[1])
    }

    @Test
    fun `a snapshot a batch fails to save fails alone`(): Unit = runBlocking {
        // Again, PostgreSQL refuses a NUL character as a value, MongoDB keeps it. Refused or kept, the
        // other snapshots of the batch are saved.
        val store = createStore()
        val refused = snapshot("nul", 1).copyWith(state = """{"name":"a\u0000b"}""")
        val batch = listOf(snapshot("a", 1), refused, snapshot("b", 2))
        val outcomes = store.saveAll(batch)
        outcomes.size.assert().isEqualTo(batch.size)
        outcomes[0].assert().isEqualTo(SnapshotSaveOutcome.Written)
        outcomes[2].assert().isEqualTo(SnapshotSaveOutcome.Written)
        when (val outcome = outcomes[1]) {
            is SnapshotSaveOutcome.Failed -> {
                outcome.cause.assert().isInstanceOf(StorageRefusedException::class.java)
                store.load(refused.ref).assert().isNull()
            }
            else -> {
                outcome.assert().isEqualTo(SnapshotSaveOutcome.Written)
                store.load(refused.ref).assertSameAs(refused)
            }
        }
        store.load(batch[0].ref).assertSameAs(batch[0])
        store.load(batch[2].ref).assertSameAs(batch[2])
    }

    @Test
    fun `a batch fails a refused type's snapshots alone and writes the others`(): Unit = runBlocking {
        val made = AggregateType(context, "made")
        val refused = AggregateType(context, "refused")
        val store = refusedTypeStore(context, made.name)
            .also { assumeTrue(it != null, "refusedTypeStore is null: the store has no per-type schema refusal.") }!!
        val alone = runCatching { store.save(snapshot("x", 1, aggregate = refused)) }.exceptionOrNull()
        alone.assert().describedAs("save of a refused type must throw").isNotNull()
        val expectedCause = checkNotNull(alone)

        // The refused ref appears in two rounds: both outcomes carry the same refusal, while the made type's land.
        val batch = listOf(
            snapshot("a", 1, aggregate = made),
            snapshot("a", 1, aggregate = refused),
            snapshot("b", 1, aggregate = made),
            snapshot("a", 2, aggregate = refused),
        )
        val outcomes = store.saveAll(batch)

        outcomes.size.assert().isEqualTo(batch.size)
        outcomes[0].assert().isEqualTo(SnapshotSaveOutcome.Written)
        outcomes[2].assert().isEqualTo(SnapshotSaveOutcome.Written)
        listOf(outcomes[1], outcomes[3]).forEach { outcome ->
            outcome.assert().isInstanceOf(SnapshotSaveOutcome.Failed::class.java)
            val cause = (outcome as SnapshotSaveOutcome.Failed).cause
            cause.assert().isInstanceOf(expectedCause.javaClass)
            cause.message.assert().isEqualTo(expectedCause.message)
        }
        store.load(batch[0].ref).assertSameAs(batch[0])
        store.load(batch[2].ref).assertSameAs(batch[2])
    }

    @Test
    fun `concurrent batches and saves leave the highest version of each ref`(): Unit = runBlocking {
        val store = createStore()
        val ids = listOf("a", "b", "c", "d")
        val written = coroutineScope {
            (1..CONCURRENT_VERSIONS).shuffled().map { version ->
                async(Dispatchers.Default) {
                    if (version % 2 == 0) {
                        store.saveAll(ids.shuffled().map { snapshot(it, version) }).map { it.written }
                    } else {
                        ids.map { store.save(snapshot(it, version)) }
                    }
                }
            }.awaitAll()
        }
        written.flatten().assert().contains(true)
        ids.forEach { id ->
            store.load(type.ref("tenant", id)).assertSameAs(snapshot(id, CONCURRENT_VERSIONS))
        }
        store.saveAll(ids.map { snapshot(it, CONCURRENT_VERSIONS) }).forEach {
            it.assert().isEqualTo(SnapshotSaveOutcome.Refused)
        }
    }

    @Test
    fun `two tenants and two aggregates may use the same id`(): Unit = runBlocking {
        val store = createStore()
        val other = AggregateType(context, "other")
        val first = snapshot("same", 5, tenant = "t1")
        val second = snapshot("same", 2, tenant = "t2")
        val third = snapshot("same", 1, tenant = "t1", aggregate = other)
        store.save(first).assert().isTrue()
        store.save(second).assert().isTrue()
        store.save(third).assert().isTrue()
        store.load(first.ref).assertSameAs(first)
        store.load(second.ref).assertSameAs(second)
        store.load(third.ref).assertSameAs(third)
    }

    @Test
    fun `a ref without a snapshot loads null`(): Unit = runBlocking {
        val store = createStore()
        store.save(snapshot("a", 1))
        store.load(type.ref("tenant", "missing")).assert().isNull()
        store.load(type.ref("nobody", "a")).assert().isNull()
    }

    @Test
    fun `the state revision loads back as saved`(): Unit = runBlocking {
        val store = createStore()
        val saved = snapshot("a", 1).copyWith(stateRevision = 3)
        store.save(saved).assert().isTrue()
        store.load(saved.ref).assertSameAs(saved)
        val legacy = snapshot("b", 1)
        store.save(legacy).assert().isTrue()
        checkNotNull(store.load(legacy.ref)).stateRevision.assert().isEqualTo(1)
    }

    @Test
    fun `a lower state revision never replaces a higher one but marks it stale`(): Unit = runBlocking {
        val store = createStore()
        val newer = snapshot("a", 2).copyWith(stateRevision = 2)
        store.save(newer).assert().isTrue()
        store.rebuild.pending(type, 2, limit = 10).assert().isEmpty()
        // An old node of revision 1 commits version 3 and cannot write it over the revision 2 snapshot.
        store.save(snapshot("a", 3)).assert().isFalse()
        store.load(newer.ref).assertSameAs(newer)
        store.rebuild.pending(type, 2, limit = 10).assert().containsExactly(newer.ref)
        // A save that is not newer marks nothing.
        val other = snapshot("b", 2).copyWith(stateRevision = 2)
        store.save(other).assert().isTrue()
        store.save(snapshot("b", 1)).assert().isFalse()
        store.rebuild.pending(type, 2, limit = 10).assert().containsExactly(newer.ref)
        // A higher state revision replaces a lower one at a higher version.
        val upgraded = snapshot("c", 1)
        store.save(upgraded).assert().isTrue()
        val third = snapshot("c", 2).copyWith(stateRevision = 2)
        store.save(third).assert().isTrue()
        store.load(third.ref).assertSameAs(third)
    }

    @Test
    fun `a rewrite replaces the same version or a lower one whatever the revision`(): Unit = runBlocking {
        val store = createStore()
        val stored = snapshot("a", 4).copyWith(stateRevision = 2)
        store.save(stored).assert().isTrue()
        // A rollback rebuilds at revision 1, in place, at the same version.
        val rebuilt = snapshot("a", 4).copyWith(state = """{"rebuilt":true}""")
        store.rebuild.rewrite(rebuilt).assert().isTrue()
        store.load(rebuilt.ref).assertSameAs(rebuilt)
        store.rebuild.rewrite(snapshot("a", 3).copyWith(stateRevision = 2)).assert().isFalse()
        store.load(rebuilt.ref).assertSameAs(rebuilt)
        val later = snapshot("a", 5).copyWith(stateRevision = 2)
        store.rebuild.rewrite(later).assert().isTrue()
        store.load(later.ref).assertSameAs(later)
        val missing = snapshot("b", 2)
        store.rebuild.rewrite(missing).assert().isTrue()
        store.load(missing.ref).assertSameAs(missing)
    }

    @Test
    fun `a stale mark keeps a snapshot pending until a rewrite reaches its version`(): Unit = runBlocking {
        val store = createStore()
        val stored = snapshot("a", 2)
        store.save(stored).assert().isTrue()
        store.rebuild.pending(type, 1, limit = 10).assert().isEmpty()
        store.rebuild.markStale(stored.ref).assert().isTrue()
        store.load(stored.ref).assertSameAs(stored)
        store.rebuild.pending(type, 1, limit = 10).assert().containsExactly(stored.ref)
        store.rebuild.rewrite(stored).assert().isTrue()
        store.rebuild.pending(type, 1, limit = 10).assert().isEmpty()
        store.rebuild.markStale(type.ref("tenant", "missing")).assert().isFalse()
        // A refused save of version 5 over a higher revision: only a rewrite of version 5 or later clears it.
        val newer = snapshot("b", 3).copyWith(stateRevision = 2)
        store.save(newer).assert().isTrue()
        store.save(snapshot("b", 5)).assert().isFalse()
        store.rebuild.rewrite(snapshot("b", 4)).assert().isTrue()
        store.rebuild.pending(type, 1, limit = 10).assert().containsExactly(newer.ref)
        store.rebuild.rewrite(snapshot("b", 5)).assert().isTrue()
        store.rebuild.pending(type, 1, limit = 10).assert().isEmpty()
        // A save of a higher version keeps a mark of a version above it.
        store.save(snapshot("c", 2).copyWith(stateRevision = 2)).assert().isTrue()
        store.save(snapshot("c", 6)).assert().isFalse()
        store.save(snapshot("c", 4).copyWith(stateRevision = 2)).assert().isTrue()
        val c = type.ref("tenant", "c")
        store.rebuild.pending(type, 2, limit = 10).assert().contains(c)
        store.save(snapshot("c", 6).copyWith(stateRevision = 2)).assert().isTrue()
        store.rebuild.pending(type, 2, limit = 10).assert().doesNotContain(c)
    }

    @Test
    fun `an incomplete snapshot is pending from its save on, at its own state revision, until a complete one follows`():
        Unit = runBlocking {
        val store = createStore()
        // The store keeps the fingerprint's text as it is, the fields it names included.
        val lacking = snapshot("a", 3).lacking()
        store.save(lacking).assert().isTrue()
        store.load(lacking.ref).assertSameAs(lacking)
        val complete = snapshot("b", 3)
        store.save(complete).assert().isTrue()
        store.rebuild.pending(type, 1, limit = 10).assert().containsExactly(lacking.ref)
        store.save(snapshot("a", 4).lacking()).assert().isTrue()
        store.rebuild.pending(type, 1, limit = 10).assert().containsExactly(lacking.ref)
        store.save(snapshot("a", 5)).assert().isTrue()
        store.rebuild.pending(type, 1, limit = 10).assert().isEmpty()
        // One a complete snapshot of its version or above refuses says nothing of the stored one.
        store.save(snapshot("b", 3).lacking()).assert().isFalse()
        store.save(snapshot("b", 2).lacking()).assert().isFalse()
        store.load(complete.ref).assertSameAs(complete)
        store.rebuild.pending(type, 1, limit = 10).assert().isEmpty()
    }

    @Test
    fun `an incomplete save marks its version stale, over a lower mark and never below a higher one`(): Unit =
        runBlocking {
            val store = createStore()
            // Refused saves of versions 3 and 6 leave their marks over snapshots of version 2.
            listOf("low" to 3, "high" to 6).forEach { (id, mark) ->
                store.save(snapshot(id, 2).copyWith(stateRevision = 2)).assert().isTrue()
                store.save(snapshot(id, mark)).assert().isFalse()
                store.save(snapshot(id, 4).copyWith(stateRevision = 2).lacking()).assert().isTrue()
            }
            val high = type.ref("tenant", "high")
            store.rebuild.pending(type, 2, limit = 10).assert().containsExactly(high, type.ref("tenant", "low"))
            // The rebuild of version 4 is enough for the one, and not for the other, whose log is known to hold 6.
            listOf("low", "high").forEach { id ->
                store.rebuild.rewrite(snapshot(id, 4).copyWith(stateRevision = 2)).assert().isTrue()
            }
            store.rebuild.pending(type, 2, limit = 10).assert().containsExactly(high)
            store.rebuild.rewrite(snapshot("high", 6).copyWith(stateRevision = 2)).assert().isTrue()
            store.rebuild.pending(type, 2, limit = 10).assert().isEmpty()
        }

    @Test
    fun `a batch leaves its incomplete snapshots pending, and only those`(): Unit = runBlocking {
        val store = createStore()
        // D holds a mark of version 6 over a snapshot of this batch's revision, version 3.
        store.save(snapshot("d", 2).copyWith(stateRevision = 2)).assert().isTrue()
        store.save(snapshot("d", 6)).assert().isFalse()
        store.rebuild.rewrite(snapshot("d", 3)).assert().isTrue()
        store.save(snapshot("e", 1)).assert().isTrue()
        val batch = listOf(
            snapshot("a", 1),
            snapshot("b", 1).lacking(),
            // In order: the last one of a ref says whether it is stale.
            snapshot("c", 1),
            snapshot("c", 2).lacking(),
            snapshot("d", 4).lacking(),
            snapshot("e", 2).lacking(),
            snapshot("f", 1).lacking(),
            snapshot("f", 2),
        )
        store.saveAll(batch).forEach { it.assert().isEqualTo(SnapshotSaveOutcome.Written) }
        batch.associateBy { it.ref }.forEach { (ref, last) -> store.load(ref).assertSameAs(last) }
        store.rebuild.pending(type, 1, limit = 10).map { it.id }.assert().containsExactly("b", "c", "d", "e")
        // A batch of complete ones clears each mark up to its version: d's of version 6 stays over version 5.
        store.saveAll(listOf(snapshot("b", 2), snapshot("c", 3), snapshot("d", 5), snapshot("e", 3)))
            .forEach { it.assert().isEqualTo(SnapshotSaveOutcome.Written) }
        store.rebuild.pending(type, 1, limit = 10).map { it.id }.assert().containsExactly("d")
        store.saveAll(listOf(snapshot("d", 6))).assert().containsExactly(SnapshotSaveOutcome.Written)
        store.rebuild.pending(type, 1, limit = 10).assert().isEmpty()
    }

    @Test
    fun `an incomplete rewrite leaves its snapshot pending, and a complete one of its version clears it`(): Unit =
        runBlocking {
            val store = createStore()
            // Over none, over a complete snapshot of its version, over a stale one, and under a mark of version 6.
            store.save(snapshot("b", 4)).assert().isTrue()
            store.save(snapshot("c", 4)).assert().isTrue()
            store.rebuild.markStale(type.ref("tenant", "c")).assert().isTrue()
            store.save(snapshot("d", 2).copyWith(stateRevision = 2)).assert().isTrue()
            store.save(snapshot("d", 6)).assert().isFalse()
            val ids = listOf("a", "b", "c", "d")
            ids.forEach { id ->
                val lacking = snapshot(id, 4).lacking()
                store.rebuild.rewrite(lacking).assert().isTrue()
                store.load(lacking.ref).assertSameAs(lacking)
            }
            store.rebuild.pending(type, 1, limit = 10).map { it.id }.assert().isEqualTo(ids)
            ids.forEach { store.rebuild.rewrite(snapshot(it, 4)).assert().isTrue() }
            store.rebuild.pending(type, 1, limit = 10).map { it.id }.assert().containsExactly("d")
            store.rebuild.rewrite(snapshot("d", 6)).assert().isTrue()
            store.rebuild.pending(type, 1, limit = 10).assert().isEmpty()
            // Refused by a higher version, it marks nothing.
            store.rebuild.rewrite(snapshot("d", 5).lacking()).assert().isFalse()
            store.rebuild.pending(type, 1, limit = 10).assert().isEmpty()
        }

    @Test
    fun `of two rewrites of a version at once, the stored one alone says whether the snapshot is pending`(): Unit =
        runBlocking {
            val store = createStore()
            val ids = (1..CONCURRENT_VERSIONS).map { "a$it" }
            ids.forEach { store.save(snapshot(it, 1)).assert().isTrue() }
            // An older node's rewrite of a version meets a newer one's of the same version, whichever comes last.
            coroutineScope {
                ids.flatMap { listOf(snapshot(it, 1), snapshot(it, 1).lacking()) }.map { rewritten ->
                    async(Dispatchers.Default) { store.rebuild.rewrite(rewritten).assert().isTrue() }
                }.awaitAll()
            }
            val lacking = ids.map { type.ref("tenant", it) }
                .filter { checkNotNull(store.load(it)).schemaFingerprint != snapshot(it.id, 1).schemaFingerprint }
            store.rebuild.pending(type, 1, limit = ids.size).assert().containsExactlyInAnyOrderElementsOf(lacking)
        }

    @Test
    fun `a snapshot rewritten at one state revision is pending for another, though nothing marked it stale`(): Unit =
        runBlocking {
            val store = createStore()
            // A node of revision 2 rewrites a over the snapshot a node of revision 3 wrote: the rebuild at 3 lists it.
            val a = snapshot("a", 2).copyWith(stateRevision = 3)
            store.save(a).assert().isTrue()
            store.rebuild.rewrite(snapshot("a", 2).copyWith(stateRevision = 2)).assert().isTrue()
            store.rebuild.pending(type, 3, limit = 10).assert().containsExactly(a.ref)
            store.rebuild.pending(type, 2, limit = 10).assert().isEmpty()
            // A node of revision 3 rewrites b over a snapshot of revision 2: a rollback's rebuild at 2 lists it.
            val b = snapshot("b", 2).copyWith(stateRevision = 2)
            store.save(b).assert().isTrue()
            store.rebuild.rewrite(snapshot("b", 2).copyWith(stateRevision = 3)).assert().isTrue()
            store.rebuild.pending(type, 2, limit = 10).assert().containsExactly(b.ref)
            store.rebuild.pending(type, 3, limit = 10).assert().containsExactly(a.ref)
        }

    @Test
    fun `a scan from the first lists every rewrite, refused save and batch that returned before it, at once`(): Unit =
        runBlocking {
            val store = createStore()
            listOf("a", "b", "c").forEach { store.save(snapshot(it, 2).copyWith(stateRevision = 3)).assert().isTrue() }
            store.rebuild.pending(type, 3, limit = 10).assert().isEmpty()
            // What a node of revision 2 writes just before the claimant's last scan, at 3: a rewrite at its revision, a
            // save and a batch of a newer version refused over 3, each leaving a stale mark; the scan follows at once.
            store.rebuild.rewrite(snapshot("a", 2).copyWith(stateRevision = 2)).assert().isTrue()
            store.save(snapshot("b", 5).copyWith(stateRevision = 2)).assert().isFalse()
            store.saveAll(listOf(snapshot("c", 6).copyWith(stateRevision = 2)))
            store.rebuild.pending(type, 3, limit = 10).map { it.id }.assert().containsExactly("a", "b", "c")
        }

    @Test
    fun `pending snapshots come in key order, page by page, of one type`(): Unit = runBlocking {
        val store = createStore()
        val other = AggregateType(context, "other")
        listOf("t2" to "a", "t1" to "b", "t1" to "a", "t1" to "a~", "t1" to "aé").forEach { (tenant, id) ->
            store.save(snapshot(id, 1, tenant = tenant)).assert().isTrue()
        }
        store.save(snapshot("current", 1, tenant = "t1").copyWith(stateRevision = 2)).assert().isTrue()
        store.save(snapshot("a", 1, tenant = "t1", aggregate = other)).assert().isTrue()
        val expected = listOf("t1" to "a", "t1" to "a~", "t1" to "aé", "t1" to "b", "t2" to "a").map { (tenant, id) ->
            type.ref(tenant, id)
        }
        store.rebuild.pending(type, 2, limit = 10).assert().isEqualTo(expected)
        val first = store.rebuild.pending(type, 2, limit = 2)
        first.assert().isEqualTo(expected.take(2))
        val second = store.rebuild.pending(type, 2, first.last(), limit = 2)
        second.assert().isEqualTo(expected.subList(2, 4))
        store.rebuild.pending(type, 2, second.last(), limit = 2).assert().isEqualTo(expected.subList(4, 5))
        store.rebuild.pending(type, 2, expected.last(), limit = 2).assert().isEmpty()
        store.rebuild.pending(type, 1, limit = 10).assert().containsExactly(type.ref("t1", "current"))
        store.rebuild.pending(AggregateType(context, "none"), 1, limit = 10).assert().isEmpty()
    }

    @Test
    fun `several snapshots load back together as each loads alone, a key twice once, an absent one left out`(): Unit =
        runBlocking {
            val store = createStore()
            val other = AggregateType(context, "other")
            val saved = listOf(
                snapshot("a", 2),
                snapshot("a", 5, tenant = "t2"),
                snapshot("b", 1, deleted = true),
                snapshot("c", 3, aggregate = other),
            )
            saved.forEach { store.save(it).assert().isTrue() }
            val absent = type.ref("tenant", "absent")
            val unwritten = AggregateType(context, "unwritten").ref("tenant", "a")
            val refs = saved.map { it.ref } + absent + unwritten + saved[0].ref
            val loaded = store.loadAll(refs)
            loaded.keys.assert().containsExactlyInAnyOrderElementsOf(saved.map { it.ref })
            saved.forEach { snapshot ->
                loaded[snapshot.ref].assertSameAs(snapshot)
                store.load(snapshot.ref).assertSameAs(loaded.getValue(snapshot.ref))
            }
        }

    @Test
    fun `no refs load nothing together`(): Unit = runBlocking {
        val store = createStore()
        store.save(snapshot("a", 1)).assert().isTrue()
        store.loadAll(emptyList()).assert().isEmpty()
    }

    @Test
    fun `a snapshot loaded together is the highest version saved`(): Unit = runBlocking {
        val store = createStore()
        store.save(snapshot("a", 1)).assert().isTrue()
        store.save(snapshot("a", 3)).assert().isTrue()
        store.save(snapshot("a", 2)).assert().isFalse()
        store.loadAll(listOf(type.ref("tenant", "a")))[type.ref("tenant", "a")].assertSameAs(snapshot("a", 3))
    }
}
