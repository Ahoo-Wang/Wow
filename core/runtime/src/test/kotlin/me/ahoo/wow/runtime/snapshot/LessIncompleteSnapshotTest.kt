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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.AggregateModelBuilder
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * The rebuild over snapshots of three releases of one state revision (#10399): N knows neither the discount nor the
 * rebate of the events N+2 commits, N+1 the discount alone. A snapshot of N+1 is incomplete too, and still better than
 * N's: it is written over N's and never the other way round, and stays pending until N+2 writes the whole one.
 */
class LessIncompleteSnapshotTest : IncompleteSnapshotFixtures() {
    data class Price(val amount: Int)
    data class RebatedPrice(val amount: Int, val rebate: Int = 0)

    /** The event of N, whose class lacks the discount, and whose [Price] lacks the rebate, as N+1's does. */
    data class Priced(val price: Price)
    data class PricedLess(val price: Price, val discount: Int = 0)
    data class PricedLeast(val price: RebatedPrice, val discount: Int = 0)

    private fun release(evolves: AggregateModelBuilder<Order>.() -> Unit): AggregateModel<Order> =
        aggregate<Order>(TYPE.context, TYPE.name) {
            initial { Order(it.id) }
            access(NUMBER) { it.number }
            evolves()
        }

    private val modelOfN = release { evolve<Priced>(PLACED) { total += it.price.amount } }
    private val modelOfN1 = release { evolve<PricedLess>(PLACED) { total += it.price.amount - it.discount } }

    /** N+2's, whose replay fails while [broken]. */
    private fun modelOfN2(broken: Boolean = false) = release {
        decide<Place>(Creation.ALLOWED) { _, body ->
            Decision.events(PricedLeast(RebatedPrice(body.amount, rebate = 2), body.discount))
        }
        evolve<PricedLeast>(PLACED) {
            check(!broken) { "This rebate does not replay." }
            total += it.price.amount - it.price.rebate - it.discount
        }
    }

    private suspend fun priced(id: String): AggregateRef = placed(id, by = modelOfN2())

    /** What [model]'s node leaves of [ref]: its snapshot, stale, in a table marked rebuilding. */
    private suspend fun leftBy(model: AggregateModel<Order>, ref: AggregateRef) {
        store.save(snapshotBy(model, ref)).written.assert().isTrue()
        leftStale(ref)
    }

    /** The snapshot of [ref] is the one [model]'s node writes, still pending, and the lease is free. */
    private suspend fun assertLeftAs(model: AggregateModel<Order>, ref: AggregateRef) {
        val epoch = checkNotNull(store.memory.table(TYPE)).epoch
        val expected = snapshotBy(model, ref).let { it.copyWith(epoch = epoch, staleVersion = it.version) }
        store.load(ref).assert().isEqualTo(expected)
        pending().assert().contains(ref)
        rebuilding().assert().isTrue()
        leases.owners(REBUILD_LEASE).assert().isEmpty()
    }

    @Test
    fun `node N+1 writes over node N's snapshot, never node N over its own, and node N+2 completes it`(): Unit =
        runBlocking {
            val (n, n1, n2) = listOf(modelOfN, modelOfN1, modelOfN2()).mapIndexed { index, model ->
                Node("n$index", model).also { it.maintenance.prepareWithMembership() }
            }
            val ref = priced("a")
            leftBy(modelOfN, ref)
            val lacks = "OrderPlaced:${Price::class.java.name}.rebate"
            store.load(ref)!!.schemaFingerprint.assert()
                .endsWith(" without $lacks, OrderPlaced:${Priced::class.java.name}.discount")

            n1.round()
            assertLeftAs(modelOfN1, ref)
            totalOf(ref).assert().isEqualTo(7)
            store.load(ref)!!.schemaFingerprint.assert().endsWith(" without $lacks")

            n.round()
            assertLeftAs(modelOfN1, ref)

            n2.round()
            totalOf(ref).assert().isEqualTo(5)
            store.load(ref)!!.incomplete.assert().isFalse()
            pending().assert().isEmpty()
            rebuilding().assert().isFalse()
        }

    @Test
    fun `node N+1 starts over at the shortest wait once it wrote over a snapshot of node N`(): Unit = runBlocking {
        val n1 = Node("n1", modelOfN1).also { it.maintenance.prepareWithMembership() }
        val own = priced("a")
        leftBy(modelOfN1, own)
        n1.rounds(1.hours)
        val ofN = priced("b")
        leftBy(modelOfN, ofN)
        n1.rounds(1.hours)

        assertLeftAs(modelOfN1, ofN)
        val (rewritten, next) = n1.replaysOf(ofN)
        (next - rewritten).assert().isBetween(1.minutes, 1.minutes + ROUND)
        // Nothing better to write from then on: it waits longer each time.
        n1.replaysOf(ofN).size.assert().isBetween(4, 8)
    }

    /** A mark of more fields than it names, which no node goes on from, not the one that wrote it either. */
    @Test
    fun `a snapshot that lacks more fields than its mark names is written over by one that names them`(): Unit =
        runBlocking {
            val n = Node("n", modelOfN).also { it.maintenance.prepareWithMembership() }
            val ref = priced("a")
            val named = snapshotBy(modelOfN, ref)
            val fingerprint = named.schemaFingerprint.substringBefore(" without ")
            store.save(named.copyWith(schemaFingerprint = "$fingerprint without *")).written.assert().isTrue()
            leftStale(ref)

            n.round()

            assertLeftAs(modelOfN, ref)
        }

    @Test
    fun `node N+1 leaves the entry node N+2 parked as it is, though it wrote a better snapshot`(): Unit = runBlocking {
        val n2 = Node("n2", modelOfN2(broken = true))
        val n1 = Node("n1", modelOfN1)
        listOf(n2, n1).forEach { it.maintenance.prepareWithMembership() }
        val ref = priced("a")
        leftBy(modelOfN, ref)
        n2.round()
        (ledger.parked(REWRITES, ref) != null).assert().isTrue()
        leftStale(ref)

        n1.round()

        assertLeftAs(modelOfN1, ref)
        (ledger.parked(REWRITES, ref) != null).assert().isTrue()
    }
}
