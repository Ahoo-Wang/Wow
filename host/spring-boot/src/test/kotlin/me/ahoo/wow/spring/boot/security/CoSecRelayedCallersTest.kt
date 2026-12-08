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

package me.ahoo.wow.spring.boot.security

import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.cosec.CoSecCommandAuthorizer
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.wait.SignalSender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * #7739: a caller's request another service relays through the command topic of a service whose CoSec command
 * authorizer is on is authorized there as a caller a calling service vouches for, which CoSec cannot evaluate: it is
 * denied, whatever CoSec's policies would say of the caller, and CoSec's checker is not asked. In this module, which
 * has wow-cosec and the runtime's in-memory nodes, since wow-cosec's own tests may not depend on the runtime. Before #7739 the serving service's
 * authorizer was not asked and the request ran. The relaying service as itself is no caller's request: its relay runs.
 */
@OptIn(ExperimentalWowApi::class, InternalWowApi::class)
class CoSecRelayedCallersTest {
    data class OpenDrawer(val note: String)
    data class DrawerOpened(val note: String)
    class Drawer

    class Counter

    private val drawers = CopyOnWriteArrayList<String>()

    private val drawerModel: AggregateModel<Drawer> = aggregate<Drawer>(TILL, "drawer") {
        initial { Drawer() }
        decide<OpenDrawer>(Creation.ALLOWED) { _, body ->
            drawers += command.ref.id
            Decision.events(DrawerOpened(body.note))
        }
        evolve<DrawerOpened> { }
    }

    private val counterModel: AggregateModel<Counter> = aggregate<Counter>(FRONT, "counter") { initial { Counter() } }

    /** CoSec's checker, never asked about a vouched caller. */
    private val checker = mockk<AuthorizationChecker>()
    private val topics = InMemoryTopics(PARTITIONS).also { it.create("wow.$TILL.commands", PARTITIONS) }
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val signals = SignalSender { origin, signal, _ ->
        nodes.firstOrNull { it.node == origin.node }?.waits?.signal(signal)
    }

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    private suspend fun node(
        name: String,
        model: AggregateModel<*>,
        manifest: Manifest,
        admission: AdmissionPlugins,
        contracts: ContractDirectory,
    ): ServiceNode = ServiceNode(
        manifest.service!!.name,
        name,
        "$name.internal:9090",
        listOf(model),
        manifest,
        InMemoryBackends(PARTITIONS),
        channel,
        remoteSignals = signals,
        options = fastNodeOptions(),
        admission = admission,
        contracts = contracts,
        topics = SourceTopics(topics, producer = topics, intake = model.type.context == TILL),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
        it.start()
    }

    /** The till's service, whose CoSec command authorizer is on, and the front's, which relays to it. */
    private suspend fun front(): ServiceNode {
        val till = manifestOf(TILL_SERVICE, TILL, "drawer", listOf(OpenDrawer::class.java), DrawerOpened::class.java)
        node(
            "till-1",
            drawerModel,
            till,
            AdmissionPlugins(authorizer = CoSecCommandAuthorizer(checker)),
            ContractDirectory(till),
        )
        val front = manifestOf(FRONT_SERVICE, FRONT, "counter", emptyList(), null)
        val contract = ManifestFragment(
            "$TILL-api.jar",
            Manifest(till.format, null, till.contexts, till.errors, till.defs),
        )
        return node("front-1", counterModel, front, AdmissionPlugins(), ContractDirectory(front, listOf(contract)))
    }

    private fun open(caller: Caller, id: String) = ServerCommandRequest.of(
        OpenDrawer("float"),
        AggregateType(TILL, "drawer").ref("acme", id),
        caller = caller,
        wait = WaitPlan.COMMITTED.within(10.seconds),
    )

    @Test
    fun `a relayed caller's request is denied as a vouched caller, CoSec not asked, and the relaying service as itself runs`(): Unit =
        runBlocking {
            val front = front()
            val alice = Caller("acme", Scope("alice"), subject = "alice")
            val denied = front.gateway.execute(open(alice, "d-1"))
            denied.status.assert().describedAs(denied.toString()).isEqualTo(CommandResult.Status.REJECTED)
            denied.error!!.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            denied.error!!.message.assert()
                .startsWith("CoSec cannot authorize $TILL:OpenDrawer")
                .contains("the caller is one a calling service vouches for")
            coVerify(exactly = 0) { checker.check(any(), any<String>(), any<String>()) }
            val itself = front.gateway.execute(open(Caller.ofService(FRONT_SERVICE, "acme"), "d-2"))
            itself.status.assert().describedAs(itself.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            drawers.assert().containsExactly("d-2")
        }

    private companion object {
        const val PARTITIONS = 2
        const val TILL = "till"
        const val FRONT = "front"
        const val TILL_SERVICE = "till-service"
        const val FRONT_SERVICE = "front-service"

        /** The Manifest of [service]'s one [aggregate] of [context], its [commands] named by their classes. */
        fun manifestOf(
            service: String,
            context: String,
            aggregate: String,
            commands: List<Class<*>>,
            event: Class<*>?,
        ) = Manifest(
            service = ServiceInfo(service),
            contexts = listOf(
                ContextManifest(
                    context,
                    aggregates = listOf(
                        AggregateManifest(
                            aggregate,
                            state = StateManifest(Manifest.schemaRef("$context.$aggregate")),
                            commands = commands.map {
                                val schema = Manifest.schemaRef("$context.$aggregate.${it.simpleName}")
                                CommandManifest(it.simpleName, schema = schema, creation = Creation.ALLOWED)
                            } + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(context, aggregate, it) },
                            events = listOfNotNull(event).map {
                                EventManifest(
                                    it.simpleName,
                                    schema = Manifest.schemaRef("$context.$aggregate.${it.simpleName}")
                                )
                            },
                        ),
                    ),
                ),
            ),
            defs = buildMap {
                commands.forEach {
                    put("$context.$aggregate.${it.simpleName}", mapOf("type" to "object", CLASS_KEYWORD to it.name))
                }
                event?.let {
                    put("$context.$aggregate.${it.simpleName}", mapOf("type" to "object", CLASS_KEYWORD to it.name))
                }
            },
        )
    }
}
