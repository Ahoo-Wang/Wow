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
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.snapshot.SnapshotFill.BACKFILL
import me.ahoo.wow.spi.snapshot.SnapshotFill.SUBSCRIPTION
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.tck.ExactJson
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The [SnapshotStore] contract (documentation/designs/03-log-and-snapshot.md §3) every backend passes. A
 * backend's test extends it and supplies a fresh, empty store from [createStore].
 */
@WowSpi
abstract class SnapshotStoreSpec {
    /** A new, empty snapshot store of bounded context [context]. */
    protected abstract fun createStore(context: String): SnapshotStore

    /** Each test gets its own context, so a backend that keeps snapshots per context isolates the tests. */
    private val context = "tck_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX)
    private val type = AggregateType(context, "aggregate")

    private fun createStore(): SnapshotStore = createStore(context)

    /** The store's rebuild control plane: a store without one skips the tests of it. */
    private val SnapshotStore.rebuild: SnapshotRebuildStore
        get() = rebuilds.also { assumeTrue(it != null, "The store has no rebuild control plane.") }!!

    protected fun snapshot(
        id: String,
        version: Int,
        tenant: String = "tenant",
        aggregate: AggregateType = type,
        scope: Scope = Scope("owner", "space"),
        deleted: Boolean = false,
        access: Map<String, Any?> = mapOf(
            "region" to "east",
            "level" to 2L,
            "teams" to listOf("a", "b"),
            "lead" to null
        ),
        operator: Operator? = Operator("bob", tenant),
        firstOperator: Operator? = Operator("alice ü", "home", actedElsewhere = true),
        schedules: Map<String, ScheduleRule> = mapOf(
            "pay-timeout" to ScheduleRule.After(1_800_000),
            "report" to ScheduleRule.Cron("0 0 9 * * *", "Asia/Shanghai", Misfire.CATCH_UP),
            "remind" to ScheduleRule.At(FIRST_EVENT_TIME + 60_000),
        ),
    ) = SnapshotRecord(
        ref = aggregate.ref(tenant, id),
        version = version,
        schemaFingerprint = "fingerprint-$version",
        state = """{"id":"$id","version":$version,"text":"ü \" é","items":[{"sku":"a","quantity":2}],"note":null}""",
        scope = scope,
        deleted = deleted,
        firstEventTime = FIRST_EVENT_TIME,
        lastEventTime = FIRST_EVENT_TIME + version,
        access = access,
        operator = operator,
        firstOperator = firstOperator,
        schedules = schedules,
    )

    private fun SnapshotRecord?.assertSameAs(expected: SnapshotRecord) {
        this.assert().isNotNull()
        val loaded = checkNotNull(this)
        // A backend may store the state as JSON and give it back reformatted: compare it as JSON.
        ExactJson.of(loaded.state).assert().isEqualTo(ExactJson.of(expected.state))
        loaded.copyWith(state = expected.state).assert().isEqualTo(expected)
    }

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
    fun `a table's first claim records it at the revision, not yet backfilled, with who fills it`(): Unit =
        runBlocking {
            val store = createStore()
            val other = AggregateType(context, "other")
            store.rebuild.table(type).assert().isNull()
            store.rebuild.claim(type, 1, SUBSCRIPTION).assert()
                .isEqualTo(SnapshotTable(1, rebuilding = false, backfilled = false, fill = SUBSCRIPTION))
            store.rebuild.table(type).assert()
                .isEqualTo(SnapshotTable(1, rebuilding = false, backfilled = false, fill = SUBSCRIPTION))
            store.rebuild.claim(other, 2, BACKFILL).assert()
                .isEqualTo(SnapshotTable(2, rebuilding = true, backfilled = false, fill = BACKFILL))
            store.rebuild.table(other).assert()
                .isEqualTo(SnapshotTable(2, rebuilding = true, backfilled = false, fill = BACKFILL))
            store.rebuild.claim(type, 1, BACKFILL).assert()
                .isEqualTo(SnapshotTable(1, rebuilding = false, backfilled = false, fill = SUBSCRIPTION))
        }

