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

package me.ahoo.wow.spring.boot.transport

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.LogGroupBackends
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.node.AggregateProperties
import me.ahoo.wow.spring.boot.node.NodeIdentity
import me.ahoo.wow.spring.boot.store.HostBackends
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.ObjectProvider

/**
 * Unit coverage of [HostSinkCheckpoints]: default and named log groups, [ProvidedSinks.processorOf], nullable
 * [HostSinkCheckpoints.settingOf], and fail-loud errors when host beans/contexts are missing (#10433).
 */
class HostSinkCheckpointsTest {
    private val order = AggregateType("shop", "order")
    private val invoice = AggregateType("shop", "invoice")
    private val identity = NodeIdentity(
        service = "svc",
        node = "n1",
        address = null,
        host = "127.0.0.1",
        bindHost = "127.0.0.1",
    )

    private fun <T : Any> providerOf(value: T?): ObjectProvider<T> = mockk {
        every { ifAvailable } returns value
    }

    @Test
    fun `hasAdvanced inspects default and named log groups using per-subscription list`(): Unit = runBlocking {
        val defaultCheckpoints = InMemoryCheckpointStore()
        val namedCheckpoints = InMemoryCheckpointStore()
        val namedGroup = LogGroupBackends(
            store = "billing",
            types = setOf(invoice),
            log = InMemoryEventLog(partitions = 2),
            checkpoints = namedCheckpoints,
            ledger = InMemoryFailureLedger(),
        )
        val contextBackends = ContextBackends(
            log = InMemoryEventLog(partitions = 2),
            checkpoints = defaultCheckpoints,
            leases = InMemoryLeaseStore(),
            ledger = InMemoryFailureLedger(),
            groups = listOf(namedGroup),
        )
        val hostBackends = HostBackends("memory") { _, _ -> contextBackends }
        hostBackends.factory.backends("shop")

        val providedSinks = ProvidedSinks(
            opened = emptyList(),
            processors = mapOf((order to "clickhouse") to "wow.clickhouse-sink@2"),
        )
        val properties = WowProperties().apply {
            aggregates["shop.order"] = AggregateProperties().apply {
                sinks["clickhouse"] = linkedMapOf("history.enabled" to " false ", "blank.key" to "   ")
            }
            aggregates["shop.invoice"] = AggregateProperties().apply {
                sinks["clickhouse"] = linkedMapOf("history.enabled" to "true")
            }
        }
        val sinkCheckpoints = HostSinkCheckpoints(
            providerOf(hostBackends),
            providerOf(identity),
            providerOf(providedSinks),
            providerOf(properties),
        )

        // Default log group: 0 is not advanced, > 0 in any partition is advanced.
        val defaultCpGroup = CheckpointGroup.of(LeaseGroup.of("svc", "shop"))
        sinkCheckpoints.hasAdvanced(order, "wow.clickhouse-sink@2").assert().isFalse()
        defaultCheckpoints.saveAll(defaultCpGroup, listOf(Checkpoint("wow.clickhouse-sink@2.order", 0, 0L)))
        sinkCheckpoints.hasAdvanced(order, "wow.clickhouse-sink@2").assert().isFalse()
        defaultCheckpoints.saveAll(defaultCpGroup, listOf(Checkpoint("wow.clickhouse-sink@2.order", 1, 5L)))
        sinkCheckpoints.hasAdvanced(order, "wow.clickhouse-sink@2").assert().isTrue()

        // A named log group keeps its checkpoints in its own store, under the context alone: its store's name is not
        // part of the key, so a renamed store still reads them (#11118). The default store's are not the group's.
        val namedCpGroup = CheckpointGroup.of(LeaseGroup.of("svc", "shop"))
        defaultCheckpoints.saveAll(defaultCpGroup, listOf(Checkpoint("wow.clickhouse-sink@2.invoice", 0, 7L)))
        sinkCheckpoints.hasAdvanced(invoice, "wow.clickhouse-sink@2").assert().isFalse()
        namedCheckpoints.saveAll(namedCpGroup, listOf(Checkpoint("wow.clickhouse-sink@2.invoice", 0, 3L)))
        sinkCheckpoints.hasAdvanced(invoice, "wow.clickhouse-sink@2").assert().isTrue()

        // processorOf and settingOf (trimmed value / null when blank, unset key, unset sink type, or unset aggregate).
        sinkCheckpoints.processorOf(order, "clickhouse").assert().isEqualTo("wow.clickhouse-sink@2")
        sinkCheckpoints.processorOf(invoice, "clickhouse").assert().isNull()
        sinkCheckpoints.settingOf(order, "clickhouse", "history.enabled").assert().isEqualTo("false")
        sinkCheckpoints.settingOf(order, "clickhouse", "blank.key").assert().isNull()
        sinkCheckpoints.settingOf(order, "clickhouse", "missing.key").assert().isNull()
        sinkCheckpoints.settingOf(order, "elasticsearch", "history.enabled").assert().isNull()
        sinkCheckpoints.settingOf(invoice, "clickhouse", "history.enabled").assert().isEqualTo("true")
        sinkCheckpoints.settingOf(AggregateType("shop", "unset"), "clickhouse", "history.enabled").assert().isNull()
    }

