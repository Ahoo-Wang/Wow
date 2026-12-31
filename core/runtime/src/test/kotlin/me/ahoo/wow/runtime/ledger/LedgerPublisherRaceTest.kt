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

package me.ahoo.wow.runtime.ledger

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.ledger.PublisherCluster.Companion.ID
import me.ahoo.wow.runtime.ledger.PublisherCluster.Companion.REF
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.spi.ledger.ParkedAggregate
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.hours

/**
 * A late notice of a parking meets the resolution of it, which [LedgerPublisher] has not delivered or made yet: ops
 * still hears the end of that parking, and never the end of the one that stands.
 */
class LedgerPublisherRaceTest {
    private val cluster = PublisherCluster()
    private val a = cluster.a
    private val b = cluster.b
    private val ops = cluster.ops

    /** A late notice of [entry] on `a`, whose send ends as [sending]. */
    private suspend fun lateNotice(entry: ParkedAggregate, sending: Sending) {
        cluster.sending = { sending }
        a.notices(entry)
        cluster.sending = { Sending.DELIVERED }
    }

    /**
     * `a` tells ops of the parking A, which ends; `b` takes the partition over, and both tell of B, which stands. Then
     * a notice of A left behind on `a` is sent, which ends as [sending]. Returns A, which `a` has yet to resolve.
     */
    private suspend fun endedBehindTheStanding(sending: Sending): ParkedAggregate {
        val first = cluster.park("A")
        a.notices(first)
        val ended = cluster.end()
        b.takesOver()
        cluster.park("B")
        cluster.scan()
        cluster.nodes.forEach { it.sent.last().parkingId.assert().isEqualTo("B") }
        lateNotice(first, sending)
        return ended
    }

    private fun assertListsStanding() {
        a.ended.assert().containsExactly("A")
        ops.parkingId.assert().isEqualTo("B")
        ops.lists.assert().describedAs("ops lists the parking that stands").isTrue()
    }

    @Test
    fun `a parking ops took the end of, though its send failed, is ended again after a late notice opened it`(): Unit =
        runBlocking {
            val first = cluster.park("A")
            // Ops hears of it as it was marked, so the first notice is a request it has not taken.
            cluster.mark(Recoverable.RECOVERABLE)
            a.publisher.scan()
            cluster.sending = { Sending.LANDED }
            a.publisher.resolvedAutomatic(cluster.end())
            cluster.sending = { Sending.DELIVERED }
            ops.lists.assert().isFalse()
            // No scan sends the resolution again before ops forgets that the parking was resolved.
            repeat(OpsModel.RESOLVED_IDS) {
                a.notices(cluster.park())
                a.publisher.resolvedAutomatic(cluster.end())
            }

            a.notices(first)
            ops.parkingId.assert().isEqualTo("A")
            ops.lists.assert().describedAs("the late notice opened it again").isTrue()
            cluster.settle()
            val ends = a.sent.filter { !it.isParked && it.parkingId == "A" }
            ends.map { it.requestId }.assert().hasSize(2).doesNotHaveDuplicates()
        }

    @Test
    fun `a delayed resolution does not end the parking that stands, though a late notice came after that one`(): Unit =
        runBlocking {
            val ended = endedBehindTheStanding(Sending.LOST)
            a.publisher.resolvedAutomatic(ended)
            assertListsStanding()

            cluster.confirm()
            cluster.now += 24.hours.inWholeMilliseconds
            cluster.scan()
            assertListsStanding()
            cluster.settle()
        }

    @Test
    fun `a delayed resolution that finds the publisher busy does not end the parking that stands on another node`():
        Unit = runBlocking {
        val ended = endedBehindTheStanding(Sending.LANDED)
        ops.parkingId.assert().isEqualTo("A")
        cluster.duringScan = { a.publisher.resolvedAutomatic(ended) }
        a.publisher.scan()
        assertListsStanding()
        cluster.settle()
    }

    @Test
    fun `a resolution whose ledger read fails does not fail the retry, and is sent by the next scan`(): Unit =
        runBlocking {
            var down = true
            val sent = ArrayList<CommandWire>()
            val parked = ParkedOps { if (down) error("The ledger is unreachable.") else emptyList() }
            val publisher = LedgerPublisher("shop-service", LedgerPublishing(), parked, { sent += it })
            publisher.resolvedAutomatic(ParkedAggregate.of(ID, REF, 0, 1, "broken", 1_000L, parkingId = "A"))
            sent.assert().isEmpty()

            down = false
            publisher.scan()
            sent.map { it.parkingId }.assert().containsExactly("A")
        }
}