    @Test
    fun `a claim raises the revision, and lowers it only for a rollback, keeping who fills the table`(): Unit =
        runBlocking {
            val store = createStore()
            store.rebuild.claim(type, 1, BACKFILL)
            store.rebuild.mark(type, 1, backfilled = true).assert()
                .isEqualTo(SnapshotTable(1, rebuilding = false, fill = BACKFILL))
            store.rebuild.claim(type, 2, SUBSCRIPTION).assert()
                .isEqualTo(SnapshotTable(2, rebuilding = true, fill = BACKFILL))
            store.rebuild.mark(type, 1, rebuilding = false).assert().isNull()
            store.rebuild.mark(type, 2, rebuilding = false).assert().isEqualTo(SnapshotTable(2, fill = BACKFILL))
            store.rebuild.mark(type, 2).assert().isEqualTo(SnapshotTable(2, fill = BACKFILL))
            store.rebuild.mark(type, 1).assert().isNull()
            store.rebuild.claim(type, 1, SUBSCRIPTION).assert().isEqualTo(SnapshotTable(2, fill = BACKFILL))
            store.rebuild.claim(type, 2, SUBSCRIPTION, lower = true).assert()
                .isEqualTo(SnapshotTable(2, fill = BACKFILL))
            store.rebuild.claim(type, 1, SUBSCRIPTION, lower = true).assert()
                .isEqualTo(SnapshotTable(1, rebuilding = true, fill = BACKFILL))
            store.rebuild.table(type).assert().isEqualTo(SnapshotTable(1, rebuilding = true, fill = BACKFILL))
            store.rebuild.mark(AggregateType(context, "unclaimed"), 1, rebuilding = false).assert().isNull()
        }

    @Test
    fun `concurrent claims leave one revision`(): Unit = runBlocking {
        val store = createStore()
        val claimed = coroutineScope {
            (1..CONCURRENT_VERSIONS).map { index ->
                async(Dispatchers.Default) { store.rebuild.claim(type, index % 3 + 1, SUBSCRIPTION) }
            }.awaitAll()
        }
        claimed.forEach { it.revision.assert().isBetween(1, 3) }
        store.rebuild.table(type)!!.revision.assert().isEqualTo(3)
        store.rebuild.claim(type, 3, SUBSCRIPTION).revision.assert().isEqualTo(3)
    }

    @Test
    fun `concurrent first claims of two fills leave one, which every later claim reads`(): Unit = runBlocking {
        val store = createStore()
        val claimed = coroutineScope {
            (1..CONCURRENT_VERSIONS).map { index ->
                val fill = if (index % 2 == 0) SUBSCRIPTION else BACKFILL
                async(Dispatchers.Default) { store.rebuild.claim(type, 1, fill) }
            }.awaitAll()
        }
        // Certain: only the claim that creates the record writes its fill, which the store makes atomic, and each claim
        // returns the record after it, so every one of them reads the fill that first claim wrote.
        val recorded = store.rebuild.table(type)!!.fill
        claimed.map { it.fill }.distinct().assert().containsExactly(recorded)
    }

    /**
     * Removes [aggregate]'s table, its index, table or collection, under its record, as an operator would; false when
     * the store cannot, which skips the cases that need it. A store whose spec does not override it is not checked for
     * a table removed under its record (`SnapshotRebuildStore`'s contract): its spec says how its structure is removed.
     */
    protected open suspend fun removeTable(aggregate: AggregateType): Boolean = false

    @Test
    fun `a table removed under its record should be served no more, its record saying removed from then on`(): Unit =
        runBlocking {
            val store = createStore()
            val claimedOnly = AggregateType(context, "claimed")
            store.rebuild.claim(type, 1, SUBSCRIPTION)
            store.rebuild.claim(claimedOnly, 1, SUBSCRIPTION)
            store.rebuild.mark(type, 1, backfilled = true)
            store.save(snapshot("a", 1)).assert().isTrue()
            assumeTrue(removeTable(type), "The store cannot remove a table.")
            // As a node that starts again finds it.
            val restarted = createStore()
            restarted.rebuild.table(type).assert().isEqualTo(SnapshotTable(1, fill = SUBSCRIPTION, removed = true))
            // The first claim made the table before recording it: one claimed and never written is not removed.
            restarted.rebuild.table(claimedOnly)!!.removed.assert().isFalse()
            val ref = type.ref("tenant", "a")
            restarted.save(snapshot("a", 2)).assert().isFalse()
            restarted.saveAll(listOf(snapshot("a", 3), snapshot("b", 1))).map { it.written }.assert()
                .containsExactly(false, false)
            restarted.rebuild.rewrite(snapshot("a", 3)).assert().isFalse()
            restarted.rebuild.markStale(ref).assert().isFalse()
            restarted.load(ref).assert().isNull()
            restarted.rebuild.pending(type, 2, limit = 10).assert().isEmpty()
            restarted.rebuild.claim(type, 2, SUBSCRIPTION).removed.assert().isTrue()
            restarted.rebuild.mark(type, 2, rebuilding = false, backfilled = true)!!.removed.assert().isTrue()
            // Recorded, it stays removed for every store after, which does not create it again.
            val later = createStore()
            later.rebuild.table(type)!!.removed.assert().isTrue()
            later.save(snapshot("a", 4)).assert().isFalse()
            later.load(ref).assert().isNull()
            later.rebuild.table(claimedOnly)!!.removed.assert().isFalse()
        }

    protected companion object {
        private const val CONTEXT_SUFFIX = 12
        private const val CONCURRENT_VERSIONS = 32
        private const val FIRST_EVENT_TIME = 1_700_000_000_000L
    }
}
