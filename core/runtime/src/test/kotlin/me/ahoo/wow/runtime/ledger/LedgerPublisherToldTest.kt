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
import me.ahoo.wow.api.ledger.LedgerResolution
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.runtime.ledger.PublisherCluster.Companion.ID
import me.ahoo.wow.runtime.ledger.PublisherCluster.Companion.REF
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * Whoever told ops of a parking also tells it that it ended, under that parking's own id ([ToldParkings]): each way a
 * [LedgerPublisher] could lose one, which would leave the entry listed in ops with nothing parked behind it.
 */
class LedgerPublisherToldTest {
    private val cluster = PublisherCluster()
    private val a = cluster.a
    private val b = cluster.b
    private val ops = cluster.ops

    /** Runs [block] while every send ends as [sending]. */
    private suspend fun <T> sending(sending: Sending, block: suspend () -> T): T {
        cluster.sending = { sending }
        return block().also { cluster.sending = { Sending.DELIVERED } }
    }

    @Test
    fun `a retry that resolves a parking whose record was lost ends the parking ops still holds too`(): Unit =
        runBlocking {
            a.notices(cluster.park("park-a"))
            // The retry failed again and parked anew, which ops was not told of: it holds the first parking.
            sending(Sending.LOST) { a.notices(cluster.failAgain("park-b")) }
            ops.parkingId.assert().isEqualTo("park-a")

            a.publisher.resolvedAutomatic(cluster.end())
            a.ended.assert().containsExactly("park-b", "park-a")
            ops.lists.assert().isFalse()
        }

    @Test
    fun `a scan that finds the entry gone ends every parking ops was told of, one it was not surely told of included`():
        Unit = runBlocking {
        a.notices(cluster.park("park-a"))
        // Ops took this record, though the node heard that it failed.
        sending(Sending.LANDED) { a.notices(cluster.failAgain("park-b")) }
        sending(Sending.LOST) { a.notices(cluster.failAgain("park-c")) }
        ops.parkingId.assert().isEqualTo("park-b")

        cluster.end()
        a.publisher.scan()
        a.ended.assert().containsExactly("park-a", "park-b", "park-c")
        ops.lists.assert().isFalse()
        a.publisher.scan()
        a.ended.assert().describedAs("each is told once").hasSize(3)
    }

    @Test
    fun `an unsent resolution of a parking outlives those of the parkings after it`(): Unit = runBlocking {
        a.notices(cluster.park("park-a"))
        sending(Sending.LOST) {
            a.publisher.resolvedAutomatic(cluster.end())
            a.notices(cluster.park("park-b"))
            a.publisher.resolvedAutomatic(cluster.end())
        }
        ops.lists.assert().isTrue()

        a.publisher.scan()
        a.ended.assert().endsWith("park-a", "park-b")
        ops.lists.assert().isFalse()
    }

    @Test
    fun `resolutions that find the publisher busy wait each for its own parking`(): Unit = runBlocking {
        // `a` tells ops of the parking, and is gone; `b`, which runs the partition, resolves it and the next one while
        // its scan, which read the ledger before, holds its publisher.
        cluster.owner = b
        cluster.duringScan = {
            a.notices(cluster.park("park-a"))
            b.publisher.resolvedAutomatic(cluster.end())
            cluster.park("park-b")
            b.publisher.resolvedAutomatic(cluster.end())
        }
        b.publisher.scan()
        b.ended.assert().containsExactlyInAnyOrder("park-a", "park-b")
        ops.lists.assert().isFalse()
    }

    @Test
    fun `a resolution that waited is published though a later parking stands, surely held by ops or not yet`(): Unit =
        runBlocking {
            // The later parking's confirmation is still to come, or its first record is all ops needs.
            listOf(LedgerPublisher.CONFIRM_DELAY, Duration.ZERO).forEach { confirm ->
                val cluster = PublisherCluster(confirm)
                val first = cluster.park("park-a")
                cluster.failAgain("park-b")
                cluster.duringScan = { cluster.a.publisher.resolvedAutomatic(first) }
                cluster.a.publisher.scan()
                cluster.a.ended.assert().containsExactly("park-a")
                cluster.ops.parkingId.assert().isEqualTo("park-b")
                cluster.ops.lists.assert().isTrue()
            }
        }

