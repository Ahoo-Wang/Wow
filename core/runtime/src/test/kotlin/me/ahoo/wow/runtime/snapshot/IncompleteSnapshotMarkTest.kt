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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.LruStateCache
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.hours

/**
 * An incomplete snapshot in the store is told by its table (#10399): the snapshot subscription marks the table
 * rebuilding before it is done with the entry, so before the checkpoint passes it, whether it wrote the snapshot itself
 * or met the one of a node that ended before it marked the table. A node that knows the field then rewrites it.
 */
class IncompleteSnapshotMarkTest : IncompleteSnapshotFixtures() {
    private val writes = SnapshotWrites(store, maxBatch = 8, epochOf = { 1 })

    private fun subscription(model: AggregateModel<Order>) =
        SnapshotSubscription(TYPE.context, listOf(model), store, Kernel(log, codec), log, codec, epochOf = { 1 })

    /** Handles the entry of [ref]'s [version], as the runtime does before its checkpoint passes it. */
    private suspend fun SnapshotSubscription.handle(ref: AggregateRef, version: Int = 1) {
        val stream = log.read(ref, version, version).first()
        subscription.handle(subscription.decoder.decode(stream, LogPosition(0, version.toLong()), null))
    }

    private suspend fun clearRebuilding() {
        val table = checkNotNull(store.memory.table(TYPE))
        store.memory.replace(TYPE, table, table.finished()).assert().isTrue()
    }

    /** Node N wrote the snapshot of [ref] and ended before it marked the table: nothing tells the table of it. */
    private suspend fun crashedAfterSave(ref: AggregateRef) {
        store.save(incompleteOf(ref).copyWith(epoch = 1)).written.assert().isTrue()
        rebuilding().assert().isFalse()
        store.marks.assert().isEmpty()
    }

    @Test
    fun `a write of an incomplete snapshot marks its table rebuilding before it returns, one saved alone too`(): Unit =
        runBlocking {
            listOf(false, true).forEach { alone ->
                claimed()
                val ref = placed("alone-$alone")
                writes.save(incompleteOf(ref), alone = alone).assert().isTrue()
                rebuilding().assert().describedAs("rebuilding after a save, alone: $alone").isTrue()
                store.marks.assert().containsExactly(1)
                // Rebuilt since: the next one marks it again.
                clearRebuilding()
                store.marks.clear()
            }
        }

    @Test
    fun `a write whose mark failed fails, and its retry, refused by the snapshot it wrote, marks the table`(): Unit =
        runBlocking {
            claimed()
            val written = incompleteOf(placed("a")).copyWith(epoch = 1)
            store.failing = 1

            assertThrows<StorageUnavailableException> { writes.save(written) }.message.assert()
                .isEqualTo("The mark failed.")
            store.load(written.ref).assert().isEqualTo(written.copyWith(staleVersion = written.version))
            rebuilding().assert().isFalse()

            writes.save(written).assert().isFalse()
            rebuilding().assert().isTrue()
        }

    @Test
    fun `a mark that failed fails the write of the incomplete snapshot alone, not the complete ones written with it`():
        Unit = runBlocking {
        claimed()
        val written = listOf(
            snapshotBy(newer, placed("complete", 0)).copyWith(epoch = 1),
            incompleteOf(placed("incomplete")).copyWith(epoch = 1),
        )
        store.failing = 1
        val outcomes = SnapshotTableMarks(store).after(
            written.map { SnapshotWrites.Write(it, partition = 0) },
            listOf(SnapshotSaveOutcome.Written, SnapshotSaveOutcome.WrittenPending),
        )
        outcomes.first().assert().isSameAs(SnapshotSaveOutcome.Written)
        (outcomes.last() as SnapshotSaveOutcome.Failed).cause.assert().hasMessage("The mark failed.")
    }

    @Test
    fun `a write of a complete snapshot, or of an incomplete one a complete one refuses, marks nothing`(): Unit =
        runBlocking {
            claimed()
            val ref = placed("a")
            writes.save(snapshotBy(newer, ref)).assert().isTrue()
            writes.save(incompleteOf(ref)).assert().isFalse()
            store.marks.assert().isEmpty()
            rebuilding().assert().isFalse()
        }

    @Test
    fun `a table that was removed gets no mark, while a rebuilding table still bumps marks`(): Unit =
        runBlocking {
            claimed()
            SnapshotTableMarks.markTable(store.memory, TYPE)
            val beforeMarks = checkNotNull(store.memory.table(TYPE)).marks
            writes.save(incompleteOf(placed("a"))).assert().isTrue()
            checkNotNull(store.memory.table(TYPE)).marks.assert().isEqualTo(beforeMarks + 1)

            clearRebuilding()
            store.marks.clear()
            store.removed = true
            writes.save(incompleteOf(placed("b")))
            store.marks.assert().isEmpty()
        }

