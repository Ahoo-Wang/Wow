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
import me.ahoo.wow.spi.ledger.ParkedAggregate
import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Two nodes that publish one entry, in random sequences of what may happen to it, against ops as its own rules make it
 * ([OpsModel]): the entry parks, a retry of it fails and parks it anew, it is marked, resolved by a retry or an
 * operator, or by a skip the owner found queued, which nobody publishes; sends are lost, or land though they failed; a
 * resolution finds the publisher busy; the partition moves; clocks are minutes apart. Whatever the sequence:
 *
 * - once the ledger is empty and sends work again, ops lists nothing;
 * - ops never keeps the entry resolved while the ledger holds a parking whose confirmation was delivered.
 *
 * The two cases they cannot hold for are left out, as the operator's guide says: every node that told ops of a parking
 * dies before it told of its end; and, after a partition moved, the new owner ends a parking, by a queued skip or by a
 * retry, before a scan of its own listed that parking, which the node before told ops of and has forgotten since. So no
 * node dies here, and an end that names no parking to ops, a queued skip or a retry that fails and parks anew, is one of
 * a parking its owner told ops of since it took over, or no node did ([Run.mayEndUntold]). A retry that resolves the
 * entry names it: that may be the first a new owner tells, as a partition moves with no scan of either node.
 *
 * A failure names its seed and its steps: the same seed makes the same sequence.
 */
class LedgerPublisherModelTest {
    private enum class Step(val weight: Int) {
        PARK(18),
        FAIL_AGAIN(14),
        MARK(6),
        RESOLVE(10),
        RESOLVE_WHILE_BUSY(10),
        OPERATOR_RESOLVES(8),
        OPERATOR_IS_ANSWERED(4),
        QUEUED_SKIP(4),
        HAND_OVER(6),
        HAND_OVER_AND_BACK(6),
        LATE_NOTICE(8),
        CONFIRM(8),
        SCAN(8),
        SETTLE(8),
    }

    @Test
    fun `ops follows the ledger of two nodes, whatever happens to the entry, its sends and its owner`(): Unit =
        runBlocking {
            (1..RUNS).forEach { seed -> Run(seed, lateNotices = false).go() }
        }

    @Test
    fun `ops comes back to the ledger though notices of parkings long replaced arrive late`(): Unit = runBlocking {
        (1..RUNS).forEach { seed -> Run(seed, lateNotices = true).go() }
    }

    private class Run(private val seed: Int, private val lateNotices: Boolean) {
        private val random = Random(seed)
        private val cluster = PublisherCluster(skews = mapOf("a" to skew(), "b" to skew()))
        private val ops = cluster.ops
        private val parkings = ArrayList<ParkedAggregate>()
        private val trace = ArrayList<String>()

        /** What may happen in this run: some of the steps, so that rare ones follow each other often enough. */
        private val steps: List<Step> = Step.entries
            .filter { it == Step.PARK || it == Step.SETTLE || chance(50) }
            .flatMap { step -> List(step.weight) { step } }
        private var answers = 0

        private fun skew(): Long = random.nextLong(-MAX_SKEW, MAX_SKEW)

        private fun chance(percent: Int): Boolean = random.nextInt(100) < percent

        suspend fun go() {
            repeat(STEPS) {
                val failing = chance(40)
                cluster.sending = {
                    when {
                        !failing || chance(30) -> Sending.DELIVERED
                        chance(50) -> Sending.LANDED
                        else -> Sending.LOST
                    }
                }
                val step = steps[random.nextInt(steps.size)]
                take(step)
                trace += "$step${if (failing) " (sends fail)" else ""}: ledger ${cluster.standing()?.parkingId}, " +
                    "owner ${cluster.owner.name}, ops ${ops.parkingId}${if (ops.resolved) " resolved" else ""}"
                // A late notice may put an ended parking in the place of the standing one until the next scan.
                if (!lateNotices) assertStandingListed()
            }
            settle()
            if (cluster.standing() != null) {
                cluster.owner.publisher.resolvedAutomatic(cluster.end())
                settle()
            }
        }

        private val actions: Map<Step, suspend () -> Unit> = mapOf(
            Step.PARK to { if (cluster.standing() == null) parked(cluster.park()) },
            Step.FAIL_AGAIN to { if (mayEndUntold()) parked(cluster.failAgain()) },
            Step.MARK to { if (cluster.standing() != null) markRandom() },
            Step.RESOLVE to { if (cluster.standing() != null) cluster.owner.publisher.resolvedAutomatic(cluster.end()) },
            Step.RESOLVE_WHILE_BUSY to { if (cluster.standing() != null) resolveWhileBusy(cluster.owner) },
            Step.OPERATOR_RESOLVES to { if (cluster.standing() != null) operatorResolves(randomNode()) },
            Step.OPERATOR_IS_ANSWERED to { cluster.standing()?.let { randomNode().notices(it, "c-${++answers}") } },
            Step.QUEUED_SKIP to { if (mayEndUntold()) cluster.end() },
            Step.HAND_OVER to { other().takesOver() },
            Step.HAND_OVER_AND_BACK to { handOverAndBack(cluster.owner, other()) },
            Step.LATE_NOTICE to { if (lateNotices && parkings.isNotEmpty()) lateNotices(randomNode()) },
            // Of one node alone at times: the other's scans wait behind a send that stalls.
            Step.CONFIRM to { cluster.confirm(if (chance(50)) cluster.nodes else listOf(randomNode())) },
            Step.SCAN to { scanNode(randomNode()) },
            Step.SETTLE to { settle() },
        )