    @Test
    fun `a parking still read as standing is not ended by its resolution, but by the next scan`(): Unit = runBlocking {
        a.notices(cluster.park("park-a"))
        cluster.duringScan = { a.publisher.resolvedAutomatic(cluster.end()) }
        a.publisher.scan()
        a.ended.assert().isEmpty()
        a.publisher.scan()
        a.ended.assert().containsExactly("park-a")
        ops.lists.assert().isFalse()
    }

    @Test
    fun `an earlier parking is ended alone while a later one is tracked, and once that is confirmed`(): Unit =
        runBlocking {
            val first = cluster.park("park-a")
            a.notices(first)
            a.notices(cluster.failAgain("park-b"))
            a.publisher.resolvedAutomatic(first)
            a.ended.assert().containsExactly("park-a")
            ops.parkingId.assert().isEqualTo("park-b")
            ops.lists.assert().isTrue()

            cluster.confirm()
            a.publisher.resolvedAutomatic(first)
            a.ended.assert().containsExactly("park-a", "park-a")
            a.sent.filterNot { it.isParked }.map { it.requestId }.distinct().assert()
                .describedAs("one told after the first was delivered is another request").hasSize(2)
            ops.parkingId.assert().isEqualTo("park-b")
            ops.lists.assert().isTrue()
            a.publisher.resolvedAutomatic(cluster.end())
            a.ended.assert().containsExactly("park-a", "park-a", "park-b")
            ops.lists.assert().isFalse()
        }

    @Test
    fun `the parkings before are forgotten once the confirmation of a later one is delivered, not before`(): Unit =
        runBlocking {
            a.notices(cluster.park("park-a"))
            a.notices(cluster.failAgain("park-b"))
            // Its confirmation is due, and lost: ops may still hold the first one, as far as the node knows.
            sending(Sending.LOST) { cluster.confirm() }
            val unconfirmed = cluster.end()
            a.publisher.resolvedAutomatic(unconfirmed)
            a.ended.assert().containsExactly("park-b", "park-a")

            a.sent.clear()
            a.notices(cluster.park("park-c"))
            a.notices(cluster.failAgain("park-d"))
            cluster.confirm()
            a.publisher.resolvedAutomatic(cluster.end())
            a.ended.assert().containsExactly("park-d")
            ops.lists.assert().isFalse()
        }

    @Test
    fun `a confirmation that replaces an earlier parking is a request of its own, so it says that ops holds this one`():
        Unit = runBlocking {
        // `b` tells ops of the later parking first; a notice of the earlier one left behind on `a` comes after it.
        val first = cluster.park("park-a")
        val second = cluster.failAgain("park-b")
        b.notices(second)
        a.notices(first)
        ops.parkingId.assert().isEqualTo("park-a")

        // The scan of `a` tells of the later parking under the request ops took from `b`, which changes nothing.
        a.publisher.scan()
        a.sent.last().requestId.assert().isEqualTo(b.sent.single().requestId)
        ops.parkingId.assert().isEqualTo("park-a")
        cluster.now += LedgerPublisher.CONFIRM_DELAY.inWholeMilliseconds
        a.publisher.scan()
        ops.parkingId.assert().isEqualTo("park-b")

        a.publisher.resolvedAutomatic(cluster.end())
        ops.lists.assert().isFalse()
    }

    @Test
    fun `a parking told again after another one goes under a request ops did not take yet`(): Unit = runBlocking {
        val first = cluster.park("park-a")
        val second = cluster.failAgain("park-b")
        a.notices(second)
        // A notice that waited for its turn comes late, and puts the earlier parking in the later one's place.
        a.notices(first)
        ops.parkingId.assert().isEqualTo("park-a")
        a.publisher.scan()
        ops.parkingId.assert().isEqualTo("park-b")
        a.sent.map { it.requestId }.distinct().assert().hasSize(3)
    }

