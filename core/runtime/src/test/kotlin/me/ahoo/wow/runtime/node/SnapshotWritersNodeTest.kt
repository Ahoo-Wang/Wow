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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.runtime.snapshot.SnapshotOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.hours

/**
 * When a node records which snapshot tables its subscriptions write (#10376): as it joins, so not while it is on
 * standby, and also when it keeps no snapshot at all; and that nothing but the snapshot maintenance reads the record.
 */
class SnapshotWritersNodeTest : ServiceNodeFixtures() {
    private val stores = InMemoryBackends()
    private val account = AggregateType(BANK, "account")

    /** The maintenance runs only when a test drives it. */
    private val options = fastNodeOptions()
        .copyWith(snapshots = SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours))

    private val opened: ContextBackends get() = stores.backends(BANK)

    private fun of(name: String, backends: BackendFactory = stores) = node(name, backends = backends, options = options)

    private suspend fun recorded(): Map<String, Long> =
        opened.checkpoints.list(CheckpointGroup.of(LeaseGroup.of(NODE_SERVICE, "snapshot-stores:$BANK")))
            .associate { it.subscription to it.position }

    private suspend fun ServiceNode.deposits() {
        gateway.execute(deposit(id = "a-1")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    private suspend fun snapshotVersion(): Int? = opened.primarySnapshots!!.load(account.ref(TENANT, "a-1"))?.version

    @Test
    fun `a node on standby records no table until it is activated`(): Unit = runBlocking {
        val node = of("node-1")

        node.start(standby = true)
        recorded().assert().isEmpty()

        node.activate("operator", "cut-over")
        recorded().assert().isEqualTo(mapOf(TABLE to 1L, SCHEDULE to 1L))
    }

    @Test
    fun `a table that a node without snapshots left is filled again as a standby is activated`(): Unit = runBlocking {
        val first = of("node-1").also { it.start() }
        first.deposits()
        eventually { snapshotVersion() == 1 }
        first.stop()
        recorded().assert().isEqualTo(mapOf(TABLE to 1L, SCHEDULE to 1L))

        val standby = of("node-3").also { it.start(standby = true) }
        standby.context(BANK).subscriptions.subscriptionIds.none { it.name.startsWith("wow.snapshot:default#") }
            .assert().isTrue()
        val without = of("node-2", { stores.backends(it).copyWith(snapshots = null) }).also { it.start() }
        without.deposits()
        without.stop()
        recorded().assert().isEqualTo(mapOf(TABLE to 2L, SCHEDULE to 2L))
        // As the snapshot subscription of a release without the type leaves it: past what it passed over.
        val passed = (0 until opened.log.partitions).mapNotNull { partition ->
            opened.log.head(partition)?.let { Checkpoint.of("wow.snapshot", partition, it) }
        }
        opened.checkpoints.saveAll(CheckpointGroup.of(LeaseGroup.of(NODE_SERVICE, BANK)), passed)

        standby.activate("operator", "cut-over")

        val context = standby.context(BANK)
        context.subscriptions.subscriptionIds.assert().contains(SubscriptionId(BANK, "wow.snapshot:default#account@2"))
        recorded().assert().isEqualTo(mapOf(TABLE to 3L, SCHEDULE to 3L))
        val maintenance = checkNotNull(context.snapshotMaintenance)
        maintenance.rebuilding(account).assert().isTrue()
        eventually {
            maintenance.maintain()
            !maintenance.rebuilding(account)
        }
        snapshotVersion().assert().isEqualTo(2)
    }

    @Test
    fun `the record is no subscription left behind, and no checkpoint of the context's log`(): Unit = runBlocking {
        val node = of("node-1").also { it.start() }
        node.deposits()
        eventually { opened.checkpoints.services(BANK).isNotEmpty() }
        recorded().keys.assert().containsExactlyInAnyOrder(TABLE, SCHEDULE)

        node.subscriptionsView(NodeSample.EMPTY, maxParked = 10).orphans.assert().isEmpty()
        opened.checkpoints.list(CheckpointGroup.of(node.context(BANK).group)).map { it.subscription }.assert()
            .doesNotContain(TABLE, SCHEDULE)
        opened.checkpoints.services(BANK).assert().containsExactly(NODE_SERVICE)
    }

    private companion object {
        const val TABLE = "account/default"
        const val SCHEDULE = "schedule/default"
    }
}
