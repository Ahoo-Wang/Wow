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

package me.ahoo.wow.runtime.command

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.intakeGroup
import me.ahoo.wow.runtime.cluster.topicGroup
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.FailureClassifier
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.TopicAdmin
import me.ahoo.wow.spi.transport.TopicProducer
import org.junit.jupiter.api.AfterEach
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A stock service and a sales service whose saga reserves stock, over [InMemoryTopics] and a loopback channel, the
 * receipts' rejections and cancellations recorded: what the command intake's tests share, each test with its own.
 */
abstract class CommandIntakeFixtures {
    protected val topics = InMemoryTopics(PARTITIONS).also { it.create(COMMANDS, PARTITIONS) }
    protected val channel = LoopbackClusterChannel()
    protected val nodes = CopyOnWriteArrayList<ServiceNode>()
    protected val stock = StockItems()
    protected val stockBackends = InMemoryBackends(PARTITIONS)
    protected open val salesBackends = InMemoryBackends(PARTITIONS)
    protected val cancelled = CopyOnWriteArrayList<String>()
    protected val rejections = CopyOnWriteArrayList<CommandReceipt.Rejected<*>>()

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    protected fun stockNode(
        name: String = "stock-1",
        producer: TopicProducer = topics,
        backends: BackendFactory = stockBackends,
        options: ServiceNodeOptions = fastNodeOptions(),
        observer: Observer = Observer.NONE,
        models: List<AggregateModel<*>> = listOf(stock.model),
        manifest: Manifest = stockManifest(),
        admin: TopicAdmin? = null,
        intake: Boolean = true,
        failureClassifiers: List<FailureClassifier> = emptyList(),
        source: PartitionedSource = topics,
        admission: AdmissionPlugins = AdmissionPlugins(),
    ): ServiceNode = ServiceNode(
        STOCK_SERVICE,
        name,
        "$name.internal:9090",
        models,
        manifest,
        backends,
        channel,
        options = options,
        observer = observer,
        contracts = ContractDirectory(manifest),
        admission = admission,
        topics = SourceTopics(source, PREFIX, producer, intake = intake, admin = admin),
        failureClassifiers = failureClassifiers,
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    protected fun salesNode(
        peer: ManifestFragment = peer(stockManifest()),
        saga: ProcessorBinding<*> = orderSaga(rejections),
        order: AggregateModel<OrderState> = orderModel(cancelled),
    ): ServiceNode = ServiceNode(
        SALES_SERVICE,
        "sales-1",
        "sales-1.internal:9090",
        listOf(order),
        salesManifest(),
        salesBackends,
        channel,
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(SALES to listOf(saga))),
        contracts = ContractDirectory(salesManifest(), listOf(peer)),
        topics = SourceTopics(topics, PREFIX, topics),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    protected suspend fun ServiceNode.place(
        id: String,
        quantity: Int,
        headers: Map<String, String> = emptyMap(),
    ): CommandResult {
        val context = context(SALES)
        return context.coordinator.execute(
            context.models.first(),
            Command(
                "place-$id",
                "place-$id",
                ORDER.ref(TENANT, id),
                PlaceOrder(quantity),
                headers = headers,
                wait = WaitPlan.COMMITTED,
            ),
        )
    }

    protected val sender = CommandSender(ContractDirectory(stockManifest()), SourceTopics(topics, PREFIX, topics))

    protected suspend fun reserve(id: String, quantity: Int, item: String = "i-1"): Command<Reserve> =
        Command(id, "r-$id", ITEM.ref(TENANT, item), Reserve(quantity)).also { sender.send(it) }

    protected suspend fun checkpoint(node: ServiceNode, ref: AggregateRef): Long =
        stockBackends.backends(STOCK).checkpoints.loadCheckpoint(
            CheckpointGroup.of(node.context(STOCK).group.let { intakeGroup(it.service, it.name) }),
            CommandIntake.NAME,
            Partitioner.partitionOf(ref, PARTITIONS),
        )?.position ?: 0L

    protected companion object {
        const val PARTITIONS = 4
        const val COMMANDS = PREFIX + "wow.stock.commands"
        const val RECEIPTS = PREFIX + "wow.sales.receipts"

        /** The stock context's command intake, which parks the commands it cannot execute. */
        val INTAKE = SubscriptionId(STOCK, CommandIntake.NAME)
    }
}

/**
 * Waits until the receipts subscription of [context] in [service] has read every receipt on [topic]: a receipt handled
 * twice would have been by then. Its checkpoint in each partition, in [checkpoints], is the offset to read next, since
 * a receipt's position is its offset + 1, so all are read when the checkpoints add up to the topic's message count.
 */
internal suspend fun receiptsRead(
    topics: InMemoryTopics,
    topic: String,
    checkpoints: CheckpointStore,
    service: String,
    context: String,
) {
    val group = CheckpointGroup.of(topicGroup(service, topic))
    eventually {
        topics.partitions(topic).sumOf { checkpoints.loadCheckpoint(group, Receipts.nameOf(context), it)?.position ?: 0L } ==
            topics.messages(topic).size.toLong()
    }
}