    @Test
    fun `a node that lost the partition puts the parking that stands in the place of the one it told of`(): Unit =
        runBlocking {
            a.notices(cluster.park("park-a"))
            cluster.owner = b
            val second = cluster.failAgain("park-b")
            // `b` told ops of it already; `a` tells it again, under a request of its own, and does not end its own parking
            // before that is confirmed.
            b.notices(second)
            a.publisher.scan()
            a.sent.map { it.parkingId }.assert().containsExactly("park-a", "park-b")
            a.sent.last().requestId.assert().isNotEqualTo(b.sent.single().requestId)
            ops.parkingId.assert().isEqualTo("park-b")
            ops.lists.assert().isTrue()

            // Confirmed, it is the owner's alone: `a` sends nothing more, not even its end.
            cluster.confirm()
            a.sent.clear()
            cluster.now += 48.hours.inWholeMilliseconds
            a.publisher.scan()
            cluster.end()
            a.publisher.scan()
            a.sent.assert().isEmpty()
            b.publisher.scan()
            ops.lists.assert().isFalse()
        }

    @Test
    fun `a node that lost the partition ends its parking when the entry leaves the ledger before that`(): Unit =
        runBlocking {
            a.notices(cluster.park("park-a"))
            cluster.owner = b
            cluster.end()
            a.publisher.scan()
            a.ended.assert().containsExactly("park-a")
            ops.lists.assert().isFalse()
        }

    @Test
    fun `a node that does not run the partition ends no parking before the one that stands is confirmed`(): Unit =
        runBlocking {
            val first = cluster.park()
            val second = cluster.failAgain()
            a.notices(second)
            // Notices left behind on `b`: the earlier parking takes the later one's place, and the later one goes under
            // the request ops took from `a`, which it passes over.
            b.notices(first)
            b.notices(second)
            b.sent.last().requestId.assert().isEqualTo(a.sent.single().requestId)
            ops.parkingId.assert().isEqualTo("park-1")

            cluster.now += SCAN_INTERVAL
            b.publisher.scan()
            b.ended.assert().isEmpty()
            ops.lists.assert().isTrue()
            cluster.confirm()
            ops.parkingId.assert().isEqualTo("park-2")
            cluster.settle()
        }

    @Test
    fun `a node that ran the partition for a while ends no parking before the one that stands is confirmed`(): Unit =
        runBlocking {
            val first = cluster.park()
            a.notices(cluster.failAgain())
            b.notices(first)
            // The scan of `b` as the owner tells of the later parking under the request ops took from `a` already.
            b.takesOver()
            b.publisher.scan()
            b.sent.last().requestId.assert().isEqualTo(a.sent.single().requestId)
            ops.parkingId.assert().isEqualTo("park-1")

            a.takesOver()
            cluster.now += SCAN_INTERVAL
            cluster.scan()
            b.ended.assert().isEmpty()
            ops.lists.assert().isTrue()
            cluster.settle()
        }

    @Test
    fun `two nodes that tell of one parking anew in the same millisecond go under requests of their own`(): Unit =
        runBlocking {
            val first = cluster.park("A")
            a.notices(cluster.failAgain("B"), "c-1")
            b.notices(first)
            ops.parkingId.assert().isEqualTo("A")
            b.publisher.scan()
            b.sent.last().parkingId.assert().isEqualTo("B")
            b.sent.last().requestId.assert().isNotEqualTo(a.sent.single().requestId)
            ops.parkingId.assert().isEqualTo("B")
            cluster.settle()
        }

    @Test
    fun `each confirmation is a request of its own, whichever node sends it and however often`(): Unit = runBlocking {
        val entry = cluster.park()
        cluster.nodes.forEach { it.notices(entry) }
        // Its send fails once, on both: the next one is another request, as ops may have taken this one.
        sending(Sending.LANDED) { cluster.confirm() }
        cluster.scan()
        val sent = cluster.nodes.flatMap { it.sent }
        sent.assert().hasSize(6)
        sent.map { it.requestId }.distinct().assert().describedAs("the first record is one request").hasSize(5)
        cluster.settle()
    }

