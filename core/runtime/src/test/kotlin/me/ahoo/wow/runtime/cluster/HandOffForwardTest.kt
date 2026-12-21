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

package me.ahoo.wow.runtime.cluster

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A command for a partition this node is handing off goes to the partition's owner under the members the routes
 * name (#9762): the bounded-load assignment of them all, this node among them while it stays a member, and without it
 * once it leaves. The other members' assignment alone names another node for some partitions on a join, which refuses
 * the forward as no owner.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The scheduler's time source times the leases.
class HandOffForwardTest {
    @ParameterizedTest(name = "{0} partitions, {1} members, one joins")
    @CsvSource("16, 4", "64, 4", "64, 2")
    fun `a node that stays forwards a partition a joining member takes to that member`(
        partitions: Int,
        before: Int,
    ): Unit = runTest(timeout = 1.minutes) {
        val nodes = (1..before).map { "node-$it" }
        val joiner = "node-${before + 1}"
        val after = nodes + joiner
        // A partition a staying node hands off, whose owner the other members' assignment alone does not name.
        val (staying, partition) = nodes.flatMap { node ->
            Hrw.partitionsOf(node, nodes, partitions).map { node to it }
        }.first { (node, partition) ->
            Hrw.owner(partition, after, partitions) != node &&
                Hrw.owner(partition, after - node, partitions) != Hrw.owner(partition, after, partitions)
        }
        val owner = Hrw.owner(partition, after, partitions)
        val store = InMemoryLeaseStore(virtualClock())
        val ownerships = nodes.associateWith { ownership(it, store, partitions) }
        val joining = ownership(joiner, store, partitions)
        val running = CompletableDeferred<Unit>()
        try {
            ownerships.values.forEach { it.start() }
            delay(5.seconds)
            val handing = ownerships.getValue(staying)
            handing.accepts(partition).assert().isTrue()
            // A command in flight holds the hand-off in its drain, the partition no longer accepted.
            backgroundScope.launch { handing.runIfAccepting(partition) { running.await() } }
            delay(100.milliseconds)
            joining.start()
            withTimeout(9.seconds) {
                while (handing.accepts(partition) || handing.routes.members.none { it.node == joiner }) {
                    delay(100.milliseconds)
                }
            }

            handing.forwardTarget(partition)?.node.assert().describedAs("partition $partition").isEqualTo(owner)
        } finally {
            running.complete(Unit)
            joining.stop()
            ownerships.values.forEach { it.stop() }
        }
    }

    @Test
    fun `a node its routes no longer name forwards a partition it hands off by the members they name`(): Unit =
        runTest(timeout = 1.minutes) {
            // Its own record lists the group, but the members leave it out (its heartbeats failed, and every node dropped
            // it): it is not counted back in, so the forward goes where they compute.
            val partitions = 16
            val nodes = (1..4).map { "node-$it" }
            val joiner = "node-5"
            val after = nodes + joiner
            val (staying, partition) = nodes.flatMap { node ->
                Hrw.partitionsOf(node, nodes, partitions).map { node to it }
            }.first { (node, partition) ->
                Hrw.owner(partition, after, partitions) != node &&
                    Hrw.owner(partition, after - node, partitions) != Hrw.owner(partition, after, partitions)
            }
            val store = InMemoryLeaseStore(virtualClock())
            // Once dropped, no node reads it among the members: the others compute without it, and so does it.
            var hidden = false
            val dropped = object : LeaseStore by store {
                override suspend fun members(service: String, membership: String): List<Member> =
                    store.members(service, membership).filter { !hidden || it.node != staying }
            }
            val ownerships = nodes.associateWith { ownership(it, dropped, partitions) }
            val joining = ownership(joiner, dropped, partitions)
            val running = CompletableDeferred<Unit>()
            try {
                ownerships.values.forEach { it.start() }
                delay(5.seconds)
                val handing = ownerships.getValue(staying)
                handing.accepts(partition).assert().isTrue()
                backgroundScope.launch { handing.runIfAccepting(partition) { running.await() } }
                delay(100.milliseconds)
                hidden = true
                joining.start()
                withTimeout(9.seconds) {
                    while (handing.accepts(partition) || handing.routes.members.none { it.node == joiner }) {
                        delay(100.milliseconds)
                    }
                }

                // The partition's owner, as every node computes it now, is pending it.
                val owner = Hrw.owner(partition, after - staying, partitions)
                (ownerships + (joiner to joining)).getValue(owner!!).pending(partition).assert().isTrue()
                handing.routes.members.map { it.node }.assert().doesNotContain(staying)
                handing.forwardTarget(partition)?.node.assert().describedAs("partition $partition")
                    .isEqualTo(owner)
            } finally {
                running.complete(Unit)
                joining.stop()
                ownerships.values.forEach { it.stop() }
            }
        }

    @ParameterizedTest(name = "{0} partitions, {1} members, one leaves")
    @CsvSource("16, 5", "64, 3")
    fun `a node that leaves forwards each partition to its owner among the others`(
        partitions: Int,
        before: Int,
    ): Unit = runTest(timeout = 1.minutes) {
        val nodes = (1..before).map { "node-$it" }
        val leaver = nodes.last()
        val partition = Hrw.partitionsOf(leaver, nodes, partitions).first()
        val owner = Hrw.owner(partition, nodes - leaver, partitions)
        val store = InMemoryLeaseStore(virtualClock())
        val ownerships = nodes.associateWith { ownership(it, store, partitions) }
        val running = CompletableDeferred<Unit>()
        try {
            ownerships.values.forEach { it.start() }
            delay(5.seconds)
            val leaving = ownerships.getValue(leaver)
            leaving.accepts(partition).assert().isTrue()
            backgroundScope.launch { leaving.runIfAccepting(partition) { running.await() } }
            delay(100.milliseconds)
            backgroundScope.launch { leaving.stop() }
            withTimeout(9.seconds) {
                while (leaving.accepts(partition)) {
                    delay(100.milliseconds)
                }
            }

            leaving.forwardTarget(partition)?.node.assert().describedAs("partition $partition").isEqualTo(owner)
        } finally {
            running.complete(Unit)
            ownerships.values.forEach { it.stop() }
        }
    }

    @Test
    fun `a partition handed off still forwards to its next owner until that owner acquires it`(): Unit =
        runTest(timeout = 1.minutes) {
            val partitions = 16
            val nodes = listOf("node-1", "node-2")
            val targetPartition = Hrw.partitionsOf("node-2", nodes, partitions).first()
            val store = InMemoryLeaseStore(virtualClock())
            val allowAcquire = CompletableDeferred<Unit>()
            val blocked = object : LeaseStore by store {
                override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
                    if (owner == "node-2" && partition == targetPartition) {
                        allowAcquire.await()
                    }
                    return store.acquire(group, partition, owner, ttl)
                }
            }
            val first = ownership("node-1", blocked, partitions)
            val second = ownership("node-2", blocked, partitions)
            try {
                first.start()
                delay(5.seconds)
                first.accepts(targetPartition).assert().isTrue()

                backgroundScope.launch { second.start() }
                withTimeout(15.seconds) {
                    while (first.accepts(targetPartition) ||
                        store.owners(GROUP).any { it.partition == targetPartition } ||
                        first.routes.members.none { it.node == "node-2" }
                    ) {
                        delay(100.milliseconds)
                    }
                }
                first.refreshRoutes()
                first.routes.owners[targetPartition].assert().isNull()
                second.pending(targetPartition).assert().isTrue()
                first.forwardTarget(targetPartition)?.node.assert()
                    .describedAs("partition $targetPartition").isEqualTo("node-2")

                allowAcquire.complete(Unit)
                withTimeout(15.seconds) {
                    while (!second.accepts(targetPartition)) {
                        delay(100.milliseconds)
                    }
                }
                first.refreshRoutes()
                first.routes.owners[targetPartition]?.node.assert().isEqualTo("node-2")
                first.forwardTarget(targetPartition)?.node.assert().isEqualTo("node-2")
            } finally {
                allowAcquire.complete(Unit)
                second.stop()
                first.stop()
            }
        }

    private fun TestScope.ownership(node: String, leases: LeaseStore, partitions: Int) = PartitionOwnership(
        GROUP,
        node,
        { "$node.internal:7070" },
        partitions,
        leases,
        context = StandardTestDispatcher(testScheduler),
        timeSource = testScheduler.timeSource,
    )

    /** The store's clock follows the test's virtual time. */
    private fun TestScope.virtualClock(): Clock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = Instant.ofEpochMilli(testScheduler.currentTime)
    }

    private companion object {
        val GROUP = LeaseGroup("hand-off-service", "hand-off")
    }
}
