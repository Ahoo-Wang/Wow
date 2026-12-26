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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTag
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
        val saved = snapshot("a", 3).copyWith(epoch = 2)
        store.save(saved).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.load(saved.ref).assertSameAs(saved)
    }

    @Test
    fun `a state with a NUL character loads back as saved, or is refused as a value`(): Unit = runBlocking {
        val store = createStore()
        val saved = snapshot("a", 1).copyWith(state = """{"name":"a\u0000b","n\u0000":1}""")
        val outcome = runCatching { store.save(saved) }
        val refused = outcome.exceptionOrNull()
        if (refused == null) {
            outcome.getOrNull().assert().isEqualTo(SnapshotSaveOutcome.Written)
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
        store.save(saved).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.load(saved.ref).assertSameAs(saved)
    }

    @Test
    fun `state numbers in exponent form load back with their value`(): Unit = runBlocking {
        val store = createStore()
        val state = """{"amount":1.0E10,"tiny":1.0E-7,"negative":-2.5E-3,"huge":1.0E21,"keys":{"b":1.5E2,"a":2}}"""
        val saved = snapshot("a", 1).copyWith(state = state)
        store.save(saved).assert().isEqualTo(SnapshotSaveOutcome.Written)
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
        store.save(saved).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.load(saved.ref).assertSameAs(saved)
        val ownerOnly = snapshot("b", 1, scope = Scope(ownerId = "owner"))
        val spaceOnly = snapshot("c", 1, scope = Scope(spaceId = "space"))
        store.save(ownerOnly).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.save(spaceOnly).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.load(ownerOnly.ref).assertSameAs(ownerOnly)
        store.load(spaceOnly.ref).assertSameAs(spaceOnly)
    }

    @Test
    fun `only a higher version replaces a snapshot`(): Unit = runBlocking {
        val store = createStore()
        val second = snapshot("a", 2).copyWith(epoch = 1)
        store.save(second).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.save(snapshot("a", 1).copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.Refused)
        store.save(second.copyWith(state = """{"changed":true}""", scope = Scope(ownerId = "other")))
            .assert().isEqualTo(SnapshotSaveOutcome.Refused)
        store.load(second.ref).assertSameAs(second)
        val third = snapshot("a", 3, scope = Scope(ownerId = "other"), deleted = true).copyWith(epoch = 1)
        store.save(third).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.load(third.ref).assertSameAs(third)
    }

    @Test
    fun `concurrent saves of different versions leave the highest`(): Unit = runBlocking {
        val store = createStore()
        val versions = (1..CONCURRENT_VERSIONS).shuffled()
        val written = coroutineScope {
            versions.map { version ->
                async(Dispatchers.Default) { store.save(snapshot("a", version).copyWith(epoch = 1)).written }
            }.awaitAll()
        }
        written.assert().contains(true)
        store.load(type.ref("tenant", "a")).assertSameAs(snapshot("a", CONCURRENT_VERSIONS).copyWith(epoch = 1))
        store.save(
            snapshot("a", CONCURRENT_VERSIONS).copyWith(epoch = 1)
        ).assert().isEqualTo(SnapshotSaveOutcome.Refused)
    }

    @Test
    fun `an empty batch saves nothing`(): Unit = runBlocking {
        createStore().saveAll(emptyList()).assert().isEmpty()
    }

    @Test
    fun `a batch saves each snapshot as save would`(): Unit = runBlocking {
        val store = createStore()
        val other = AggregateType(context, "other")
        store.save(snapshot("a", 2).copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.save(
            snapshot("c", 5).copyWith(stateRevision = 2, epoch = 2)
        ).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.save(snapshot("d", 4).copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.Written)
        val batch = listOf(
            snapshot("a", 3).copyWith(epoch = 1),
            snapshot("b", 1).copyWith(epoch = 1),
            // An old node of revision 1 cannot write over the revision 2 snapshot: it marks it stale.
            snapshot("c", 6).copyWith(epoch = 1),
            snapshot("d", 4).copyWith(state = """{"changed":true}""", epoch = 1),
            snapshot("d", 1, aggregate = other).copyWith(epoch = 1),
            snapshot("a", 7, tenant = "t2").copyWith(epoch = 1),
        )
        store.saveAll(batch).assert().containsExactly(
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.RefusedPending,
            SnapshotSaveOutcome.Refused,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Written,
        )
        store.load(batch[0].ref).assertSameAs(batch[0])
        store.load(batch[1].ref).assertSameAs(batch[1])
        store.load(batch[2].ref).assertSameAs(snapshot("c", 5).copyWith(stateRevision = 2, epoch = 2, staleVersion = 6))
        store.load(batch[3].ref).assertSameAs(snapshot("d", 4).copyWith(epoch = 1))
        store.load(batch[4].ref).assertSameAs(batch[4])
        store.load(batch[5].ref).assertSameAs(batch[5])
        store.rebuild.pending(type, 2, limit = 10).map { it.ref }.assert().contains(batch[2].ref)
        store.rebuild.pending(type, 1, limit = 10).map { it.ref }.assert().containsExactly(batch[2].ref)
    }

    @Test
    fun `a batch holding a ref more than once saves its snapshots in order`(): Unit = runBlocking {
        val store = createStore()
        val batch = listOf(
            snapshot("a", 2).copyWith(epoch = 1),
            snapshot("a", 1).copyWith(epoch = 1),
            snapshot("b", 1).copyWith(epoch = 1),
            snapshot("a", 3).copyWith(epoch = 1),
            snapshot("a", 3).copyWith(state = """{"changed":true}""", epoch = 1),
            // In order, the revision 2 snapshot lands first and the later one of revision 1 marks it stale.
            snapshot("c", 5).copyWith(stateRevision = 2, epoch = 2),
            snapshot("c", 6).copyWith(epoch = 1),
        )
        store.saveAll(batch).assert().containsExactly(
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Refused,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Refused,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.RefusedPending,
        )
        store.load(batch[3].ref).assertSameAs(batch[3])
        store.load(batch[2].ref).assertSameAs(batch[2])
        store.load(batch[5].ref).assertSameAs(batch[5].copyWith(staleVersion = 6))
        store.rebuild.pending(type, 2, limit = 10).map { it.ref }.assert().contains(batch[5].ref)
    }

    @Test
    fun `a batch clears a stale mark up to each snapshot's version`(): Unit = runBlocking {
        val store = createStore()
        store.save(
            snapshot("b", 3).copyWith(stateRevision = 2, epoch = 2)
        ).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.save(snapshot("b", 5).copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
        store.save(
            snapshot("c", 2).copyWith(stateRevision = 2, epoch = 2)
        ).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.save(snapshot("c", 6).copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
        val b = type.ref("tenant", "b")
        val c = type.ref("tenant", "c")
        store.rebuild.pending(type, 2, limit = 10).map { it.ref }.assert().containsExactly(b, c)
        val batch = listOf(
            snapshot("b", 6).copyWith(stateRevision = 2, epoch = 2),
            snapshot("c", 4).copyWith(stateRevision = 2, epoch = 2),
        )
        store.saveAll(batch).assert().containsExactly(SnapshotSaveOutcome.Written, SnapshotSaveOutcome.WrittenPending)
        store.rebuild.pending(type, 2, limit = 10).map { it.ref }.assert().containsExactly(c)
        store.load(c).assertSameAs(batch[1].copyWith(staleVersion = 6))
    }

    @Test
    fun `a snapshot a batch fails to save fails alone`(): Unit = runBlocking {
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
                        store.saveAll(ids.shuffled().map { snapshot(it, version).copyWith(epoch = 1) })
                            .map { it.written }
                    } else {
                        ids.map { store.save(snapshot(it, version).copyWith(epoch = 1)).written }
                    }
                }
            }.awaitAll()
        }
        written.flatten().assert().contains(true)
        ids.forEach { id ->
            store.load(type.ref("tenant", id)).assertSameAs(snapshot(id, CONCURRENT_VERSIONS).copyWith(epoch = 1))
        }
        store.saveAll(ids.map { snapshot(it, CONCURRENT_VERSIONS).copyWith(epoch = 1) }).forEach {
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
        store.save(first).written.assert().isTrue()
        store.save(second).written.assert().isTrue()
        store.save(third).written.assert().isTrue()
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
    fun `outdated reports whether any stored snapshot carries another state schema fingerprint`(): Unit = runBlocking {
        val store = createStore()
        val current = "0123456789abcdef"
        val older = "fedcba9876543210"
        // Missing / empty table answers false without creating structures.
        store.rebuild.outdated(type, current).assert().isFalse()

        // Current-shape snapshots — complete or with a LeftOutFields suffix — are not outdated.
        store.save(snapshot("a", 1).copyWith(schemaFingerprint = current, epoch = 1))
            .assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.save(snapshot("b", 1).copyWith(schemaFingerprint = "$current without Added:x.Added.note", epoch = 1))
            .assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
        store.rebuild.outdated(type, current).assert().isFalse()

        // An older-shape snapshot (plain or with a LeftOutFields suffix) makes the table outdated.
        val oldRow = snapshot("c", 1).copyWith(schemaFingerprint = "$older without *", epoch = 1)
        store.save(oldRow).assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
        store.rebuild.outdated(type, current).assert().isTrue()

        // Rewriting that row to the current shape ends outdated.
        val tag = checkNotNull(store.load(oldRow.ref)).tag
        store.rebuild.rewrite(oldRow.copyWith(schemaFingerprint = current, stateRevision = 2, epoch = 2), tag)
            .assert().isTrue()
        store.rebuild.outdated(type, current).assert().isFalse()

        // Plain older-shape snapshot (no suffix) is outdated too.
        store.save(snapshot("d", 1).copyWith(schemaFingerprint = older, epoch = 1))
            .assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.rebuild.outdated(type, current).assert().isTrue()

        // Blank or suffixed fingerprints are refused.
        assertThrownBy<IllegalArgumentException> { runBlocking { store.rebuild.outdated(type, "") } }
        assertThrownBy<IllegalArgumentException> { runBlocking { store.rebuild.outdated(type, "   ") } }
        assertThrownBy<IllegalArgumentException> {
            runBlocking { store.rebuild.outdated(type, "$current without Added:x.Added.note") }
        }
    }

    @Test
    fun `the state revision and claim epoch load back as saved`(): Unit = runBlocking {
        val store = createStore()
        val saved = snapshot("a", 1).copyWith(stateRevision = 3, epoch = 7)
        store.save(saved).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.load(saved.ref).assertSameAs(saved)
        val legacy = snapshot("b", 1)
        store.save(legacy).assert().isEqualTo(SnapshotSaveOutcome.Written)
        checkNotNull(store.load(legacy.ref)).let {
            it.stateRevision.assert().isEqualTo(1)
            it.epoch.assert().isEqualTo(0)
        }
    }

    @Test
    fun `a lower state revision never replaces a higher one and answers RefusedPending`(): Unit = runBlocking {
        val store = createStore()
        val newer = snapshot("a", 2).copyWith(stateRevision = 2, epoch = 2)
        store.save(newer).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.rebuild.pending(type, 2, limit = 10).assert().isEmpty()
        // An old node of revision 1 commits version 3 and cannot write over revision 2.
        store.save(snapshot("a", 3).copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
        store.load(newer.ref).assertSameAs(newer.copyWith(staleVersion = 3))
        store.rebuild.pending(type, 2, limit = 10).map { it.ref }.assert().containsExactly(newer.ref)
        // A higher state revision replaces a lower one at a higher version.
        val upgraded = snapshot("c", 1).copyWith(epoch = 1)
        store.save(upgraded).assert().isEqualTo(SnapshotSaveOutcome.Written)
        val third = snapshot("c", 2).copyWith(stateRevision = 2, epoch = 2)
        store.save(third).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.load(third.ref).assertSameAs(third)
    }

    @Test
    fun `a lower-epoch save that replaces a higher-epoch row answers WrittenPending and marks it stale`(): Unit =
        runBlocking {
            val store = createStore()
            val stored = snapshot("a", 5).copyWith(stateRevision = 1, epoch = 2)
            store.save(stored).assert().isEqualTo(SnapshotSaveOutcome.Written)
            // Same stateRevision (e.g. access-only claim changed), lower epoch 1 writes v=6.
            val lower = snapshot("a", 6).copyWith(stateRevision = 1, epoch = 1)
            store.save(lower).assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
            store.load(stored.ref).assertSameAs(lower.copyWith(staleVersion = 6))
            store.rebuild.pending(type, 2, limit = 10).map { it.ref }.assert().containsExactly(stored.ref)
            // Same for unclaimed epoch 0 overwriting epoch 2.
            val b = snapshot("b", 5).copyWith(stateRevision = 1, epoch = 2)
            store.save(b).assert().isEqualTo(SnapshotSaveOutcome.Written)
            val unclaimed = snapshot("b", 6).copyWith(stateRevision = 1, epoch = 0)
            store.save(unclaimed).assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
            store.load(b.ref).assertSameAs(unclaimed.copyWith(staleVersion = 6))
        }

    @Test
    fun `old-node replay never marks a newer-epoch row stale`(): Unit = runBlocking {
        val store = createStore()
        val healthy = snapshot("a", 10).copyWith(stateRevision = 1, epoch = 2)
        store.save(healthy).assert().isEqualTo(SnapshotSaveOutcome.Written)
        // Replaying an older or equal version from epoch 1 or epoch 0 leaves the newer-epoch row clean.
        store.save(snapshot("a", 5).copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.Refused)
        store.save(snapshot("a", 10).copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.Refused)
        store.save(snapshot("a", 5).copyWith(epoch = 0)).assert().isEqualTo(SnapshotSaveOutcome.Refused)
        store.load(healthy.ref).assertSameAs(healthy)
        store.rebuild.pending(type, 2, limit = 10).assert().isEmpty()
        // Conversely, a newer-epoch writer meeting an older-epoch row at the same or higher version marks it stale.
        val older = snapshot("b", 5).copyWith(stateRevision = 1, epoch = 1)
        store.save(older).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.save(snapshot("b", 5).copyWith(epoch = 2)).assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
        store.load(older.ref).assertSameAs(older.copyWith(staleVersion = 5))
    }

    @Test
    fun `a rewrite lands only on the row it read`(): Unit = runBlocking {
        val store = createStore()
        val stored = snapshot("a", 4).copyWith(stateRevision = 2, epoch = 1)
        store.save(stored).assert().isEqualTo(SnapshotSaveOutcome.Written)
        val tag = checkNotNull(store.load(stored.ref)).tag
        tag.assert().isEqualTo(SnapshotTag(4, 1, stored.schemaFingerprint, null))

        // Rewrite never inserts a missing row.
        val missing = snapshot("missing", 2).copyWith(epoch = 1)
        store.rebuild.rewrite(missing, SnapshotTag(2, 0, missing.schemaFingerprint, null)).assert().isFalse()
        store.load(missing.ref).assert().isNull()

        // Any mismatch in version, epoch, schemaFingerprint, or staleVersion refuses the rewrite.
        val candidate = snapshot("a", 4).copyWith(state = """{"rebuilt":true}""", epoch = 2)
        store.rebuild.rewrite(candidate, SnapshotTag(3, tag.epoch, tag.schemaFingerprint, tag.staleVersion))
            .assert().isFalse()
        store.rebuild.rewrite(candidate, SnapshotTag(tag.version, 0, tag.schemaFingerprint, tag.staleVersion))
            .assert().isFalse()
        store.rebuild.rewrite(candidate, SnapshotTag(tag.version, tag.epoch, "other", tag.staleVersion))
            .assert().isFalse()
        store.rebuild.rewrite(candidate, SnapshotTag(tag.version, tag.epoch, tag.schemaFingerprint, 4))
            .assert().isFalse()
        // Lower version or lower epoch than the tag is refused.
        store.rebuild.rewrite(snapshot("a", 3).copyWith(epoch = 2), tag).assert().isFalse()
        store.rebuild.rewrite(snapshot("a", 4).copyWith(epoch = 0), tag).assert().isFalse()
        store.load(stored.ref).assertSameAs(stored)

        // Exact tag matches: rewrite succeeds even when stateRevision is lower (rollback).
        store.rebuild.rewrite(candidate, tag).assert().isTrue()
        store.load(candidate.ref).assertSameAs(candidate)
        // Reusing the old tag now fails.
        store.rebuild.rewrite(candidate.copyWith(state = """{"stale":true}"""), tag).assert().isFalse()
        store.load(candidate.ref).assertSameAs(candidate)

        // A concurrent markStale invalidates an un-stale tag.
        val beforeMark = checkNotNull(store.load(candidate.ref)).tag
        store.rebuild.markStale(candidate.ref).assert().isTrue()
        store.rebuild.rewrite(candidate.copyWith(epoch = 3), beforeMark).assert().isFalse()
        val afterMark = checkNotNull(store.load(candidate.ref)).tag
        afterMark.staleVersion.assert().isEqualTo(4)
        store.rebuild.rewrite(candidate.copyWith(epoch = 3), afterMark).assert().isTrue()
        store.load(candidate.ref).assertSameAs(candidate.copyWith(epoch = 3))
    }

    @Test
    fun `an incomplete save marks its version stale, over a lower mark and never below a higher one`(): Unit =
        runBlocking {
            val store = createStore()
            listOf("low" to 3, "high" to 6).forEach { (id, mark) ->
                store.save(snapshot(id, 2).copyWith(stateRevision = 2, epoch = 2))
                    .assert().isEqualTo(SnapshotSaveOutcome.Written)
                store.save(snapshot(id, mark).copyWith(epoch = 1))
                    .assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
                store.save(snapshot(id, 4).copyWith(stateRevision = 2, epoch = 2).lacking())
                    .assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
            }
            val high = type.ref("tenant", "high")
            store.rebuild.pending(type, 2, limit = 10).map { it.ref }
                .assert().containsExactly(high, type.ref("tenant", "low"))
            listOf("low", "high").forEach { id ->
                val tag = checkNotNull(store.load(type.ref("tenant", id))).tag
                store.rebuild.rewrite(snapshot(id, 4).copyWith(stateRevision = 2, epoch = 2), tag).assert().isTrue()
            }
            store.rebuild.pending(type, 2, limit = 10).map { it.ref }.assert().containsExactly(high)
            val highTag = checkNotNull(store.load(high)).tag
            store.rebuild.rewrite(snapshot("high", 6).copyWith(stateRevision = 2, epoch = 2), highTag).assert().isTrue()
            store.rebuild.pending(type, 2, limit = 10).assert().isEmpty()
        }

    @Test
    fun `a batch leaves its incomplete snapshots pending, and only those`(): Unit = runBlocking {
        val store = createStore()
        store.save(snapshot("d", 2).copyWith(stateRevision = 2, epoch = 2))
        store.save(snapshot("d", 6).copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
        val dTag = checkNotNull(store.load(type.ref("tenant", "d"))).tag
        store.rebuild.rewrite(snapshot("d", 3).copyWith(epoch = 2), dTag).assert().isTrue()
        store.save(snapshot("e", 1).copyWith(epoch = 2))
        val batch = listOf(
            snapshot("a", 1).copyWith(epoch = 2),
            snapshot("b", 1).lacking().copyWith(epoch = 2),
            snapshot("c", 1).copyWith(epoch = 2),
            snapshot("c", 2).lacking().copyWith(epoch = 2),
            snapshot("d", 4).lacking().copyWith(epoch = 2),
            snapshot("e", 2).lacking().copyWith(epoch = 2),
            snapshot("f", 1).lacking().copyWith(epoch = 2),
            snapshot("f", 2).copyWith(epoch = 2),
        )
        store.saveAll(batch).assert().containsExactly(
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.WrittenPending,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.WrittenPending,
            SnapshotSaveOutcome.WrittenPending,
            SnapshotSaveOutcome.WrittenPending,
            SnapshotSaveOutcome.WrittenPending,
            SnapshotSaveOutcome.Written,
        )
        store.rebuild.pending(type, 2, limit = 10).map { it.ref.id }.assert().containsExactly("b", "c", "d", "e")
        store.saveAll(
            listOf(
                snapshot("b", 2).copyWith(epoch = 2),
                snapshot("c", 3).copyWith(epoch = 2),
                snapshot("d", 5).copyWith(epoch = 2),
                snapshot("e", 3).copyWith(epoch = 2),
            ),
        ).assert().containsExactly(
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.WrittenPending,
            SnapshotSaveOutcome.Written,
        )
        store.rebuild.pending(type, 2, limit = 10).map { it.ref.id }.assert().containsExactly("d")
        store.saveAll(
            listOf(snapshot("d", 6).copyWith(epoch = 2))
        ).assert().containsExactly(SnapshotSaveOutcome.Written)
        store.rebuild.pending(type, 2, limit = 10).assert().isEmpty()
    }

    @Test
    fun `a scan from the first lists every rewrite, refused save and batch that returned before it, at once`(): Unit =
        runBlocking {
            val store = createStore()
            listOf("a", "b", "c").forEach {
                store.save(snapshot(it, 2).copyWith(stateRevision = 3, epoch = 3))
                    .assert().isEqualTo(SnapshotSaveOutcome.Written)
            }
            store.rebuild.pending(type, 3, limit = 10).assert().isEmpty()
            store.save(snapshot("a", 3).copyWith(stateRevision = 3, epoch = 2))
                .assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
            store.save(snapshot("b", 5).copyWith(stateRevision = 2, epoch = 2))
                .assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
            store.saveAll(listOf(snapshot("c", 6).copyWith(stateRevision = 2, epoch = 2)))
                .assert().containsExactly(SnapshotSaveOutcome.RefusedPending)
            store.rebuild.pending(type, 3, limit = 10).map { it.ref.id }.assert().containsExactly("a", "b", "c")
        }

    @Test
    fun `pending snapshots come in key order, page by page, of one type`(): Unit = runBlocking {
        val store = createStore()
        val other = AggregateType(context, "other")
        listOf("t2" to "a", "t1" to "b", "t1" to "a", "t1" to "a~", "t1" to "aé").forEach { (tenant, id) ->
            store.save(snapshot(id, 1, tenant = tenant).copyWith(epoch = 1)).written.assert().isTrue()
        }
        store.save(snapshot("current", 1, tenant = "t1").copyWith(epoch = 2)).written.assert().isTrue()
        store.save(snapshot("a", 1, tenant = "t1", aggregate = other).copyWith(epoch = 1)).written.assert().isTrue()
        val expected = listOf("t1" to "a", "t1" to "a~", "t1" to "aé", "t1" to "b", "t2" to "a").map { (tenant, id) ->
            type.ref(tenant, id)
        }
        store.rebuild.pending(type, 2, limit = 10).map { it.ref }.assert().isEqualTo(expected)
        val first = store.rebuild.pending(type, 2, limit = 2)
        first.map { it.ref }.assert().isEqualTo(expected.take(2))
        val second = store.rebuild.pending(type, 2, first.last().ref, limit = 2)
        second.map { it.ref }.assert().isEqualTo(expected.subList(2, 4))
        store.rebuild.pending(type, 2, second.last().ref, limit = 2).map { it.ref }.assert()
            .isEqualTo(expected.subList(4, 5))
        store.rebuild.pending(type, 2, expected.last(), limit = 2).assert().isEmpty()
        store.rebuild.pending(type, 1, limit = 10).map { it.ref }.assert()
            .containsExactly(type.ref("t1", "current"))
        store.rebuild.pending(AggregateType(context, "none"), 1, limit = 10).assert().isEmpty()
    }

    @Test
    fun `several snapshots load back together as each loads alone, a key twice once, an absent one left out`(): Unit =
        runBlocking {
            val store = createStore()
            val other = AggregateType(context, "other")
            val saved = listOf(
                snapshot("a", 2).copyWith(epoch = 1),
                snapshot("a", 5, tenant = "t2").copyWith(epoch = 2),
                snapshot("b", 1, deleted = true).copyWith(epoch = 1),
                snapshot("c", 3, aggregate = other).copyWith(epoch = 1),
            )
            saved.forEach { store.save(it).written.assert().isTrue() }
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
        store.save(snapshot("a", 1)).written.assert().isTrue()
        store.loadAll(emptyList()).assert().isEmpty()
    }

    @Test
    fun `a snapshot loaded together is the highest version saved`(): Unit = runBlocking {
        val store = createStore()
        store.save(snapshot("a", 1).copyWith(epoch = 1)).written.assert().isTrue()
        store.save(snapshot("a", 3).copyWith(epoch = 1)).written.assert().isTrue()
        store.save(snapshot("a", 2).copyWith(epoch = 1)).written.assert().isFalse()
        store.loadAll(listOf(type.ref("tenant", "a")))[type.ref("tenant", "a")]
            .assertSameAs(snapshot("a", 3).copyWith(epoch = 1))
    }

    @Test
    fun `every reachable save decision cell matches the contract through save`(): Unit = runBlocking {
        val store = createStore()
        SnapshotSaveMatrix.verify(store, type, prefix = "ms", batched = false)
    }

    @Test
    fun `every reachable save decision cell matches the contract through saveAll`(): Unit = runBlocking {
        val store = createStore()
        SnapshotSaveMatrix.verify(store, type, prefix = "mb", batched = true)
    }

    @Test
    fun `concurrent saves over a marked row leave the highest version`(): Unit = runBlocking {
        val store = createStore()
        val ref = type.ref("tenant", "marked-concurrent")
        store.save(snapshot("marked-concurrent", 1).copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.rebuild.markStale(ref).assert().isTrue()
        val versions = (2..CONCURRENT_VERSIONS).shuffled()
        val written = coroutineScope {
            versions.map { version ->
                async(Dispatchers.Default) {
                    store.save(snapshot("marked-concurrent", version).copyWith(epoch = 1)).written
                }
            }.awaitAll()
        }
        written.assert().contains(true)
        store.load(ref).assertSameAs(snapshot("marked-concurrent", CONCURRENT_VERSIONS).copyWith(epoch = 1))
        store.save(snapshot("marked-concurrent", CONCURRENT_VERSIONS).copyWith(epoch = 1))
            .assert().isEqualTo(SnapshotSaveOutcome.Refused)
    }

    @Test
    fun `newest returns the latest snapshot of a type by lastEventTime and version, or Unsupported`(): Unit =
        runBlocking {
            val store = createStore()
            when (val empty = store.rebuild.newest(type)) {
                is SnapshotNewest.Unsupported -> {
                    store.save(snapshot("a", 1)).written.assert().isTrue()
                    store.rebuild.newest(type).assert().isEqualTo(SnapshotNewest.Unsupported)
                    return@runBlocking
                }
                is SnapshotNewest.None -> Unit
                is SnapshotNewest.Found -> error("An empty snapshot table must not answer Found: $empty")
            }

            val other = AggregateType(context, "other")
            val older = snapshot("older", 1).copyWith(lastEventTime = 1_700_000_000_100L)
            val tiedLow = snapshot("tied-low", 2).copyWith(lastEventTime = 1_700_000_000_300L)
            val tiedHigh = snapshot("tied-high", 5).copyWith(lastEventTime = 1_700_000_000_300L)
            val otherNewer = snapshot("other-newest", 1, aggregate = other)
                .copyWith(lastEventTime = 1_700_000_000_999L)
            listOf(older, tiedLow, tiedHigh, otherNewer).forEach { store.save(it).written.assert().isTrue() }

            val found = store.rebuild.newest(type)
            found.assert().isInstanceOf(SnapshotNewest.Found::class.java)
            (found as SnapshotNewest.Found).snapshot.assertSameAs(tiedHigh)
            store.rebuild.newest(AggregateType(context, "missing")).assert().isEqualTo(SnapshotNewest.None)
        }
}