    @Test
    fun `a retry's resolution is published though this node surely told ops of an earlier parking only`(): Unit =
        runBlocking {
            a.notices(cluster.park())
            cluster.confirm()
            // The notice of the next parking is dropped; `b` answers an operator's action on it, and once that is
            // confirmed leaves the entry to the owner.
            b.notices(cluster.failAgain(), "c-1")
            cluster.confirm(listOf(b))
            a.publisher.resolvedAutomatic(cluster.end())
            a.ended.assert().containsExactly("park-2")
            ops.lists.assert().isFalse()
            cluster.settle()
            b.ended.assert().isEmpty()
        }

    @Test
    fun `a node that takes the partition back publishes a retry's resolution of a parking it has not listed`(): Unit =
        runBlocking {
            a.notices(cluster.park())
            cluster.confirm()
            b.takesOver()
            b.notices(cluster.failAgain())
            cluster.confirm(listOf(b))
            a.takesOver()
            b.publisher.scan()
            a.publisher.resolvedAutomatic(cluster.end())
            a.ended.assert().containsExactly("park-2")
            ops.lists.assert().isFalse()
            cluster.settle()
            b.ended.assert().isEmpty()
        }

    @Test
    fun `an unsent resolution outlives late notices of an earlier parking, confirmed or not`(): Unit = runBlocking {
        listOf(Duration.ZERO, LedgerPublisher.CONFIRM_DELAY).forEach { confirm ->
            val cluster = PublisherCluster(confirm)
            val a = cluster.a
            val first = cluster.park()
            a.notices(first)
            a.publisher.resolvedAutomatic(cluster.end())
            a.notices(cluster.park())
            cluster.sending = { Sending.LOST }
            a.publisher.resolvedAutomatic(cluster.end())
            cluster.sending = { Sending.DELIVERED }

            // Ops passes over a parking it saw resolved, though the second notice confirms it, and holds the later one.
            repeat(2) {
                a.notices(first)
                cluster.now += confirm.inWholeMilliseconds
            }
            cluster.ops.parkingId.assert().isEqualTo("park-2")
            cluster.ops.lists.assert().isTrue()
            cluster.settle()
            a.ended.assert().endsWith("park-2")
        }
    }

    @Test
    fun `a notice confirms no parking, as it may come after that one ended`(): Unit = runBlocking {
        val first = cluster.park()
        a.notices(first)
        a.publisher.resolvedAutomatic(cluster.end())
        a.notices(cluster.park())
        // A queued skip ends it, which nobody publishes; then two late notices of the first one, which ops passes over.
        cluster.end()
        a.notices(first)
        cluster.now += LedgerPublisher.CONFIRM_DELAY.inWholeMilliseconds
        a.notices(first)
        ops.parkingId.assert().isEqualTo("park-2")
        ops.lists.assert().isTrue()
        cluster.settle()
        a.ended.assert().contains("park-2")
    }

    @Test
    fun `a parking that landed though its send failed is ended after it left for later ones`(): Unit = runBlocking {
        a.notices(cluster.park("A"))
        sending(Sending.LANDED) { a.notices(cluster.failAgain("B")) }
        sending(Sending.LOST) { repeat(LedgerPublisher.MAX_TOLD - 1) { a.notices(cluster.failAgain("L$it")) } }
        ops.parkingId.assert().isEqualTo("B")

        a.publisher.resolvedAutomatic(cluster.end())
        a.ended.assert().hasSize(LedgerPublisher.MAX_TOLD).doesNotContain("B")
        ops.lists.assert().isTrue()
        cluster.settle()
        a.ended.assert().endsWith("B")
    }

    @Test
    fun `a parking that left for later ones and stands still is told of again, not ended`(): Unit = runBlocking {
        val earlier = listOf(cluster.park()) + List(LedgerPublisher.MAX_TOLD - 1) { cluster.failAgain() }
        val standing = cluster.failAgain("standing")
        b.takesOver()
        b.notices(standing)
        // Notices left behind on `a`, the one of the parking that stands the first of them.
        sending(Sending.LOST) { (listOf(standing) + earlier).forEach { a.notices(it) } }
        a.publisher.scan()
        a.ended.assert().doesNotContain("standing")
        ops.parkingId.assert().isEqualTo("standing")
        ops.lists.assert().isTrue()
        cluster.settle()
    }