        private fun randomNode(): PublisherCluster.Node = cluster.nodes[random.nextInt(cluster.nodes.size)]

        /** The node that does not run the partition. */
        private fun other(): PublisherCluster.Node = cluster.nodes.first { it !== cluster.owner }

        private suspend fun take(step: Step) = actions.getValue(step)()

        private suspend fun markRandom() {
            cluster.mark(if (chance(50)) Recoverable.UNRECOVERABLE else Recoverable.RECOVERABLE)
        }

        private suspend fun resolveWhileBusy(owner: PublisherCluster.Node) {
            cluster.duringScan = {
                owner.publisher.resolvedAutomatic(cluster.end())
                if (chance(50)) parkings += cluster.park()
            }
            owner.publisher.scan()
        }

        private suspend fun operatorResolves(any: PublisherCluster.Node) {
            any.publisher.acting(ID, REF) {
                val parkingId = cluster.end().parkingId
                any.publisher.resolved(ID, REF, LedgerResolution.RETRIED, parkingId, "c-${++answers}")
            }
        }

        /** Whether the standing parking may end with nobody naming it to ops: its owner told of it, or no node did. */
        private suspend fun mayEndUntold(): Boolean {
            val standing = cluster.standing()?.parkingId ?: return false
            return cluster.owner.told == standing ||
                cluster.nodes.none { node -> node.sent.any { it.isParked && it.parkingId == standing } }
        }

        /**
         * The partition moves from [owner] to [other] for as long as a confirmation takes, and back, with no scan of
         * [owner] meanwhile: what it told ops last may be a parking long replaced.
         */
        private suspend fun handOverAndBack(owner: PublisherCluster.Node, other: PublisherCluster.Node) {
            if (chance(50)) cluster.confirm(listOf(owner))
            other.takesOver()
            scanNode(other)
            if (mayEndUntold()) parked(cluster.failAgain())
            cluster.confirm(listOf(other))
            owner.takesOver()
            if (chance(50)) scanNode(other)
        }

        /** The notices of some of the last parkings, left behind on [any], come in the order they parked. */
        private suspend fun lateNotices(any: PublisherCluster.Node) {
            val behind = parkings.takeLast(1 + random.nextInt(3))
            behind.take(1 + random.nextInt(behind.size)).forEach { any.notices(it) }
        }

        private suspend fun scanNode(any: PublisherCluster.Node) {
            cluster.now += SCAN_INTERVAL
            any.publisher.scan()
        }

        /** The aggregate parked as [entry]: its notice is published, or dropped, as behind a send that stalls. */
        private suspend fun parked(entry: ParkedAggregate) {
            parkings += entry
            if (chance(70)) cluster.owner.notices(entry)
        }

        /** Sends work and each node scans for a while: ops comes to what the ledger holds, a parking or nothing. */
        private suspend fun settle() {
            cluster.sending = { Sending.DELIVERED }
            val standing = cluster.standing()
            if (standing != null) {
                repeat(3) { cluster.confirm() }
                assertStandingListed()
                ops.parkingId.assert().describedAs(said("ops holds the parking")).isEqualTo(standing.parkingId)
                ops.lists.assert().describedAs(said("ops lists the parking")).isTrue()
                return
            }
            repeat(3) {
                cluster.now += SCAN_INTERVAL
                cluster.scan()
            }
            ops.lists.assert().describedAs(said("the ledger is empty: ops lists nothing")).isFalse()
        }

        private suspend fun assertStandingListed() {
            val standing = cluster.standing()?.parkingId ?: return
            if (standing in cluster.confirmed) {
                ops.resolved.assert().describedAs(said("ops holds no resolved entry while $standing stands")).isFalse()
            }
        }

        private fun said(what: String): String = "$what (seed $seed)\n${trace.joinToString("\n")}"
    }

    private companion object {
        /** Enough to meet the rare ways to lose an end these steps lead to: one run in a few hundred does. */
        const val RUNS = 2_000
        const val STEPS = 40
        val MAX_SKEW = 5.minutes.inWholeMilliseconds
        val SCAN_INTERVAL = 30.seconds.inWholeMilliseconds
    }
}