    @Test
    fun `hasAdvanced still finds a named log group's checkpoints once its store is renamed`(): Unit = runBlocking {
        val checkpoints = InMemoryCheckpointStore()
        fun sinkCheckpointsOn(store: String): HostSinkCheckpoints {
            val group = LogGroupBackends(
                store = store,
                types = setOf(invoice),
                log = InMemoryEventLog(partitions = 2),
                checkpoints = checkpoints,
                ledger = InMemoryFailureLedger(),
            )
            val backends = ContextBackends(
                log = InMemoryEventLog(partitions = 2),
                checkpoints = InMemoryCheckpointStore(),
                leases = InMemoryLeaseStore(),
                ledger = InMemoryFailureLedger(),
                groups = listOf(group),
            )
            val host = HostBackends("memory") { _, _ -> backends }.also { it.factory.backends("shop") }
            return HostSinkCheckpoints(providerOf(host), providerOf(identity), providerOf(null), providerOf(null))
        }
        sinkCheckpointsOn("billing").hasAdvanced(invoice, "wow.clickhouse-sink@2").assert().isFalse()
        checkpoints.saveAll(
            CheckpointGroup.of(LeaseGroup.of("svc", "shop")),
            listOf(Checkpoint("wow.clickhouse-sink@2.invoice", 1, 4L)),
        )
        sinkCheckpointsOn("billing").hasAdvanced(invoice, "wow.clickhouse-sink@2").assert().isTrue()
        sinkCheckpointsOn("ledger").hasAdvanced(invoice, "wow.clickhouse-sink@2").assert().isTrue()
    }

    @Test
    fun `hasAdvanced fails loud when backends, identity, or context backends are missing`(): Unit = runBlocking {
        val emptyBackends = HostBackends("memory") { _, _ -> error("unused") }
        val noBackends = HostSinkCheckpoints(
            providerOf(null),
            providerOf(identity),
            providerOf(null),
            providerOf(null),
        )
        val noIdentity = HostSinkCheckpoints(
            providerOf(emptyBackends),
            providerOf(null),
            providerOf(null),
            providerOf(null),
        )
        val noContext = HostSinkCheckpoints(
            providerOf(emptyBackends),
            providerOf(identity),
            providerOf(null),
            providerOf(null),
        )

        assertThrows<IllegalStateException> { noBackends.hasAdvanced(order, "p") }
        assertThrows<IllegalStateException> { noIdentity.hasAdvanced(order, "p") }
        assertThrows<IllegalStateException> { noContext.hasAdvanced(order, "p") }
    }
}
