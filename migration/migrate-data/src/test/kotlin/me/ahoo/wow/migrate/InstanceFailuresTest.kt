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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.coroutines.cancellation.CancellationException

/**
 * What one instance a run cannot read, rebuild or write does to each command (#7876), the one rule ([orFailed]): a
 * command that judges or derives instances one by one (`check --decode`, `compare`, `snapshot`) prints it as `FAILED`,
 * goes on, counts it apart, records it, takes it again on its next run, and exits 1 once every aggregate is done; one
 * that copies histories in order (`import`) stops at it, naming it, its checkpoint before it, and resumes there.
 */
internal class InstanceFailuresTest : MigrateDataFixtures() {
    /**
     * A row: [defect] breaks one instance, [prepare] runs before [command], which exits [exit], prints each of [named]
     * and [wentOn] (that it went on past the instance), and leaves [checkpoint] true; run again, it names it again.
     */
    class Row(
        val defect: InstanceFailuresTest.() -> Unit,
        val prepare: List<String>,
        val command: List<String>,
        val exit: Int,
        val named: List<String>,
        val wentOn: String?,
        val checkpoint: InstanceFailuresTest.() -> Boolean,
    )

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `one instance a run cannot read, rebuild or write`(case: String, row: Row) {
        row.defect(this)
        val config = config().toString()
        row.prepare.forEach { run(it, "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK) }
        output.reset()

        run(*row.command.toTypedArray(), "--config", config).assert().describedAs(printed).isEqualTo(row.exit)
        printed.assert().contains(row.named)
        row.wentOn?.let { printed.assert().contains(it) }
        row.checkpoint(this).assert().describedAs("$case: the checkpoint").isTrue()

        // The next run takes the instance again: it fails again while the defect stands.
        output.reset()
        run(*row.command.toTypedArray(), "--config", config).assert().describedAs(printed).isEqualTo(row.exit)
        printed.assert().contains(row.named)
    }

    @Test
    @Suppress("ThrowsCount") // One failure of each kind the rule tells apart.
    fun `the rule reports an instance's failure, and leaves a cancellation or a store unavailable to end the run`() {
        val reported = ArrayList<String>()
        fun instance(block: suspend () -> String?) = runBlocking { orFailed({ "the instance" }, reported::add, block) }
        instance { throw IllegalStateException("broken") }.assert().isNull()
        instance { "done" }.assert().isEqualTo("done")
        assertThrows<CancellationException> { instance { throw CancellationException("stopped") } }
        assertThrows<StorageUnavailableException> { instance { throw StorageUnavailableException("down") } }
        reported.assert().containsExactly("FAILED the instance: broken")
    }

    @Test
    fun `failed instances are recorded up to the limit, and none once past it`() {
        emptyList<String>().recording(listOf("a")).assert().containsExactly("a")
        (null as List<String>?).recording(listOf("a")).assert().isNull()
        List(StateComparison.MAX_RECORDED) { "i$it" }.recording(listOf("a")).assert().isNull()
    }

    @Test
    fun `a 9x snapshot of no instance that does not read ends the comparison, naming it`() {
        val orphan = NineXExample.resource("cart-snapshot.json").replace(NineXExample.CART_ID, ORPHAN)
        nineXSnapshots = UnreadableSnapshot(
            InMemoryNineXSnapshotSource(NineXExample.snapshots() + NineXSnapshot.parse(orphan), source),
            ORPHAN,
        )
        val config = config().toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)

        run("compare", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED 9.x snapshot $ORPHAN has no version.")
    }

    @Test
    fun `a comparison again compares in full when a 9x snapshot taken since does not read`() {
        val config = config().toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        run("compare", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        output.reset()

        val read = nineXSnapshots
        nineXSnapshots = object : NineXSnapshotSource by read {
            override fun takenSince(aggregate: NineXAggregate, from: Long, after: String?, limit: Int) =
                throw MigrationException("9.x snapshot ${NineXExample.CART_ID} has no version.")
        }
        run("compare", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains(
            "example-service.cart is compared in full again: a 9.x snapshot taken since does not read: 9.x snapshot " +
                "${NineXExample.CART_ID} has no version.",
        )
    }

    /** The cart [NOT_REBUILT], whose last event removes `[null]`, a shape the V10 model refuses, with its snapshot. */
    private fun notRebuilt() {
        NineXExample.cartRemoving(NOT_REBUILT, "[null]").forEach(source::add)
        val snapshot = NineXExample.resource("cart-snapshot.json").replace(NineXExample.CART_ID, NOT_REBUILT)
        nineXSnapshots = InMemoryNineXSnapshotSource(NineXExample.snapshots() + NineXSnapshot.parse(snapshot), source)
    }

    /** The 9.x snapshot of the cart [NineXExample.CART_ID] does not read, as one without its version. */
    private fun unreadableSnapshot() {
        nineXSnapshots = UnreadableSnapshot(nineXSnapshots, NineXExample.CART_ID)
    }

    /** The V10 snapshot store refuses the cart [NineXExample.CART_ID]'s snapshot, as one beyond its size limit. */
    private fun refusedSnapshot() {
        snapshotStore = object : SnapshotStore by store {
            override suspend fun save(snapshot: SnapshotRecord): Boolean {
                if (snapshot.ref.id == NineXExample.CART_ID) {
                    throw StorageRefusedException("The snapshot of ${snapshot.ref} is beyond the size limit.")
                }
                return store.save(snapshot)
            }
        }
    }

    /** The V10 log refuses the streams of the cart [NineXExample.CART_ID]. */
    private fun refusedStream() {
        target = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                if (stream.ref.id == NineXExample.CART_ID) {
                    AppendOutcome.Rejected(StorageRefusedException("The stream is beyond the size limit."))
                } else {
                    log.append(stream, transport)
                }

            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
                streams.map { append(it.stream, it.transport) }
        }
    }

    private fun checkpoints(): ImportCheckpoints =
        FileCheckpointRepository(directory.resolve("migrate-data.checkpoint.json")).load()

    /** A snapshot source whose snapshot of [id] does not read, as a document without its version. */
    private class UnreadableSnapshot(private val snapshots: NineXSnapshotSource, private val id: String) :
        NineXSnapshotSource by snapshots {
        override fun snapshots(aggregate: NineXAggregate, after: NineXAggregateId?, limit: Int): List<NineXSnapshot> =
            snapshots.snapshots(aggregate, after, limit).onEach(::read)

        override fun snapshot(aggregate: NineXAggregate, id: String): NineXSnapshot? =
            snapshots.snapshot(aggregate, id)?.also(::read)

        override fun takenSince(aggregate: NineXAggregate, from: Long, after: String?, limit: Int) =
            snapshots.takenSince(aggregate, from, after, limit).onEach(::read)

        private fun read(snapshot: NineXSnapshot) {
            if (snapshot.aggregateId.id == id) {
                throw MigrationException("9.x snapshot $id has no version.")
            }
        }
    }

    companion object {
        private const val NOT_REBUILT = "cart-null"
        private const val ORPHAN = "cart-orphan"
        private val CART = NineXAggregate("example-service", "cart")
        private val ORDER = NineXAggregate("example-service", "order")

        @JvmStatic
        fun rows(): List<Arguments> = ROWS.map { (case, row) -> Arguments.of(case, row) }

        /** Each command, by the instance it cannot read, rebuild or write. */
        private val ROWS: List<Pair<String, Row>> = listOf(
            "check --decode, a state that does not rebuild" to Row(
                defect = { notRebuilt() },
                prepare = emptyList(),
                command = listOf("check", "--decode"),
                exit = MigrateData.FAILED,
                named = listOf(NOT_REBUILT, "example.cart.CartItemRemoved"),
                wentOn = "Decode check failed",
                checkpoint = { true },
            ),
            "compare, a state that does not rebuild" to Row(
                defect = { notRebuilt() },
                prepare = listOf("import"),
                command = listOf("compare"),
                exit = MigrateData.FAILED,
                named = listOf(
                    "FAILED example.cart/(0)/$NOT_REBUILT, the 9.x instance example-service.cart/(0)/$NOT_REBUILT v4: ",
                    "the event example.cart.CartItemRemoved@1 does not read",
                ),
                wentOn = "1 failed",
                checkpoint = { checkpoints().comparisonOf(CART)?.failedInstances == listOf(NOT_REBUILT) },
            ),
            "compare, a 9.x snapshot that does not read" to Row(
                defect = { unreadableSnapshot() },
                prepare = listOf("import"),
                command = listOf("compare"),
                exit = MigrateData.FAILED,
                named = listOf(
                    "FAILED the 9.x snapshot ${NineXExample.CART_ID} of example-service.cart: ",
                    "9.x snapshot ${NineXExample.CART_ID} has no version.",
                ),
                wentOn = "FAILED 1 instances of [example-service.cart] were not compared",
                checkpoint = {
                    checkpoints().comparisonOf(CART)?.failedInstances == listOf(NineXExample.CART_ID) &&
                        checkpoints().comparisonOf(ORDER)?.compared == 1L
                },
            ),
            "snapshot, a state that does not rebuild" to Row(
                defect = { notRebuilt() },
                prepare = listOf("import"),
                command = listOf("snapshot"),
                exit = MigrateData.FAILED,
                named = listOf(
                    "FAILED example.cart/(0)/$NOT_REBUILT, the 9.x instance example-service.cart/(0)/$NOT_REBUILT: ",
                    "the event example.cart.CartItemRemoved@1 does not read",
                ),
                wentOn = "FAILED 1 instances of [example-service.cart] have no V10 snapshot",
                checkpoint = {
                    checkpoints().snapshotsOf(CART)?.failedInstances?.map { it.id } == listOf(NOT_REBUILT)
                },
            ),
            "snapshot, a snapshot the store refuses" to Row(
                defect = { refusedSnapshot() },
                prepare = listOf("import"),
                command = listOf("snapshot"),
                exit = MigrateData.FAILED,
                named = listOf(
                    "FAILED example.cart/(0)/${NineXExample.CART_ID}, the 9.x instance " +
                        "example-service.cart/(0)/${NineXExample.CART_ID}: ",
                    "is beyond the size limit.",
                ),
                wentOn = "FAILED 1 instances of [example-service.cart] have no V10 snapshot",
                checkpoint = {
                    checkpoints().snapshotsOf(CART)?.failedInstances?.map { it.id } == listOf(NineXExample.CART_ID) &&
                        checkpoints().snapshotsOf(ORDER)?.written == 1L
                },
            ),
            "import, a stream the log refuses" to Row(
                defect = { refusedStream() },
                prepare = emptyList(),
                command = listOf("import"),
                exit = MigrateData.FAILED,
                named = listOf("FAILED 9.x stream ", "the log refuses example.cart/(0)/${NineXExample.CART_ID} v1: "),
                wentOn = null,
                checkpoint = { checkpoints().of(CART)?.completed != true },
            ),
        )
    }
}
