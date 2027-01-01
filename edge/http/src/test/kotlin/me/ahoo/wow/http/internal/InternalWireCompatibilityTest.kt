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

package me.ahoo.wow.http.internal

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.CONTEXT
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.HttpNode
import me.ahoo.wow.http.QueryNode
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.callRoutes
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.cartModel
import me.ahoo.wow.http.headerCallers
import me.ahoo.wow.http.peerReadRoutes
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.wowRoutes
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.cluster.ClusterChannelException
import me.ahoo.wow.runtime.cluster.ClusterChannelHandler
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ClusterMembers
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.cluster.ForwardCommand
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.ParkedNotification
import me.ahoo.wow.runtime.cluster.SourceConflict
import me.ahoo.wow.runtime.wait.OriginResolver
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.reactive.function.server.coRouter
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Internal port, call routes, peer reads and HTTP problem compatibility across adjacent minors (#8637):
 * - Golden raw-JSON shapes for `GET /wow/internal/members`, `GET /wow/node/standby`, `POST /wow/node/activate`.
 * - Unknown `Wow-` headers accepted on the internal port, call routes and peer read routes (while unknown `Wow-Reveal`
 *   value fails closed with 400).
 * - M2: unknown [CommandResult.Status] with no error answered as `wow.command.unknown` (as `HttpCommandClient` does),
 *   both from a forward reply and from a wait signal.
 * - T1: unknown framework code answered 500 with `retry: none`.
 * - T3: HTTP 404 from an unknown internal route — forward fails with `unsent = true` (sender runs locally), signal is
 *   dropped without retry, and members lookup moves to the next seed.
 */
class InternalWireCompatibilityTest {
    private val client = InternalHttp.client()

    // --- 1. Golden raw-JSON shape tests for the three internal routes + unknown Wow- headers ---

    private fun standbyControl(): StandbyControl {
        var isStandby = true
        var activatedBy: String? = null
        var activatedReason: String? = null
        return object : StandbyControl {
            override fun status() = StandbyControl.Status(
                node = "bank-1",
                standby = isStandby,
                activatedAt = if (isStandby) null else 1760950800000L,
                activatedBy = activatedBy,
                reason = activatedReason,
            )

            override suspend fun activate(by: String, reason: String?): StandbyControl.Status {
                isStandby = false
                activatedBy = by
                activatedReason = reason
                return status()
            }
        }
    }

    private fun testInternalRoutes(standby: StandbyControl = standbyControl()) = internalRoutes(
        forward = ClusterChannelHandler { ForwardReply(result = committed(it.command.id)) },
        signals = {},
        service = SERVICE,
        standby = standby,
        members = {
            ClusterMembers(
                service = SERVICE,
                members = listOf(ClusterMembers.NodeEndpoint("bank-1", "10.0.0.1:9090")),
            )
        },
    )

    @Test
    fun `members, forward and signals internal routes write pinned JSON shapes and accept unknown Wow- headers`() {
        InternalServer(testInternalRoutes()).use { server ->
            val membersResp = client.send(
                HttpRequest.newBuilder(InternalHttp.uri(server.address, InternalHttp.MEMBERS_PATH))
                    .header(WowHeaders.SERVICE, OTHER)
                    .header("Wow-Future-Header", "10.1")
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            membersResp.statusCode().assert().isEqualTo(200)
            val membersTree = HttpJson.mapper.readTree(membersResp.body())
            membersTree.propertyNames().toSet().assert().containsExactlyInAnyOrder("format", "service", "members")
            membersTree["format"].asInt().assert().isEqualTo(1)
            membersTree["service"].asString().assert().isEqualTo(SERVICE)
            membersTree["members"].size().assert().isEqualTo(1)
            membersTree["members"][0].propertyNames().toSet().assert().containsExactlyInAnyOrder("node", "address")
            membersTree["members"][0]["node"].asString().assert().isEqualTo("bank-1")
            membersTree["members"][0]["address"].asString().assert().isEqualTo("10.0.0.1:9090")

            val forwardResp = client.send(
                HttpRequest.newBuilder(InternalHttp.uri(server.address, InternalHttp.FORWARD_PATH))
                    .header(WowHeaders.SERVICE, SERVICE)
                    .header("Wow-Future-Header", "10.1")
                    .header("Content-Type", InternalHttp.JSON)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(ClusterCodec.encode(forwardCommand("c-hdr"))))
                    .build(),
                HttpResponse.BodyHandlers.ofByteArray(),
            )
            forwardResp.statusCode().assert().isEqualTo(200)
            ClusterCodec.decodeReply(forwardResp.body()).result!!.commandId.assert().isEqualTo("c-hdr")

            val signalResp = client.send(
                HttpRequest.newBuilder(InternalHttp.uri(server.address, InternalHttp.SIGNALS_PATH))
                    .header(WowHeaders.SERVICE, OTHER)
                    .header("Wow-Future-Header", "10.1")
                    .header("Content-Type", InternalHttp.JSON)
                    .POST(
                        HttpRequest.BodyPublishers.ofByteArray(
                            ClusterCodec.encode(WaitSignal(waitId = "w-hdr", result = committed("c-hdr"))),
                        ),
                    )
                    .build(),
                HttpResponse.BodyHandlers.discarding(),
            )
            signalResp.statusCode().assert().isEqualTo(204)
        }
    }

    @Test
    fun `parked internal route accepts pinned JSON shape and unknown Wow- headers`() {
        InternalServer(testInternalRoutes()).use { server ->
            val notification = ParkedNotification(
                subscription = SubscriptionId("bank", "AccountSaga.onDeposited"),
                ref = AggregateType("bank", "account").ref(TENANT, "acc-1"),
                partition = 0,
            )
            val tree = HttpJson.mapper.readTree(ClusterCodec.encode(notification))
            tree.propertyNames().toSet().assert().containsExactlyInAnyOrder(
                "format",
                "subscription",
                "ref",
                "partition",
            )
            val parkedResp = client.send(
                HttpRequest.newBuilder(InternalHttp.uri(server.address, InternalHttp.PARKED_PATH))
                    .header(WowHeaders.SERVICE, SERVICE)
                    .header("Wow-Future-Header", "10.1")
                    .header("Content-Type", InternalHttp.JSON)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(ClusterCodec.encode(notification)))
                    .build(),
                HttpResponse.BodyHandlers.discarding(),
            )
            parkedResp.statusCode().assert().isEqualTo(204)
        }
    }

    @Test
    fun `standby and activate internal routes write pinned JSON shapes and ignore unknown headers and extra request members`() {
        InternalServer(testInternalRoutes()).use { server ->
            val standbyResp = client.send(
                HttpRequest.newBuilder(InternalHttp.uri(server.address, InternalHttp.STANDBY_PATH))
                    .header(WowHeaders.SERVICE, SERVICE)
                    .header("Wow-Future-Header", "10.1")
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            standbyResp.statusCode().assert().isEqualTo(200)
            val standbyTree = HttpJson.mapper.readTree(standbyResp.body())
            standbyTree.propertyNames().toSet().assert()
                .containsExactlyInAnyOrder("node", "standby", "activatedAt", "activatedBy", "reason")
            standbyTree["node"].asString().assert().isEqualTo("bank-1")
            standbyTree["standby"].asBoolean().assert().isTrue()
            standbyTree["activatedAt"].isNull.assert().isTrue()
            standbyTree["activatedBy"].isNull.assert().isTrue()
            standbyTree["reason"].isNull.assert().isTrue()

            val activateResp = client.send(
                HttpRequest.newBuilder(InternalHttp.uri(server.address, InternalHttp.ACTIVATE_PATH))
                    .header(WowHeaders.SERVICE, SERVICE)
                    .header("Wow-Future-Header", "10.1")
                    .header("Content-Type", InternalHttp.JSON)
                    .POST(
                        HttpRequest.BodyPublishers.ofString("""{"by":"op-1","reason":"cut-over","futureFlag":true}""")
                    )
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            activateResp.statusCode().assert().isEqualTo(200)
            val activeTree = HttpJson.mapper.readTree(activateResp.body())
            activeTree.propertyNames().toSet().assert()
                .containsExactlyInAnyOrder("node", "standby", "activatedAt", "activatedBy", "reason")
            activeTree["node"].asString().assert().isEqualTo("bank-1")
            activeTree["standby"].asBoolean().assert().isFalse()
            activeTree["activatedAt"].asLong().assert().isEqualTo(1760950800000L)
            activeTree["activatedBy"].asString().assert().isEqualTo("op-1")
            activeTree["reason"].asString().assert().isEqualTo("cut-over")
        }
    }

    @Test
    fun `call routes and peer read routes ignore unknown Wow- headers while unknown Wow-Reveal fails closed with 400`() {
        val services = DeclaredServices.resolver(TENANT)
        val ownCall = CallHeaders.format(
            CallContext(
                commandId = "root-1",
                tenantId = TENANT,
                scope = Scope("u-1"),
                causation = Causation("root-1", "ordering.order/$TENANT/o-1@1"),
                operator = Operator("u-1", TENANT),
            ),
        )

        // Call routes accept unknown Wow- header.
        val callNode = me.ahoo.wow.http.HttpNode(callers = headerCallers)
        val callClient = WebTestClient.bindToRouterFunction(
            callRoutes(cartManifest(), callNode.gateway, services)
        ).build()
        callClient.post()
            .uri("/$CONTEXT/cart/c-hdr/add-item")
            .contentType(MediaType.APPLICATION_JSON)
            .header(WowHeaders.SERVICE, OTHER)
            .header(WowHeaders.CALL, ownCall)
            .header("Wow-Future-Call-Header", "10.1")
            .bodyValue("""{"sku":"book","quantity":1}""")
            .exchange()
            .expectStatus().isOk

        // Peer read routes accept unknown Wow- header, and refuse unknown Wow-Reveal with 400.
        val queryNode = QueryNode()
        val peerClient = WebTestClient.bindToRouterFunction(
            peerReadRoutes(
                queryNode.http.manifest,
                queryNode.http.gateway,
                services,
                queryNode.http.httpQueries,
                queryNode.http.reads,
            ),
        ).build()
        peerClient.get()
            .uri("/wow/manifest")
            .header(WowHeaders.SERVICE, OTHER)
            .header(WowHeaders.CALL, ownCall)
            .header("Wow-Future-Read-Header", "10.1")
            .exchange()
            .expectStatus().isOk

        val revealBytes = peerClient.get()
            .uri("/wow/manifest")
            .header(WowHeaders.SERVICE, OTHER)
            .header(WowHeaders.CALL, ownCall)
            .header(WowHeaders.REVEAL, "confidential-future")
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .returnResult()
            .responseBody!!
        WowJson.mapper.readTree(revealBytes)["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_INVALID)
    }

    // --- 2. M2 & T1: ErrorStatuses and CommandHandler on unknown CommandResult.Status and unknown framework code ---

    @Test
    fun `ErrorStatuses should say that the outcome is unknown on an unknown status, and answer 500 on an unknown framework code (#10379, T1)`() {
        val statuses = ErrorStatuses(Manifest())
        val ref = AggregateType("bank", "account").ref("t1", "acc-1")
        val unknown = CommandResult(
            commandId = "c-1",
            requestId = "r-1",
            correlationId = "c-1",
            ref = ref,
            hop = Hop.committed("bank"),
            function = FunctionInfo(FunctionKind.COMMAND, "bank", "account", "Deposit"),
            status = CommandResult.Status.UNKNOWN,
            signalTime = 100L,
        )

        val problem = statuses.problemOf(unknown)
        problem.status.assert().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.value())
        problem.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        problem.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
        problem.retryAfterHeader.assert().isEqualTo(1L)
        problem.result.assert().isEqualTo(unknown)
        // The status the host sets for the code (`wow.http.errors`).
        ErrorStatuses(Manifest(), mapOf(FrameworkCodes.COMMAND_UNKNOWN to 520)).problemOf(unknown)
            .status.assert().isEqualTo(520)
        // A newer peer's problem relayed keeps its own code beside its status and advice, the result with it.
        val relayed = WowProblemException("shop.sold-out", 422, RetryAdvice.NONE, null, "Sold out.", unknown)
        statuses.problemOf(relayed).apply {
            code.assert().isEqualTo("shop.sold-out")
            status.assert().isEqualTo(422)
            retry.assert().isEqualTo(RetryAdvice.NONE)
            result.assert().isEqualTo(unknown)
        }
        problem.version.assert().isNull()

        // T1: unknown framework code falls back to 500 with retry: none.
        val futureCode = CommandResult.failed(
            "c-2", "r-2", "c-2", ref, Hop.committed("bank"),
            FunctionInfo(FunctionKind.COMMAND, "bank", "account", "Deposit"),
            null, ErrorInfo("wow.future.code", "Added in 10.1."), 100L,
        )
        val t1 = statuses.problemOf(futureCode)
        t1.status.assert().isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR.value())
        t1.code.assert().isEqualTo("wow.future.code")
        t1.retry.assert().isEqualTo(RetryAdvice.NONE)
    }

    @Test
    fun `CommandHandler should say that the outcome is unknown when a forward reply carries an unknown status (#10379)`() {
        val executor = Executor(Kernel(InMemoryEventLog()))
        val forwardCoordinator = WaitCoordinator(
            executor,
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            SignalSender.NONE,
            Origin("shop-service", "node-1"),
            router = CommandRouter { _, command, _, _ ->
                Settlement(
                    CommandResult(
                        commandId = command.id,
                        requestId = command.requestId,
                        correlationId = command.id,
                        ref = command.ref,
                        hop = Hop.committed(CONTEXT),
                        function = FunctionInfo(FunctionKind.COMMAND, CONTEXT, "cart", "AddItem"),
                        status = CommandResult.Status.UNKNOWN,
                        signalTime = 100L,
                    ),
                )
            },
        )
        val forwardGateway = CommandGateway(
            ModelRegistry(listOf(cartModel(mutableListOf()))),
            mapOf(CONTEXT to forwardCoordinator),
            committed = CommittedRequests.NONE,
            policies = WritePolicies.NONE,
        )
        val forwardHttp = WebTestClient.bindToRouterFunction(
            wowRoutes(cartManifest(), forwardGateway, callerResolver = headerCallers),
        ).build()

        val forwardBytes = forwardHttp.post()
            .uri("/$CONTEXT/cart/c-u/add-item")
            .contentType(MediaType.APPLICATION_JSON)
            .header("X-User", "u-1")
            .header("X-Tenant", TENANT)
            .bodyValue("""{"sku":"book","quantity":1}""")
            .exchange()
            .expectStatus().isEqualTo(503)
            .expectHeader().valueEquals("Retry-After", "1")
            .expectBody()
            .returnResult()
            .responseBody!!
        val forwardProblem = WowJson.mapper.readTree(forwardBytes)
        forwardProblem["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        forwardProblem["retry"].asString().assert().isEqualTo("same-request")
        forwardProblem["result"]["status"].asString().assert().isEqualTo("unknown")
    }

    private fun unknownWaitSignal(waitId: String, commandId: String, requestId: String, ref: AggregateRef): WaitSignal =
        WaitSignal(
            waitId = waitId,
            result = CommandResult(
                commandId = commandId,
                requestId = requestId,
                correlationId = commandId,
                ref = ref,
                hop = Hop.handled("audit", CONTEXT),
                function = FunctionInfo(FunctionKind.PROJECT, CONTEXT, "audit", "on"),
                status = CommandResult.Status.UNKNOWN,
                signalTime = 200L,
            ),
        )

    @Test
    fun `CommandHandler should say that the outcome is unknown when a wait signal carries an unknown status (#10379)`() {
        val executor = Executor(Kernel(InMemoryEventLog()))
        val signalRegistry = WaitRegistry()
        val signalDirectory = object : SubscriptionDirectory {
            override fun hasContext(context: String): Boolean = context == CONTEXT
            override fun kindOf(context: String, subscription: String): FunctionKind? =
                if (context == CONTEXT && subscription == "audit") FunctionKind.PROJECT else null
            override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = false
        }
        val signalCoordinator = WaitCoordinator(
            executor,
            signalRegistry,
            signalDirectory,
            SignalSender.NONE,
            Origin("shop-service", "node-1"),
            router = CommandRouter { _, command, wait, local ->
                local().also {
                    if (wait != null) {
                        signalRegistry.signal(
                            unknownWaitSignal(
                                wait.waitId,
                                command.id,
                                command.requestId,
                                command.ref,
                            ),
                        )
                    }
                }
            },
        )
        val signalGateway = CommandGateway(
            ModelRegistry(listOf(cartModel(mutableListOf()))),
            mapOf(CONTEXT to signalCoordinator),
            committed = CommittedRequests.NONE,
            policies = WritePolicies.NONE,
        )
        val signalHttp = WebTestClient.bindToRouterFunction(
            wowRoutes(cartManifest(), signalGateway, callerResolver = headerCallers),
        ).build()

        val signalBytes = signalHttp.post()
            .uri("/$CONTEXT/cart/c-sig/add-item")
            .contentType(MediaType.APPLICATION_JSON)
            .header("X-User", "u-1")
            .header("X-Tenant", TENANT)
            .header(WowHeaders.WAIT, "handled(audit)")
            .bodyValue("""{"sku":"book","quantity":1}""")
            .exchange()
            .expectStatus().isEqualTo(503)
            .expectHeader().valueEquals("Retry-After", "1")
            .expectBody()
            .returnResult()
            .responseBody!!
        val signalProblem = WowJson.mapper.readTree(signalBytes)
        signalProblem["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        signalProblem["retry"].asString().assert().isEqualTo("same-request")
        signalProblem["result"]["status"].asString().assert().isEqualTo("unknown")
    }

    // --- 3. T3: HTTP 404 from an unknown internal route on each sender ---

    @Test
    fun `HttpClusterChannel treats HTTP 404 as unsent refusal so the sender can execute locally (T3)`(): Unit =
        runBlocking {
            InternalServer(coRouter { GET("/other") { ServerResponse.ok().buildAndAwait() } }).use { older ->
                HttpClusterChannel.pooled(service = SERVICE).use { channel ->
                    val failure = failsWith<ClusterChannelException> {
                        channel.forward(older.address, forwardCommand("c-404"))
                    }
                    failure.message.assert().contains("404")
                    failure.unsent.assert().isTrue()
                }
            }
        }

    @Test
    fun `HttpSignalSender drops a signal immediately on HTTP 404 without retrying (T3)`(): Unit = runBlocking {
        val hits = AtomicInteger()
        val dropped = CopyOnWriteArrayList<ObservedEvent.SignalDropped>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is ObservedEvent.SignalDropped) dropped += event
            }
        }
        InternalServer(
            coRouter {
                POST(InternalHttp.SIGNALS_PATH) {
                    hits.incrementAndGet()
                    ServerResponse.notFound().buildAndAwait()
                }
            },
        ).use { older ->
            HttpSignalSender(
                client = client,
                service = SERVICE,
                observer = observer,
                options = HttpSignalSenderOptions(maxAttempts = 3, retryBackoff = 10.milliseconds),
                origins = OriginResolver { older.address },
            ).use { sender ->
                sender.send(
                    Origin(SERVICE, "node-old"),
                    WaitSignal(waitId = "w-404", result = committed("c-404")),
                    deadline(),
                )
                eventually { sender.dropped == 1L }
                hits.get().assert().isEqualTo(1)
                dropped.single().reason.assert().isEqualTo(ObservedEvent.SignalDropped.Reason.REFUSED)
            }
        }
    }

    /** The route and the channel write and read the cluster's codec alone: the source goes, and its conflict comes back. */
    @Test
    fun `a forward carries its command's source commit over HTTP, and answers a conflict with what the log holds`():
        Unit = runBlocking {
        val received = CopyOnWriteArrayList<ForwardCommand>()
        val conflicts = mapOf("c-held" to SourceConflict("append-0"), "c-unnamed" to SourceConflict(null))
        val owner = ClusterChannelHandler { request ->
            received += request
            conflicts[request.command.id]?.let { ForwardReply(sourceConflict = it) }
                ?: ForwardReply(result = committed(request.command.id))
        }
        InternalServer(internalRoutes(owner, {})).use { server ->
            HttpClusterChannel.pooled().use { channel ->
                conflicts.forEach { (id, conflict) ->
                    val request = forwardCommand(
                        id
                    ).let { it.copy(command = it.command.copyWith(sourceAppendId = "append-1")) }
                    val reply = channel.forward(server.address, request)
                    reply.sourceConflict.assert().isEqualTo(conflict)
                    reply.result.assert().isNull()
                    reply.refused.assert().isNull()
                    received.last().command.sourceAppendId.assert().isEqualTo("append-1")
                }
                channel.forward(server.address, forwardCommand("c-plain")).sourceConflict.assert().isNull()
                received.last().command.sourceAppendId.assert().isNull()
            }
        }
    }

    @Test
    fun `NodeOriginResolver moves to the next seed on HTTP 404 and returns null when every seed answers 404 (T3)`():
        Unit = runBlocking {
        InternalServer(coRouter { GET("/other") { ServerResponse.ok().buildAndAwait() } }).use { older ->
            InternalServer(
                internalRoutes(
                    forward = ClusterChannelHandler {
                        ForwardReply.refused(me.ahoo.wow.runtime.cluster.Refusal.NOT_OWNER)
                    },
                    signals = {},
                    service = OTHER,
                    members = {
                        ClusterMembers(
                            service = OTHER,
                            members = listOf(ClusterMembers.NodeEndpoint("ord-1", "10.0.0.9:9090")),
                        )
                    },
                ),
            ).use { newer ->
                val resolver = NodeOriginResolver(
                    service = SERVICE,
                    localMember = { _, _ -> null },
                    serviceSeeds = {
                        listOf(
                            URI.create("http://${older.address}"),
                            URI.create("http://${newer.address}"),
                        )
                    },
                    lookupTimeout = 2.seconds,
                )
                resolver.resolve(Origin(OTHER, "ord-1")).assert().isEqualTo("10.0.0.9:9090")
            }

            // All seeds return 404: returns null cleanly without throwing.
            val onlyOlder = NodeOriginResolver(
                service = SERVICE,
                localMember = { _, _ -> null },
                serviceSeeds = { listOf(URI.create("http://${older.address}")) },
                lookupTimeout = 2.seconds,
            )
            onlyOlder.resolve(Origin(OTHER, "ord-1")).assert().isNull()
        }
    }

    private companion object {
        const val SERVICE = "bank-service"
        const val OTHER = "ordering-service"
    }
}
