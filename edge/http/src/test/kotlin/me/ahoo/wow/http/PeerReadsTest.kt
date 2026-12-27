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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.dynamic
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.ForwardedHeaders
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.FailureProblems
import me.ahoo.wow.http.query.QueryStreams
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.AccessQueryPolicy
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.spi.StorageBusyException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.mock.web.reactive.function.server.MockServerRequest
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The peer reads (decision D259): the internal port's read routes, and `wow-client`'s query API reading them in
 * service mode and the public routes in user mode, over real servers.
 */
class PeerReadsTest {
    private val services = DeclaredServices.resolver(TENANT)
    private val node = QueryNode(streams = QueryStreams(chunkSize = 1, maxHold = 1.milliseconds))
    private val manifest = node.http.manifest

    private fun peerRoutes(permits: CallPermits = CallPermits(emptyMap())) = peerReadRoutes(
        manifest,
        node.http.gateway,
        services,
        node.http.httpQueries,
        node.http.reads,
        permits = permits,
    )

    private val internal = InternalServer(peerRoutes())
    private val public = InternalServer(node.http.routes)

    @AfterEach
    fun close() {
        internal.close()
        public.close()
    }

    /** The node's contract as a peer's api jar carries it, the cart's state the class [Cart]. */
    private val contracts = ContractDirectory(
        Manifest(),
        listOf(
            ManifestFragment(
                "shop",
                manifest.copyWith(
                    contexts = manifest.contexts.map { context ->
                        context.copyWith(
                            aggregates = context.aggregates.map {
                                it.copyWith(state = StateManifest(Manifest.schemaRef("${context.name}.${it.name}")))
                            },
                        )
                    },
                    defs = manifest.defs + manifest.contexts.flatMap { context ->
                        context.aggregates.map { aggregate ->
                            "${context.name}.${aggregate.name}" to mapOf(
                                "type" to "object",
                                CLASS_KEYWORD to Cart::class.java.name,
                            )
                        }
                    },
                ),
            ),
        ),
    )

    private fun client(
        user: Boolean = false,
        internal: InternalServer = this.internal,
        public: InternalServer = this.public,
    ) = EndpointResolver.of(
        mapOf(CONTEXT to URI.create("http://${public.address}")),
        mapOf(CONTEXT to URI.create("http://${internal.address}")),
    ).let { endpoints ->
        if (user) {
            WowClient.openUser(UserCredential.FORWARDED, endpoints, contracts = contracts.fragments)
        } else {
            WowClient.openService(SERVICE, endpoints, contracts = contracts.fragments)
        }
    }.queries

    private val alice = Caller.of(tenantId = TENANT, scope = Scope("alice"), subject = "alice")
    private val all = MatchAllFilter
    private val byId = listOf(Sort(QueryField("aggregateId"), Sort.Direction.ASC))

    private fun saveCarts() {
        node.save("c-1", items = 1)
        node.save("c-2", items = 2)
        node.save("c-3", items = 3, owner = "bob")
        node.save("c-4", items = 4)
        node.save("c-9", items = 9, tenant = "other")
    }

    @Test
    fun `a service should read as its root context, in its tenant and scope`(): Unit = runBlocking {
        saveCarts()
        val carts = client().of(alice).snapshots<Cart>()
        carts.list(ListQuery(all)).toList().map { it.ref.id }.assert().containsExactlyInAnyOrder("c-1", "c-2", "c-4")
        carts.list(ListQuery(all)).toList().first().state.items.assert().isPositive()
        val bob = client().of(Caller.of(tenantId = TENANT, scope = Scope("bob"), subject = "bob")).snapshots<Cart>()
        bob.list(ListQuery(all)).toList().map { it.ref.id }.assert().containsExactly("c-3")
    }

    @Test
    fun `every kind of query should answer its shape`(): Unit = runBlocking {
        saveCarts()
        val carts = client().of(alice).snapshots(cartType)
        carts.single(SingleQuery(all, sort = listOf(Sort(QueryField("state.items"), Sort.Direction.DESC))))!!
            .ref.id.assert().isEqualTo("c-4")
        carts.single(SingleQuery(AggregateIdFilter("missing"))).assert().isNull()
        val page = carts.paged(PagedQuery(all))
        page.total.assert().isEqualTo(3)
        (page.list.first().state as ObjectNode)["items"].asInt().assert().isPositive()
        val first = carts.cursor(CursorQuery(all, size = 2))
        first.list.assert().hasSize(2)
        carts.cursor(CursorQuery(all, size = 2, cursor = first.nextCursor)).list.assert().hasSize(1)
        carts.count(CountQuery(all)).count.assert().isEqualTo(3)
        carts.dynamic<Map<String, Any>>().list(ListQuery(all)).toList().assert().hasSize(3)
        val groups = carts.aggregate(
            AggregationQuery(metrics = listOf(AggregationMetric.Count("n"))),
            Map::class.java,
        ).toList()
        groups.single()["n"].toString().assert().isEqualTo("3")
    }

