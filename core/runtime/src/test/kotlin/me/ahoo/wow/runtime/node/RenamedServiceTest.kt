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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.runtime.cluster.intakeGroup
import me.ahoo.wow.runtime.cluster.topicGroup
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.ImportCutover
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Refuses to start (or activate from standby) a service under a new name over stores that already hold checkpoints for
 * the same log group under another service name (#10697).
 */
class RenamedServiceTest : ServiceNodeFixtures() {
    @Test
    fun `a service restarted under a new name over the same stores is refused, naming the group and both services`():
        Unit = runBlocking {
        val backends = InMemoryBackends(partitions = 4)
        val original = node("node-old", BANK, service = ORDERING, backends = backends)
        original.start()
        val result = original.gateway.execute(deposit(BANK, id = "a-1", wait = WaitPlan.SNAPSHOT))
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        original.stop()

        val renamed = node("node-new", BANK, service = ORDERS, backends = backends)
        val failure = assertThrows<IllegalStateException> { renamed.start() }

        failure.message.assert()
            .contains("$ORDERS/$BANK")
            .contains(ORDERING)
            .contains(ORDERS)
            .contains("wow.service")
            .contains("spring.application.name")
            .contains("wow { service }")
            // The default log group is stored as it is shown: named once.
            .doesNotContain("stored as")
        renamed.state.assert().isEqualTo(ServiceNode.State.STOPPED)

        val store = backends.opened.getValue(BANK)
        store.leases.members(ORDERS).assert().isEmpty()
        store.leases.owners(LeaseGroup.of(ORDERS, BANK)).assert().isEmpty()
        store.checkpoints.list(CheckpointGroup.of(LeaseGroup.of(ORDERS, BANK))).assert().isEmpty()

        // Starting again under the original name succeeds cleanly.
        val restored = node("node-restored", BANK, service = ORDERING, backends = backends)
        restored.start()
        restored.isReady.assert().isTrue()
    }

    @Test
    fun `a standby node under a new name refuses on activation and stops cleanly`(): Unit = runBlocking {
        val backends = InMemoryBackends(partitions = 4)
        val original = node("node-old", BANK, service = ORDERING, backends = backends)
        original.start()
        original.stop()

        val standby = node("node-standby", BANK, service = ORDERS, backends = backends)
        standby.start(standby = true)
        standby.standby.assert().isTrue()

        val failure = assertThrows<IllegalStateException> { standby.activate("operator", "cut-over") }
        failure.message.assert().contains("$ORDERS/$BANK").contains(ORDERING).contains(ORDERS)
        standby.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        standby.standby.assert().isTrue()

        val store = backends.opened.getValue(BANK)
        store.leases.members(ORDERS).assert().isEmpty()
        store.leases.owners(LeaseGroup.of(ORDERS, BANK)).assert().isEmpty()
        store.checkpoints.list(CheckpointGroup.of(LeaseGroup.of(ORDERS, BANK))).assert().isEmpty()
    }

    @Test
    fun `a service with checkpoints of its own starts beside another service's checkpoints`(): Unit = runBlocking {
        // Case 1: own checkpoint at position 0.
        val zeroBackends = InMemoryBackends(partitions = 4)
        val zeroCheckpoints = zeroBackends.backends(BANK).checkpoints
        zeroCheckpoints.saveAll(CheckpointGroup.of(LeaseGroup.of(ORDERING, BANK)), listOf(Checkpoint.of("sub", 0, 5)))
        zeroCheckpoints.saveAll(CheckpointGroup.of(LeaseGroup.of(ORDERS, BANK)), listOf(Checkpoint.of("sub", 0, 0)))

        val withZero = node("node-zero", BANK, service = ORDERS, backends = zeroBackends)
        withZero.start()
        withZero.isReady.assert().isTrue()
        withZero.stop()

        // Case 2: only an orphan (no longer registered) subscription checkpoint of its own.
        val orphanBackends = InMemoryBackends(partitions = 4)
        val orphanCheckpoints = orphanBackends.backends(BANK).checkpoints
        orphanCheckpoints.saveAll(CheckpointGroup.of(LeaseGroup.of(ORDERING, BANK)), listOf(Checkpoint.of("sub", 0, 5)))
        orphanCheckpoints.saveAll(
            CheckpointGroup.of(LeaseGroup.of(ORDERS, BANK)),
            listOf(Checkpoint.of("OldProjection.onDeposited", 0, 0)),
        )

        val withOrphan = node("node-orphan", BANK, service = ORDERS, backends = orphanBackends)
        withOrphan.start()
        withOrphan.isReady.assert().isTrue()
    }

    @Test
    fun `another service's topic, intake, or import cutover checkpoints do not refuse a new service's log group`():
        Unit = runBlocking {
        val backends = InMemoryBackends(partitions = 4)
        val checkpoints = backends.backends(BANK).checkpoints
        checkpoints.saveAll(
            CheckpointGroup.of(topicGroup(ORDERING, "wow.$BANK.account.state")),
            listOf(Checkpoint.of("sub", 0, 1)),
        )
        checkpoints.saveAll(
            CheckpointGroup.of(intakeGroup(ORDERING, BANK)),
            listOf(Checkpoint.of("wow.commands", 0, 1)),
        )
        checkpoints.saveAll(
            CheckpointGroup.of(ImportCutover.groupOf(BANK)),
            listOf(Checkpoint.of(ImportCutover.SUBSCRIPTION, 0, 1)),
        )

        val started = node("node-new", BANK, service = ORDERS, backends = backends)
        started.start()
        started.isReady.assert().isTrue()
    }

    @Test
    fun `a refusal on a second context leaves the first context unjoined`(): Unit = runBlocking {
        val backends = InMemoryBackends(partitions = 4)
        backends.backends(LEDGER).checkpoints.saveAll(
            CheckpointGroup.of(LeaseGroup.of(ORDERING, LEDGER)),
            listOf(Checkpoint.of("sub", 0, 1)),
        )

        val refused = node("node-multi", BANK, LEDGER, service = ORDERS, backends = backends)
        assertThrows<IllegalStateException> { refused.start() }
            .message.assert().contains("$ORDERS/$LEDGER").contains(ORDERING)
        refused.state.assert().isEqualTo(ServiceNode.State.STOPPED)

        backends.opened.getValue(BANK).leases.members(ORDERS).assert().isEmpty()
        backends.opened.getValue(BANK).leases.owners(LeaseGroup.of(ORDERS, BANK)).assert().isEmpty()
        backends.opened.getValue(LEDGER).leases.members(ORDERS).assert().isEmpty()
        backends.opened.getValue(LEDGER).leases.owners(LeaseGroup.of(ORDERS, LEDGER)).assert().isEmpty()
    }

    @Test
    fun `multiple services holding checkpoints under the group name are listed in sorted order`(): Unit = runBlocking {
        val backends = InMemoryBackends(partitions = 4)
        val checkpoints = backends.backends(BANK).checkpoints
        checkpoints.saveAll(CheckpointGroup.of(LeaseGroup.of("zeta", BANK)), listOf(Checkpoint.of("sub", 0, 1)))
        checkpoints.saveAll(CheckpointGroup.of(LeaseGroup.of("alpha", BANK)), listOf(Checkpoint.of("sub", 0, 2)))

        val refused = node("node-orders", BANK, service = ORDERS, backends = backends)
        assertThrows<IllegalStateException> { refused.start() }
            .message.assert().contains("alpha, zeta")
    }

    @Test
    fun `a start whose own service appears in services after list returned empty is allowed`(): Unit = runBlocking {
        val backing = InMemoryBackends(partitions = 4)
        val checkpoints = backing.backends(BANK).checkpoints
        checkpoints.saveAll(CheckpointGroup.of(LeaseGroup.of(ORDERING, BANK)), listOf(Checkpoint.of("sub", 0, 1)))
        // Simulates a peer node of the same service storing its first checkpoint between list() and services().
        val racingCheckpoints = object : CheckpointStore by checkpoints {
            override suspend fun services(group: String): Set<String> = checkpoints.services(group) + ORDERS
        }
        val backends = BackendFactory { context ->
            backing.backends(context).copyWith(checkpoints = racingCheckpoints)
        }

        val started = node("node-racing", BANK, service = ORDERS, backends = backends)
        started.start()
        started.isReady.assert().isTrue()
    }

    private companion object {
        const val ORDERING = "ordering"
        const val ORDERS = "orders"
    }
}
