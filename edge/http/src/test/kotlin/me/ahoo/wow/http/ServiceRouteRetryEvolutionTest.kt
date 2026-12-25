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

package me.ahoo.wow.http

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.Alias
import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.admission.CommandInput
import me.ahoo.wow.runtime.admission.CommandTarget
import me.ahoo.wow.runtime.admission.CommandTransformer
import me.ahoo.wow.runtime.client.InProcessCommandClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * End-to-end rename stability for service-route retries (#11094): a call retried under the same `Wow-Request-Id`
 * after a command class is renamed with `@Alias`, moved to another package with `@Name`, or mounted and renamed
 * derives the same request id and returns the first commit as a duplicate without deciding again.
 */
class ServiceRouteRetryEvolutionTest {
    private object Release1 {
        data class PutItem(val sku: String)
        data class LegacyImport(val note: String)
    }

    private object Release2 {
        @Alias("PutItem")
        data class StoreItem(val sku: String)

        @Alias("PutItem", "StoreItem")
        data class RecordItem(val sku: String)

        @Name("PutItem")
        data class MovedPutItem(val sku: String)

        @Alias("LegacyImport")
        data class ModernImport(val note: String)
    }

    private class NodeCommands(private val of: () -> HttpNode) : CommandClient {
        private val client get() = InProcessCommandClient(of().gateway)
        override fun of(caller: Caller): CommandClient = client.of(caller)
        override suspend fun send(request: CommandRequest<*>): CommandResult = client.send(request)
        override suspend fun wait(request: CommandRequest<*>): CommandResult = client.wait(request)
        override fun stream(request: CommandRequest<*>): Flow<CommandResult> = client.stream(request)
    }

    private fun handler(name: String, handle: suspend (RouteCall, RouteRequest) -> Any?) = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = name
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any? = handle(call, request)
    }

    private inline fun <reified Decided : Any, reified Mounted : Any> modelOf(
        commands: MutableList<Command<*>>,
        decidedAliases: List<String> = emptyList(),
        mountedAliases: List<String> = emptyList(),
    ) = aggregate<Cart>(CONTEXT, "cart") {
        ownership(Ownership.OWNER)
        lifecycle(*cartLifecycle(Ownership.OWNER).mapNotNull(Lifecycle.COMMANDS::get).toTypedArray())
        initial { Cart() }
        decide<OpenCart>(Creation.REQUIRED) { _, body ->
            commands += command
            Decision.events(CartOpened(body.note))
        }
        decide<Decided>(Creation.ALLOWED) { _, _ ->
            commands += command
            Decision.events(ItemAdded("sku", 1))
        }
        decidedAliases.forEach { alias<Decided>("$CONTEXT.cart.$it") }
        mount<Mounted>()
        mountedAliases.forEach { alias<Mounted>("$CONTEXT.cart.$it") }
        evolve<CartOpened> { note = it.note }
        evolve<ItemAdded> { items += it.quantity }
    }

    private fun manifestOf(
        decidedName: String,
        decidedAliases: List<String> = emptyList(),
        mountedName: String,
        mountedAliases: List<String> = emptyList(),
    ): Manifest = Manifest(
        service = ServiceInfo("shop-service"),
        contexts = listOf(
            ContextManifest(
                name = CONTEXT,
                aggregates = listOf(
                    AggregateManifest(
                        name = "cart",
                        state = StateManifest(Manifest.schemaRef("Cart")),
                        ownership = Ownership.OWNER,
                        commands = listOf(
                            CommandManifest(
                                name = decidedName,
                                schema = Manifest.schemaRef(decidedName),
                                creation = Creation.ALLOWED,
                                routes = CommandRoutes.of(CONTEXT, "cart", decidedName, Creation.ALLOWED),
                                aliases = decidedAliases,
                            ),
                            CommandManifest(
                                name = "OpenCart",
                                schema = Manifest.schemaRef("OpenCart"),
                                creation = Creation.REQUIRED,
                                routes = CommandRoutes.of(CONTEXT, "cart", "OpenCart", Creation.REQUIRED),
                            ),
                            CommandManifest(
                                name = mountedName,
                                schema = Manifest.schemaRef(mountedName),
                                routes = CommandRoutes.of(CONTEXT, "cart", mountedName, Creation.NONE, true),
                                aliases = mountedAliases,
                                mounted = true,
                                transformsTo = listOf("$CONTEXT.cart.OpenCart"),
                            ),
                        ) + cartLifecycle(Ownership.OWNER).map { SystemCommands.lifecycle(CONTEXT, "cart", it) } +
                            SystemCommands.rebuild(CONTEXT, "cart"),
                        events = listOf("CartOpened", "ItemAdded").map {
                            EventManifest(it, schema = Manifest.schemaRef(it))
                        },
                    ),
                ),
                routes = listOf(
                    ServiceRouteManifest(name = "put", route = RouteManifest("POST", "/$CONTEXT/put/{id}")),
                    ServiceRouteManifest(name = "putTyped", route = RouteManifest("POST", "/$CONTEXT/put-typed/{id}")),
                    ServiceRouteManifest(name = "importCart", route = RouteManifest("POST", "/$CONTEXT/import/{id}")),
                    ServiceRouteManifest(name = "deleteCart", route = RouteManifest("POST", "/$CONTEXT/delete/{id}")),
                ),
            ),
        ),
        errors = FrameworkErrors.ALL,
        defs = listOf("Cart", "CartOpened", "ItemAdded").associateWith { mapOf("type" to "object") },
    )

    private inline fun <reified Decided : Any, reified Mounted : Any> nodeOf(
        log: InMemoryEventLog,
        decidedName: String,
        decidedAliases: List<String> = emptyList(),
        mountedName: String,
        mountedAliases: List<String> = emptyList(),
        noinline makeDecided: () -> Decided,
        noinline makeMounted: () -> Mounted,
    ): HttpNode {
        val transformer = object : CommandTransformer {
            override val input = CommandType(
                "$CONTEXT.cart.$mountedName",
                Mounted::class.java,
                mountedAliases.mapTo(LinkedHashSet()) { "$CONTEXT.cart.$it" },
            )

            override suspend fun transform(input: CommandInput): CommandTarget = CommandTarget(
                CommandType("$CONTEXT.cart.OpenCart", OpenCart::class.java),
                OpenCart("imported"),
                input.aggregateId,
                input.headers,
            )
        }
        lateinit var built: HttpNode
        built = HttpNode(
            manifest = manifestOf(decidedName, decidedAliases, mountedName, mountedAliases),
            log = log,
            cart = { recorded -> modelOf<Decided, Mounted>(recorded, decidedAliases, mountedAliases) },
            transformers = listOf(transformer),
            serviceRoutes = ServiceRoutes(
                handlers = listOf(
                    handler("put") { call, request ->
                        val id = request.path("id", String::class)
                        val result = call.commands.wait(makeDecided(), id)
                        mapOf("duplicate" to result.duplicate, "version" to result.version)
                    },
                    handler("putTyped") { call, request ->
                        val id = request.path("id", String::class)
                        val result = call.commands.wait(CommandRequest.of(makeDecided(), id, cartType))
                        mapOf("duplicate" to result.duplicate, "version" to result.version)
                    },
                    handler("importCart") { call, request ->
                        val id = request.path("id", String::class)
                        val result = call.commands.wait(makeMounted(), id)
                        mapOf("duplicate" to result.duplicate, "version" to result.version)
                    },
                    handler("deleteCart") { call, request ->
                        val id = request.path("id", String::class)
                        val result = call.commands.wait(CommandRequest.of(DeleteAggregate(), id, cartType))
                        mapOf("duplicate" to result.duplicate, "version" to result.version)
                    },
                ),
                commands = NodeCommands { built },
            ),
        )
        return built
    }

    private fun InMemoryEventLog.commits(cart: String): Int =
        runBlocking { read(cartType.ref(TENANT, cart), 1, Int.MAX_VALUE).toList() }.size

    private fun v1Node(log: InMemoryEventLog) = nodeOf(
        log = log,
        decidedName = "PutItem",
        mountedName = "LegacyImport",
        makeDecided = { Release1.PutItem("mug") },
        makeMounted = { Release1.LegacyImport("old") },
    )

    private fun v2Node(log: InMemoryEventLog) = nodeOf(
        log = log,
        decidedName = "StoreItem",
        decidedAliases = listOf("PutItem"),
        mountedName = "ModernImport",
        mountedAliases = listOf("LegacyImport"),
        makeDecided = { Release2.StoreItem("mug") },
        makeMounted = { Release2.ModernImport("new") },
    )

    private fun HttpNode.callRoute(path: String, requestId: String, duplicate: Boolean) {
        val response = post(path, null, headers = mapOf(WowHeaders.REQUEST_ID to requestId))
        response.status.assert().describedAs(response.body.toString()).isEqualTo(200)
        response.body!!["duplicate"].asBoolean().assert().isEqualTo(duplicate)
    }

    @Test
    fun `retrying a service route after renaming or moving a decided command returns the first commit as a duplicate`() {
        val log = InMemoryEventLog()
        val v1 = v1Node(log)
        val v2 = v2Node(log)
        val v3 = nodeOf(
            log = log,
            decidedName = "RecordItem",
            decidedAliases = listOf("PutItem", "StoreItem"),
            mountedName = "ModernImport",
            mountedAliases = listOf("LegacyImport"),
            makeDecided = { Release2.RecordItem("mug") },
            makeMounted = { Release2.ModernImport("new") },
        )
        val moved = nodeOf(
            log = log,
            decidedName = "PutItem",
            mountedName = "LegacyImport",
            makeDecided = { Release2.MovedPutItem("mug") },
            makeMounted = { Release1.LegacyImport("old") },
        )

        // Untyped send: renamed with alias, chained rename, and moved package all deduplicate against v1.
        v1.callRoute("/$CONTEXT/put/c-1", "r-untyped", duplicate = false)
        listOf(v2, v3, moved).forEach { it.callRoute("/$CONTEXT/put/c-1", "r-untyped", duplicate = true) }
        log.commits("c-1").assert().isEqualTo(1)

        // Explicit AggregateType send: renamed with alias deduplicates against v1.
        v1.callRoute("/$CONTEXT/put-typed/c-2", "r-typed", duplicate = false)
        v2.callRoute("/$CONTEXT/put-typed/c-2", "r-typed", duplicate = true)
        log.commits("c-2").assert().isEqualTo(1)
    }

    @Test
    fun `retrying a service route for a renamed mounted command or system command deduplicates against the first commit`() {
        val log = InMemoryEventLog()
        val v1 = v1Node(log)
        val v2 = v2Node(log)

        // Mounted command transformed into OpenCart: renamed with alias deduplicates against v1.
        v1.callRoute("/$CONTEXT/import/c-3", "r-mounted", duplicate = false)
        v2.callRoute("/$CONTEXT/import/c-3", "r-mounted", duplicate = true)
        log.commits("c-3").assert().isEqualTo(1)

        // System command (DeleteAggregate) retry across releases uses fixed system name and deduplicates.
        v1.callRoute("/$CONTEXT/put/c-4", "r-setup", duplicate = false)
        v1.callRoute("/$CONTEXT/delete/c-4", "r-delete", duplicate = false)
        v2.callRoute("/$CONTEXT/delete/c-4", "r-delete", duplicate = true)
        log.commits("c-4").assert().isEqualTo(2)
    }

    @Test
    fun `wowRoutes fails fast when ServiceRoutes has commands but no commandNames resolver is supplied`() {
        val node = HttpNode()
        assertThrows<IllegalStateException> {
            wowRoutes(
                node.manifest,
                node.gateway,
                routes = ServiceRoutes(commands = NodeCommands { node }),
            )
        }.message.assert().contains("commandNames")
    }
}