    @Test
    fun `an action that ends one parking leaves another one of the entry tracked`(): Unit = runBlocking {
        a.notices(cluster.park("park-a"))
        a.notices(cluster.failAgain("park-b"))
        a.publisher.resolved(ID, REF, LedgerResolution.NOT_PARKED, "park-a", answering = "c-1")
        ops.parkingId.assert().isEqualTo("park-b")
        ops.lists.assert().isTrue()

        cluster.end()
        a.publisher.scan()
        a.ended.assert().containsExactly("park-a", "park-b")
        ops.lists.assert().isFalse()
    }

    @Test
    fun `each action's answer about a parking is a request of its own, the same until it is delivered`(): Unit =
        runBlocking {
            suspend fun answer() = listOf(null, "c-1", "c-2").forEach {
                a.publisher.resolved(ID, REF, LedgerResolution.NOT_PARKED, "park-a", answering = it)
            }
            sending(Sending.LOST) { answer() }
            val requests = a.sent.map { it.requestId }
            requests.distinct().assert().hasSize(3)
            sending(Sending.LANDED) { answer() }
            a.publisher.scan()
            a.sent.map { it.requestId }.assert().containsExactlyElementsOf(requests + requests + requests)

            // Delivered: ops took those, and would pass over them if the parking were open again.
            a.sent.clear()
            answer()
            a.sent.map { it.requestId }.distinct().assert().hasSize(3).doesNotContainAnyElementsOf(requests)
        }

    @Test
    fun `a parking that ends while another node confirms it stays told there, and is ended by the next scan`(): Unit =
        runBlocking {
            val first = cluster.park("A")
            cluster.nodes.forEach { it.notices(first) }
            cluster.now += LedgerPublisher.CONFIRM_DELAY.inWholeMilliseconds
            // `b` read the parking, and its confirmation is under way: on `a` a retry fails, which parks anew, and the
            // next one resolves that, so ops holds the later parking resolved when the confirmation arrives.
            cluster.sending = {
                cluster.sending = { Sending.DELIVERED }
                a.notices(cluster.failAgain("B"))
                a.publisher.resolvedAutomatic(cluster.end())
                ops.lists.assert().isFalse()
                Sending.DELIVERED
            }
            b.publisher.scan()
            ops.parkingId.assert().isEqualTo("A")
            ops.lists.assert().describedAs("the confirmation opened it again").isTrue()
            cluster.settle()
            b.ended.assert().containsExactly("A")
        }

    @Test
    fun `a parking ops remembers no longer as resolved is ended again after a late notice opened it`(): Unit =
        runBlocking {
            val first = cluster.park("A")
            // Ops hears of it as it was marked, so the first notice is a request it has not taken.
            cluster.mark(Recoverable.RECOVERABLE)
            a.publisher.scan()
            a.publisher.resolvedAutomatic(cluster.end())
            repeat(OpsModel.RESOLVED_IDS) {
                a.notices(cluster.park())
                a.publisher.resolvedAutomatic(cluster.end())
            }
            ops.lists.assert().isFalse()

            a.notices(first)
            ops.parkingId.assert().isEqualTo("A")
            ops.lists.assert().describedAs("the late notice opened it again").isTrue()
            cluster.settle()
            a.ended.assert().endsWith("A")
        }

    @Test
    fun `a late notice confirms no parking though a parking needs no confirmation`(): Unit = runBlocking {
        val cluster = PublisherCluster(Duration.ZERO)
        val a = cluster.a
        val first = cluster.park()
        a.notices(first)
        a.publisher.resolvedAutomatic(cluster.end())
        a.notices(cluster.park())
        // A queued skip ends it, which nobody publishes; then a late notice of the first one, which ops passes over.
        cluster.end()
        a.notices(first)
        cluster.ops.parkingId.assert().isEqualTo("park-2")
        cluster.ops.lists.assert().isTrue()
        cluster.settle()
        a.ended.assert().contains("park-2")
    }