    @Test
    fun `a streamed list should resume after each end the peer makes resumable`(): Unit = runBlocking {
        saveCarts()
        val streamed = client().of(alice).snapshots<Cart>().stream(ListQuery(all, sort = byId)).toList()
        streamed.map { it.row.ref.id }.assert().containsExactly("c-1", "c-2", "c-4")
        streamed.all { it.position != null }.assert().isTrue()
        // From a position, on: the rows after it.
        client().of(alice).snapshots<Cart>()
            .stream(ListQuery(all, sort = byId), streamed.first().position)
            .toList().map { it.row.ref.id }.assert().containsExactly("c-2", "c-4")
    }

    @Test
    fun `a state read should answer the latest state, null when missing or out of reach`(): Unit = runBlocking {
        node.http.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""").status.assert().isEqualTo(200)
        val carts = client().of(alice).snapshots<Cart>()
        val state = carts.state("c-1")!!
        state.version.assert().isEqualTo(1)
        state.state.items.assert().isEqualTo(1)
        state.scope.assert().isEqualTo(Scope("alice"))
        carts.state(cartType.ref(TENANT, "c-1"))!!.ref.id.assert().isEqualTo("c-1")
        carts.state("missing").assert().isNull()
        carts.state(cartType.ref("other", "c-1")).assert().isNull()
        client().of(Caller.of(tenantId = TENANT, scope = Scope("bob"), subject = "bob")).snapshots<Cart>()
            .state("c-1").assert().isNull()
    }

    @Test
    fun `events should be read with their bodies as trees`(): Unit = runBlocking {
        node.http.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""").status.assert().isEqualTo(200)
        val streams = client().of(alice).events(cartType).list(ListQuery(all)).toList()
        val event = streams.single().events.single()
        event.name.assert().endsWith("ItemAdded")
        (event.body as ObjectNode)["sku"].asString().assert().isEqualTo("apple")
    }

    @Test
    fun `a user should read the public routes with the forwarded credential`(): Unit = runBlocking {
        saveCarts()
        val ids = withContext(ForwardedHeaders(mapOf("X-User" to "bob"))) {
            client(user = true).of(alice).snapshots<Cart>().list(ListQuery(all)).toList().map { it.ref.id }
        }
        ids.assert().containsExactly("c-3")
    }

    /** Service mode carries no roles, so a policy that keeps one out cannot know; user mode reads the user's own. */
    @Test
    fun `a policy that keeps a role out should hide the rows from a service-mode read alone`(): Unit = runBlocking {
        mapOf(
            "rule" to accessPolicy<Cart> { readWrite(allOf(ownerAndSpace(), not(callerHasRole("suspended")))) },
            "closure" to accessPolicy<Cart> {
                readWrite { caller -> allOf(ownerAndSpace(caller), allowIf(!caller.hasRole("suspended"))) }
            },
        ).forEach { (kind, policy) ->
            val access = AccessPolicies.of(manifest, setOf(CONTEXT), listOf(policy), { listOf(cartType) })
            val governed = QueryNode(policies = listOf(AccessQueryPolicy(access)))
            governed.save("c-1")
            val internal = InternalServer(
                peerReadRoutes(
                    governed.http.manifest,
                    governed.http.gateway,
                    services,
                    governed.http.httpQueries,
                    governed.http.reads,
                ),
            )
            val public = InternalServer(governed.http.routes)
            try {
                suspend fun read(user: Boolean): List<String> =
                    withContext(ForwardedHeaders(mapOf("X-User" to "alice"))) {
                        client(user, internal, public).of(alice).snapshots<Cart>().list(ListQuery(all)).toList()
                            .map { it.ref.id }
                    }
                read(user = false).assert().describedAs(kind).isEmpty()
                read(user = true).assert().describedAs(kind).containsExactly("c-1")
            } finally {
                internal.close()
                public.close()
            }
        }
    }

    @Test
    fun `a peer's read should name its target in its root alone, decided as the public port decides a Wow-Scope`() {
        saveCarts()
        val routes = org.springframework.test.web.reactive.server.WebTestClient.bindToRouterFunction(
            peerRoutes()
        ).build()
        val alice = Operator.of("alice", TENANT)
        fun rooted(request: CallRequest?) = CallHeaders.format(
            CallContext(
                commandId = "c",
                tenantId = TENANT,
                scope = Scope("alice"),
                causation = me.ahoo.wow.api.decide.Causation("c", "c").takeIf { request == null },
                operator = alice,
                request = request,
            ),
        )
        fun post(headers: Map<String, String>) = routes.post().uri("/shop/cart/events/query")
            .headers { http -> headers.forEach { (name, value) -> http.set(name, value) } }
            .header("Content-Type", "application/json").bodyValue("""{"kind":"list","filter":{"op":"match-all"}}""")
            .answer()
        val service = mapOf(WowHeaders.SERVICE to SERVICE)
        // A Wow-Scope is refused, whatever the root may name, one that does not parse too (#7509).
        for (call in listOf(rooted(null), rooted(CallRequest(crossScope = true)))) {
            for (scope in listOf("owner=\"bob\"", "owner")) {
                post(service + (WowHeaders.CALL to call) + (WowHeaders.SCOPE to scope)).problemCode().assert()
                    .isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
            }
        }
        // The target the root names: read in with the caller's reach, refused without it (#7665).
        val bob = TargetScope.of(scope = Scope("bob"))
        post(service + (WowHeaders.CALL to rooted(CallRequest(true, bob)))).status.assert().isEqualTo(200)
        post(service + (WowHeaders.CALL to rooted(CallRequest(false, bob)))).problemCode().assert()
            .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        // The state read alike: bob's cart in his scope with the reach, refused without it, and out of alice's own.
        node.http.post("/shop/cart/b-1/add-item", """{"sku":"pear"}""", user = "bob").status.assert().isEqualTo(200)
        fun state(request: CallRequest) = routes.get().uri("/shop/cart/b-1/state").headers {
            it.set(WowHeaders.SERVICE, SERVICE)
            it.set(WowHeaders.CALL, rooted(request))
        }.answer()
        state(CallRequest(true, bob)).body!!["ownerId"].asString().assert().isEqualTo("bob")
        state(CallRequest(false, bob)).problemCode().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        state(CallRequest(true)).status.assert().isEqualTo(404)
    }

    @Test
    fun `a read without a service identity, without Wow-Call or not permitted should be refused`() {
        saveCarts()
        val routes = org.springframework.test.web.reactive.server.WebTestClient
            .bindToRouterFunction(
                peerRoutes(CallPermits(emptyMap(), mapOf("basket-service" to listOf("shop.cart.events"))))
            )
            .build()
        val root = CallHeaders.format(
            CallContext.of("c", TENANT, Scope("alice"), me.ahoo.wow.api.decide.Causation("c", "c")),
        )
        val body = """{"kind":"list","filter":{"op":"match-all"}}"""
        fun post(path: String, headers: Map<String, String>) = routes.post().uri(path)
            .headers { http -> headers.forEach { (name, value) -> http.set(name, value) } }
            .header("Content-Type", "application/json").bodyValue(body).answer()
        val service = mapOf(WowHeaders.SERVICE to SERVICE)
        post("/shop/cart/snapshot/query", service + (WowHeaders.CALL to root)).problemCode().assert()
            .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        post("/shop/cart/events/query", service + (WowHeaders.CALL to root)).status.assert().isEqualTo(200)
        post("/shop/cart/events/query", service).problemCode().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        post("/shop/cart/events/query", mapOf("X-User" to "alice", WowHeaders.CALL to root)).problemCode().assert()
            .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        post("/shop/cart/events/query", service + (WowHeaders.CALL to "!")).problemCode().assert()
            .isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        routes.get().uri("/shop/cart/events/query").headers {
            it.set(WowHeaders.SERVICE, SERVICE)
            it.set(WowHeaders.CALL, root)
        }
            .answer().status.assert().isEqualTo(200)
        // A model this node does not serve is its 404, as on the public port.
        val unserved = QueryNode(snapshots = { null })
        val unservedRoutes = org.springframework.test.web.reactive.server.WebTestClient.bindToRouterFunction(
            peerReadRoutes(manifest, unserved.http.gateway, services, unserved.http.httpQueries),
        ).build()
        unservedRoutes.post().uri("/shop/cart/snapshot/query")
            .headers {
                it.set(WowHeaders.SERVICE, SERVICE)
                it.set(WowHeaders.CALL, root)
            }
            .header("Content-Type", "application/json").bodyValue(body).answer().status.assert().isEqualTo(404)
        unservedRoutes.get().uri("/shop/cart/snapshot/query")
            .headers {
                it.set(WowHeaders.SERVICE, SERVICE)
                it.set(WowHeaders.CALL, root)
            }
            .answer().status.assert().isEqualTo(404)
        routes.get().uri("/shop/cart/c-1/state").headers {
            it.set(WowHeaders.SERVICE, SERVICE)
            it.set(WowHeaders.CALL, root)
        }
            .answer().problemCode().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
    }

    @Test
    fun `the calling service's own root should read as that service, and an end user's as that user (D298, #7509)`() {
        val statuses = ErrorStatuses(manifest)
        val roots = PeerRoots(
            services,
            CallPermits(emptyMap()),
            statuses,
            displayShared = true,
            FailureProblems(statuses),
        )
        fun rootOf(operator: Operator?): Caller {
            val call = CallHeaders.format(
                CallContext.of("c", TENANT, Scope("alice"), me.ahoo.wow.api.decide.Causation("c", "c"), operator),
            )
            val request = MockServerRequest.builder()
                .header(WowHeaders.SERVICE, SERVICE)
                .header(WowHeaders.CALL, call)
                .build()
            return runBlocking { roots.rootOf(request, model = null) }.caller
        }
        // The calling service's own, a subscription handler's read for a commit of its own: no access policy reads it,
        // the tenant bounds it.
        rootOf(Operator.of(Caller.SERVICE_SUBJECT_PREFIX + SERVICE, TENANT)).service.assert().isTrue()
        // Another service's, or a framework component's: no service of this one, so an ordinary caller whose reserved
        // subject the read's admission refuses (Caller.reservedSubjectRefusal).
        rootOf(Operator.of(Caller.SERVICE_SUBJECT_PREFIX + "ordering", TENANT)).service.assert().isFalse()
        rootOf(Operator.system("timer", TENANT)).service.assert().isFalse()
        // An end user's, anonymous or not: evaluated as that user, whose roles the root does not carry.
        rootOf(Operator.of("alice", TENANT)).assert()
            .isEqualTo(Caller.of(TENANT, Scope("alice"), "alice", rolesKnown = false))
        rootOf(null).assert().isEqualTo(Caller.of(TENANT, Scope("alice"), rolesKnown = false))
        // The caller a timer-fired command records names no subject (#7642), so a peer read as that recorded caller,
        // whose root a service-mode client asserts with its operator, roots no operator and is read as the anonymous
        // caller of the command's scope.
        val fired = Command("c", "r", cartType.ref(TENANT, "c-1"), "body", operator = Operator.system("timer", TENANT))
        rootOf(fired.recordedCaller.toOperator()).assert()
            .isEqualTo(Caller.of(TENANT, Scope("alice"), rolesKnown = false))
    }

    /**
     * #7692: the service reading as itself in a target names it in its root, its own call, with its causation: it reads
     * as the service there, the whole of the target's tenant and nothing of its own tenant's.
     */
    @Test
    fun `the calling service's own root should read as that service in the target it names`() {
        saveCarts()
        val routes = org.springframework.test.web.reactive.server.WebTestClient.bindToRouterFunction(
            peerRoutes()
        ).build()
        fun count(tenant: String) = routes.post().uri("/shop/cart/snapshot/query").headers {
            it.set(WowHeaders.SERVICE, SERVICE)
            it.set(
                WowHeaders.CALL,
                CallHeaders.format(
                    CallContext(
                        "c",
                        tenant,
                        Scope.NONE,
                        me.ahoo.wow.api.decide.Causation("c", "c"),
                        Operator.of(Caller.SERVICE_SUBJECT_PREFIX + SERVICE, TENANT, actedElsewhere = tenant != TENANT),
                    ),
                ),
            )
        }.header("Content-Type", "application/json").bodyValue("""{"kind":"count","filter":{"op":"match-all"}}""")
            .answer()
        // c-9 alone in the target's tenant, and every cart of its own tenant, bob's among them, as the service.
        count("other").body!!["count"].asInt().assert().isEqualTo(1)
        count(TENANT).body!!["count"].asInt().assert().isEqualTo(4)
    }

    @Test
    fun `the Manifest should be read by any service with Wow-Call, whatever models it may read`() {
        val routes = org.springframework.test.web.reactive.server.WebTestClient
            .bindToRouterFunction(
                peerRoutes(CallPermits(emptyMap(), mapOf("basket-service" to listOf("shop.cart.events"))))
            )
            .build()
        val root = CallHeaders.format(
            CallContext.of("c", TENANT, Scope("alice"), me.ahoo.wow.api.decide.Causation("c", "c")),
        )
        val answer = routes.get().uri("/wow/manifest").headers {
            it.set(WowHeaders.SERVICE, SERVICE)
            it.set(WowHeaders.CALL, root)
        }.answer()
        answer.status.assert().isEqualTo(200)
        answer.body!!["contexts"][0]["name"].asString().assert().isEqualTo("shop")
        routes.get().uri("/wow/manifest").header("X-User", "alice").header(WowHeaders.CALL, root).answer()
            .problemCode().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
    }

    @Test
    fun `a service whose name has entries only as Spring's binding compares names should be refused its reads`() {
        // Basket_Service is basket-service to Spring's binding: the caller has no entry of its own (#7515).
        val routes = org.springframework.test.web.reactive.server.WebTestClient
            .bindToRouterFunction(peerRoutes(CallPermits(emptyMap(), mapOf("Basket_Service" to listOf("shop.cart.*")))))
            .build()
        val root = CallHeaders.format(
            CallContext.of("c", TENANT, Scope("alice"), me.ahoo.wow.api.decide.Causation("c", "c")),
        )
        val read = routes.post().uri("/shop/cart/events/query").headers {
            it.set(WowHeaders.SERVICE, SERVICE)
            it.set(WowHeaders.CALL, root)
        }.header("Content-Type", "application/json").bodyValue("""{"kind":"list","filter":{"op":"match-all"}}""")
            .answer()
        read.status.assert().isEqualTo(403)
        read.problemCode().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        read.body!!["detail"].asString().assert()
            .contains("Service basket-service may not read shop.cart.events", "Basket_Service")
        // The Manifest, which any service reads, is not a model's read.
        routes.get().uri("/wow/manifest").headers {
            it.set(WowHeaders.SERVICE, SERVICE)
            it.set(WowHeaders.CALL, root)
        }.answer().status.assert().isEqualTo(200)
    }

    @Test
    fun `a peer read whose admission fails unexpectedly should be a 500 that says nothing of it`() {
        val failing = peerReadRoutes(
            manifest,
            node.http.gateway,
            { error("secret jdbc:postgresql://db-internal:5432") },
            node.http.httpQueries,
        )
        val answer = org.springframework.test.web.reactive.server.WebTestClient.bindToRouterFunction(failing).build()
            .get().uri("/shop/cart/c-1/state").answer()
        answer.status.assert().isEqualTo(500)
        answer.body.toString().assert().doesNotContain("jdbc")
    }

    @Test
    fun `a peer state read over a failing store should answer storage-unavailable and honor wow http errors`() {
        val failingReads = object : StateReads by StateReads.NONE {
            override suspend fun latest(ref: AggregateRef) =
                throw StorageBusyException("secret jdbc:postgresql://db-internal:5432", retryAfter = 3.seconds)
        }
        val call = CallHeaders.format(
            CallContext.of("c", TENANT, Scope("alice"), me.ahoo.wow.api.decide.Causation("c", "c")),
        )
        fun readWith(options: WowHttpOptions) = org.springframework.test.web.reactive.server.WebTestClient
            .bindToRouterFunction(
                peerReadRoutes(manifest, node.http.gateway, services, node.http.httpQueries, failingReads, options),
            )
            .build()
            .get().uri("/shop/cart/c-1/state")
            .headers {
                it.set(WowHeaders.SERVICE, SERVICE)
                it.set(WowHeaders.CALL, call)
            }
            .answer()

        val defaultAnswer = readWith(WowHttpOptions())
        defaultAnswer.status.assert().isEqualTo(503)
        defaultAnswer.problemCode().assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
        defaultAnswer.headers.getFirst(HttpHeaders.RETRY_AFTER).assert().isEqualTo("3")
        defaultAnswer.body.toString().assert().doesNotContain("jdbc")

        val overridden = readWith(
            WowHttpOptions(errorStatuses = mapOf(FrameworkCodes.STORAGE_UNAVAILABLE to 502)),
        )
        overridden.status.assert().isEqualTo(502)
        overridden.problemCode().assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
        overridden.headers.getFirst(HttpHeaders.RETRY_AFTER).assert().isEqualTo("3")
        overridden.body.toString().assert().doesNotContain("jdbc")
    }

    @Test
    fun `a refused service-mode read should be a problem, and a client should have no trusted queries`() {
        // The peer lets the service read the events alone: its snapshot query is refused.
        val permitted =
            InternalServer(peerRoutes(CallPermits(emptyMap(), mapOf(SERVICE to listOf("shop.cart.events")))))
        permitted.use { server ->
            WowClient.openService(
                SERVICE,
                EndpointResolver.of(emptyMap(), mapOf(CONTEXT to URI.create("http://${server.address}"))),
                contracts = contracts.fragments,
            ).use { wow ->
                val client = wow.queries
                val problem = runCatching {
                    runBlocking { client.of(alice).snapshots<Cart>().list(ListQuery(all)).toList() }
                }.exceptionOrNull() as WowProblemException
                problem.status.assert().isEqualTo(403)
                // Trusted code reads its own node: a client's queries are a caller's alone, with no trusted().
                client.assert().isNotInstanceOf(NodeQueryApi::class.java)
            }
        }
    }

    /**
     * Peer-read routes refuse what the public routes refuse with the same problem: matrix parameters answer 400
     * `wow.request.malformed`, and query parameters on query/descriptor/manifest routes are refused (#7789).
     */
    @Test
    fun `peer read routes should refuse matrix parameters and unexpected query parameters`() {
        val routes = org.springframework.test.web.reactive.server.WebTestClient
            .bindToRouterFunction(peerRoutes())
            .build()
        val call = CallHeaders.format(
            CallContext.of("c", TENANT, Scope("alice"), me.ahoo.wow.api.decide.Causation("c", "c")),
        )
        val body = """{"kind":"list","filter":{"op":"match-all"}}"""
        fun post(path: String) = routes.post().uri(path)
            .headers {
                it.set(WowHeaders.SERVICE, SERVICE)
                it.set(WowHeaders.CALL, call)
            }
            .header("Content-Type", "application/json")
            .bodyValue(body)
            .answer()

        fun get(path: String) = routes.get().uri(path)
            .headers {
                it.set(WowHeaders.SERVICE, SERVICE)
                it.set(WowHeaders.CALL, call)
            }
            .answer()

        // Matrix parameters refused as 400 wow.request.malformed, as on the public port and call routes.
        post("/shop/cart/events/query;x=y").let { matrix ->
            matrix.status.assert().isEqualTo(400)
            matrix.problemCode().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        }
        get("/shop/cart/c-1;x=y/state").let { matrix ->
            matrix.status.assert().isEqualTo(400)
            matrix.problemCode().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        }

        // Query parameters refused on query/descriptor/manifest routes, matching the public port.
        post("/shop/cart/events/query").status.assert().isEqualTo(200)
        post("/shop/cart/events/query?limit=10").let { refused ->
            refused.status.assert().isEqualTo(400)
            refused.problemCode().assert().isEqualTo(FrameworkCodes.QUERY_INVALID)
        }
        get("/shop/cart/events/query?limit=10").let { refused ->
            refused.status.assert().isEqualTo(400)
            refused.problemCode().assert().isEqualTo(FrameworkCodes.QUERY_INVALID)
        }
        get("/wow/manifest?foo=1").let { refused ->
            refused.status.assert().isEqualTo(400)
            refused.problemCode().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        }
        // State reads still handle their own query parameters (version/at/minVersion) and refuse unknown ones.
        node.http.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""").status.assert().isEqualTo(200)
        get("/shop/cart/c-1/state?version=1").status.assert().isEqualTo(200)
        get("/shop/cart/c-1/state?unknown=1").let { refused ->
            refused.status.assert().isEqualTo(400)
            refused.problemCode().assert().isEqualTo(FrameworkCodes.QUERY_INVALID)
        }
    }

    @Test
    fun `a peer state read of an aggregate whose history lost a version answers history-incomplete`(): Unit = runBlocking {
        val ref = cartType.ref(TENANT, "c-broken")
        node.http.addItems(ref, 3)
        node.http.lost = 2
        val failure = runCatching {
            client().of(alice).snapshots<Cart>().state("c-broken")
        }.exceptionOrNull() as WowProblemException
        failure.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE)
        failure.status.assert().isEqualTo(500)
        failure.retry.assert().isEqualTo(RetryAdvice.NONE)
        failure.message.assert().contains("The history of $ref is incomplete: version 2 is missing.")
    }

    private fun Answer.problemCode(): String? = body?.get("code")?.asString()

    private companion object {
        const val SERVICE = "basket-service"
    }
}
