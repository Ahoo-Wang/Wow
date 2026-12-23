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

package me.ahoo.wow.runtime.source

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An operator's action while a node is still joining a topic's lease group (#10316): the partitions the join has started
 * already run here, so the node acts on their parked aggregates at once, as it does once it has joined.
 */
class TopicJoinActionsTest : TopicSubscriptionsFixtures() {
    /** The leases, but for the one of [stuck], which is not answered until [answers]. */
    private inner class StuckLeases(private val stuck: Int) : LeaseStore by leases {
        val answers = CompletableDeferred<Unit>()

        override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
            if (partition == stuck) answers.await()
            return leases.acquire(group, partition, owner, ttl)
        }
    }

    private fun reading(leases: LeaseStore) = TopicSubscriptions(
        service = SERVICE,
        topic = ORDER_TOPIC,
        node = "node-1",
        addressOf = { "node-1.internal:9090" },
        source = topics,
        checkpoints = checkpoints,
        leases = leases,
        ledger = ledger,
        subscriptions = listOf(board),
        options = testOptions(),
        // The partitions a join has started read once it has run for the reconcile timeout.
        cluster = fastOptions(drainTimeout = 200.milliseconds, reconcileTimeout = 2.seconds),
    ).also { started += it }

    @Test
    fun `a partition the join has started is acted on here, though another's lease is not answered yet`(): Unit =
        runBlocking {
            val leases = StuckLeases((partitionOf("o-1") + 1) % PARTITIONS)
            val other = generateSequence(2) { it + 1 }.map { "o-$it" }.first { partitionOf(it) == partitionOf("o-1") }
            topics.publish(orderRecord("o-1", 1), orderRecord(other, 1))
            failing = "o-1" to 1
            val subscriptions = reading(leases)
            subscriptions.start()
            try {
                eventually { handled.versionsOf(other) == listOf(1) }
                eventually { ledger.parked(BOARD_ID, order("o-1")) != null }
                subscriptions.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.JOINING)

                subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.PARKED)
                // The node's operations too: retried here, not left as a request for a later scan.
                val operations = ParkedOps { listOf(ParkedOps.Scope.of(subscriptions, ParkedRetryOptions())) }
                operations.retry(BOARD_ID, order("o-1")).assert().isEqualTo(ParkedOps.Outcome.PARKED)
                operations.owns(BOARD_ID, order("o-1")).assert().isTrue()
                failing = null
                subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
                handled.versionsOf("o-1").assert().containsExactly(1)
                subscriptions.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.JOINING)
            } finally {
                leases.answers.complete(Unit)
            }
            subscriptions.awaitStarted()
            subscriptions.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.READING)
        }
}