    @Test
    fun `an answer whose send failed is kept beside the plain resolution of the same parking`(): Unit = runBlocking {
        sending(Sending.LOST) {
            a.publisher.resolved(ID, REF, LedgerResolution.RESOLVED, "park-a")
            a.publisher.resolved(ID, REF, LedgerResolution.SKIPPED, "park-a", answering = "c-1")
        }
        a.sent.clear()
        a.publisher.scan()
        a.sent.map { it.record["outcome"].asString() }.assert()
            .containsExactly(LedgerResolution.RESOLVED, LedgerResolution.SKIPPED)
        a.publisher.scan()
        a.sent.assert().hasSize(2)
    }

    @Test
    fun `an action's answer that failed to send outlives late notices of the parking it ended, sent or not`(): Unit =
        runBlocking {
            val entry = cluster.park("park-a")
            a.publisher.scan()
            cluster.end()
            sending(Sending.LOST) {
                a.publisher.resolved(ID, REF, LedgerResolution.SKIPPED, "park-a", answering = "c-1")
                a.notices(entry)
            }
            val answerRequestId = a.sent.firstNotNullOf { it.takeIf { !it.isParked } }.requestId
            a.sent.clear()
            a.notices(entry)
            a.sent.filterNot { it.isParked }.assert().isEmpty()

            repeat(2) { a.publisher.scan() }
            val resolved = a.sent.filterNot { it.isParked }.single()
            resolved.record["outcome"].asString().assert().isEqualTo(LedgerResolution.SKIPPED)
            resolved.parkingId.assert().isEqualTo("park-a")
            // Ops may have taken the first request, though its send failed, and would pass over it after the notices.
            resolved.requestId.assert().isNotEqualTo(answerRequestId)
            ops.lists.assert().isFalse()
        }

    @Test
    fun `the parkings remembered are bounded, the last one surely delivered always among them`(): Unit = runBlocking {
        a.notices(cluster.park("park-held"))
        sending(Sending.LOST) {
            repeat(LedgerPublisher.MAX_TOLD + 4) { a.notices(cluster.failAgain("park-lost-$it")) }
        }
        ops.parkingId.assert().isEqualTo("park-held")

        a.publisher.resolvedAutomatic(cluster.end())
        a.ended.assert().hasSize(LedgerPublisher.MAX_TOLD).contains("park-held", "park-lost-19")
            .doesNotContain("park-lost-0")
        ops.lists.assert().isFalse()
        // Those that left for a later one are ended too, by the next scan.
        a.publisher.scan()
        a.ended.assert().hasSize(LedgerPublisher.MAX_TOLD + 5).doesNotHaveDuplicates().contains("park-lost-0")
    }

    @Test
    fun `the set gives up the first parkings told, never the last delivered nor the one told now`() {
        val told = ToldParkings()
        told.add("delivered").assert().isEmpty()
        told.delivered("delivered", confirms = false)
        val evicted = (0 until LedgerPublisher.MAX_TOLD * 2).flatMap { told.add("failed-$it") }
        told.toList().assert().hasSize(LedgerPublisher.MAX_TOLD).startsWith("delivered")
            .endsWith("failed-${LedgerPublisher.MAX_TOLD * 2 - 1}")
        evicted.assert().containsExactlyElementsOf((0..LedgerPublisher.MAX_TOLD).map { "failed-$it" })
        told.confirmed.assert().isNull()

        told.add("later").assert().containsExactly("failed-${LedgerPublisher.MAX_TOLD + 1}")
        told.delivered("later", confirms = true)
        told.toList().assert().containsExactly("later")
        told.confirmed.assert().isEqualTo("later")
        // Another one told after it: ops may hold either.
        told.add("another")
        told.confirmed.assert().isNull()
        ("later" in told).assert().isTrue()
        told.remove("later")
        told.remove("another")
        told.isEmpty().assert().isTrue()
    }

    private companion object {
        /** Between two scans, in milliseconds: a confirmation is not due yet. */
        val SCAN_INTERVAL = LedgerPublishing.DEFAULT_INTERVAL.inWholeMilliseconds
    }
}
