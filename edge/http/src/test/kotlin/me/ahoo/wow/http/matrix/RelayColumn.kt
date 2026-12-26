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

package me.ahoo.wow.http.matrix

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.http.AddItem
import me.ahoo.wow.http.CONTEXT
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.cartModel
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.tenant.TenantPolicy
import java.util.concurrent.CopyOnWriteArrayList

/** The partitions of the cart's command topic, its log's too, as an intake reads them. */
private const val PARTITIONS = 2

/**
 * The sending service's own context. A gateway relays a peer context's command beside the commands of the contexts it
 * serves, and waits for it as they do, so the sender serves one: its desk takes no command of the matrix.
 */
private const val DESK = "desk"

class Desk

private val deskModel: AggregateModel<Desk> = aggregate<Desk>(DESK, "desk") { initial { Desk() } }

private val deskManifest = Manifest(
    service = ServiceInfo("desk-service"),
    contexts = listOf(
        ContextManifest(
            DESK,
            aggregates = listOf(
                AggregateManifest(
                    "desk",
                    state = StateManifest(Manifest.schemaRef("Desk")),
                    commands = Lifecycle.COMMANDS.keys.sorted().map { SystemCommands.lifecycle(DESK, "desk", it) },
                ),
            ),
        ),
    ),
)

/**
 * [case]'s command relayed through the command topic: the case's caller and target arrive at the gateway of a service
 * that knows the cart from its contract alone ([contractOf]), which admits the command and writes it to
 * `wow.shop.commands`; the cart's service, a node of the case's tenant policy and platform roles, takes it from its
 * intake and decides it, the caller held to those roles there (#7786).
 * The sending service has a policy of its own, which knows nothing of the cart's: it refuses only what no policy
 * changes (a subject the framework reserves), and the cart's service alone admits the caller's request by its own
 * tenant policy and reserved targets, which decides where the command lands (#7676, #7740).
 * Both nodes run over one [InMemoryTopics] and a loopback channel, each signalling the other's waits, and the answer is
 * what the cart's node recorded, or the refusal the sender's gateway answered.
 */
fun relayOf(case: EntryCase): EntryAnswer {
    val topics = InMemoryTopics(PARTITIONS).also { it.create("wow.$CONTEXT.commands", PARTITIONS) }
    val channel = LoopbackClusterChannel()
    val nodes = CopyOnWriteArrayList<ServiceNode>()
    val signals = SignalSender { origin, signal, _ ->
        nodes.firstOrNull { it.node == origin.node }?.waits?.signal(signal)
    }
    fun node(
        name: String,
        models: List<AggregateModel<*>>,
        manifest: Manifest,
        contracts: ContractDirectory,
        admission: AdmissionPlugins,
    ) =
        ServiceNode(
            manifest.service!!.name,
            name,
            "$name.internal:9090",
            models,
            manifest,
            InMemoryBackends(PARTITIONS),
            channel,
            remoteSignals = signals,
            options = fastNodeOptions(),
            admission = admission,
            contracts = contracts,
            topics = SourceTopics(topics, producer = topics, intake = models.any { it.type.context == CONTEXT }),
        ).also {
            nodes += it
            channel.bind(it.address, it.forwardHandler)
        }
    val recorded = CopyOnWriteArrayList<Command<*>>()
    val manifest = cartManifest(ownership = case.ownership, idSource = case.idSource)
    node(
        "shop-1",
        listOf(cartModel(recorded, ownership = case.ownership, idSource = case.idSource)),
        manifest,
        ContractDirectory(manifest),
        AdmissionPlugins(
            tenants = case.tenants,
            platformRoles = case.platformRoles,
            policies = writePoliciesOf(case.access),
        ),
    )
    val cart = contractOf(manifest)
    // The sending service's own policy, of its own types: it neither fixes the cart's tenant nor reserves the case's
    // targets, which are the cart's service's to decide (#7676), and declares none of its platform roles (#7786).
    val sender = node(
        "desk-1",
        listOf(deskModel),
        deskManifest,
        ContractDirectory(deskManifest, listOf(cart)),
        AdmissionPlugins(tenants = TenantPolicy.CALLERS),
    )
    // As the command route takes it: the tenant decided at admission, from the caller and the target.
    val request = ServerCommandRequest.of(
        CONTEXT,
        "cart",
        "AddItem",
        CommandBody.Value(AddItem("apple")),
        caller = case.sender,
        aggregateId = CART,
        targetScope = case.target,
    )
    return runBlocking {
        try {
            nodes.forEach { it.start() }
            val refused = sender.gateway.execute(request).error
            refused?.let { EntryAnswer.Refused(it.code, it.message) } ?: EntryAnswer.admitted(recorded.single())
        } finally {
            nodes.forEach { it.stop() }
        }
    }
}