    @Test
    fun `a node that finds the incomplete snapshot of one that ended before its mark marks the table, either version`():
        Unit = runBlocking {
        listOf("N" to older, "N+1" to newer).forEach { (name, model) ->
            claimed()
            val ref = placed(name)
            crashedAfterSave(ref)

            subscription(model).handle(ref)

            rebuilding().assert().describedAs("rebuilding once $name took the entry again").isTrue()
            // Left to the rebuild, which reads the whole log.
            val expected = incompleteOf(ref).let { it.copyWith(epoch = 1, staleVersion = it.version) }
            store.load(ref).assert().isEqualTo(expected)
            clearRebuilding()
            store.marks.clear()
        }
    }

    /** The view is there because the command ran on this node, the entry because node N ended with its partition. */
    @Test
    fun `a node that holds the entry's state marks the table too, its complete snapshot refused by the incomplete one`():
        Unit = runBlocking {
        claimed()
        val taking = subscription(newer)
        val ref = TYPE.ref("t", "a")
        taking.views.recordCommitted(newer, commit(newer, ref, DISCOUNT))
        crashedAfterSave(ref)

        taking.handle(ref)

        val expected = incompleteOf(ref).let { it.copyWith(epoch = 1, staleVersion = it.version) }
        store.load(ref).assert().isEqualTo(expected)
        rebuilding().assert().isTrue()
    }

    @Test
    fun `an entry whose mark failed fails, and marks the table when it is taken again`(): Unit = runBlocking {
        claimed()
        val ref = placed("a")
        crashedAfterSave(ref)
        val taking = subscription(newer)
        store.failing = 1

        assertThrows<StorageUnavailableException> { taking.handle(ref) }.message.assert().isEqualTo("The mark failed.")
        rebuilding().assert().isFalse()

        taking.handle(ref)
        rebuilding().assert().isTrue()
    }

    @JsonIgnoreProperties("discount")
    data class PlacedGivingUp(val amount: Int)

    /** The release that names the field no release is to read, as the warning of it asks. */
    private val givingUp: AggregateModel<Order> = aggregate<Order>(TYPE.context, TYPE.name) {
        initial { Order(it.id) }
        access(NUMBER) { it.number }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(PlacedGivingUp(body.amount)) }
        evolve<PlacedGivingUp>(PLACED) { total += it.amount }
    }

    /**
     * Commits to [ref], whose snapshot lacks the field, on one node of [model] that keeps its state: once from the
     * snapshot, and once more from the cache after the rebuild took the table. Whether each left the table rebuilding.
     */
    private suspend fun rebuildingAfterCommits(model: AggregateModel<Order>, ref: AggregateRef): List<Boolean> {
        val states = LruStateCache(capacity = 16)
        val kernel = Kernel(log, codec, states = states, snapshots = store)
        val written = SnapshotSubscription(TYPE.context, listOf(model), store, kernel, log, codec, epochOf = { 1 })
        val node = Node("node", model)
        return (2..3).map { version ->
            node.rounds(1.hours)
            val body = Command("c-$ref-$version", "r-$ref-$version", ref, Place(AMOUNT))
            written.views.recordCommitted(model, kernel.execute(model, body) as CommandOutcome.Committed)
            written.handle(ref, version)
            store.load(ref)!!.version.assert().isEqualTo(version)
            rebuilding().also { pending().contains(ref).assert().isEqualTo(it) }
        }
    }

    /** The way out the warning and the guide name: it holds for an aggregate the node keeps in its cache as well. */
    @Test
    fun `once a release gives the field up, a commit from a snapshot without it marks the table no more`(): Unit =
        runBlocking {
            claimed()
            val ref = placed("a")
            val lacking = incompleteOf(ref).copyWith(epoch = 1)
            // One class of two releases, which are two classes here.
            store.save(
                lacking.copyWith(
                    schemaFingerprint = lacking.schemaFingerprint
                        .replace(Placed::class.java.name, PlacedGivingUp::class.java.name),
                ),
            ).written.assert().isTrue()
            Kernel(log, codec, snapshots = store).snapshotState(givingUp, store.load(ref)!!).assert().isNotNull()
            rebuildingAfterCommits(givingUp, ref).assert().containsExactly(false, false)
            store.marks.assert().isEmpty()
        }

    @Test
    fun `while no release gives the field up, each commit from a snapshot without it marks the table`(): Unit =
        runBlocking {
            claimed()
            val ref = placed("a")
            store.save(incompleteOf(ref).copyWith(epoch = 1)).written.assert().isTrue()
            rebuildingAfterCommits(older, ref).assert().containsExactly(true, true)
            store.load(ref)!!.schemaFingerprint.assert().isEqualTo(incompleteOf(ref).schemaFingerprint)
        }

    @Test
    fun `an entry whose snapshot is stored complete marks nothing`(): Unit = runBlocking {
        claimed()
        val ref = placed("a")
        store.save(snapshotBy(newer, ref).copyWith(epoch = 1)).written.assert().isTrue()
        listOf(older, newer).forEach { subscription(it).handle(ref) }
        store.marks.assert().isEmpty()
        rebuilding().assert().isFalse()
    }
}
