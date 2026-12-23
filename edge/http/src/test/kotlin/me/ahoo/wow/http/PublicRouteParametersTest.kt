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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.matrix.MatrixCallers
import me.ahoo.wow.http.matrix.matrixNode
import me.ahoo.wow.http.ops.QueryIndexDrops
import me.ahoo.wow.http.ops.parkedRoutes
import me.ahoo.wow.http.ops.queryIndexRoutes
import me.ahoo.wow.http.ops.scheduleOpsRoutes
import me.ahoo.wow.http.ops.subscriptionRoutes
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.openapi.ManifestOpenApi
import me.ahoo.wow.openapi.OpenApiOptions
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import org.junit.jupiter.api.Test
import org.springframework.core.io.Resource
import org.springframework.http.HttpMethod
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.HandlerFunction
import org.springframework.web.reactive.function.server.RequestPredicate
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import reactor.core.publisher.Mono
import tools.jackson.databind.JsonNode
import java.net.URI
import java.util.function.Function

/**
 * Nothing a client sends outside the body is dropped (#7528): every public route, the operator's included, refuses a
 * query parameter it does not read, naming it, and a `Wow-Scope` that does not parse, and one that parses is read,
 * refused, or on a route the reference names as not reading it (#10442). An operator's route refuses a member of its body
 * it does not take too (#10441). Each route is found by walking the routers as they are built, so that a route added
 * later is held too.
 */
class PublicRouteParametersTest {
    private val dataset = AggregateType(CONTEXT, "sales")

    /** A node serving the dataset [dataset], beside the cart's routes. */
    private val datasetNode: HttpNode = run {
        val storage = InMemoryDatasetStorage()
        val datasets = QueryDatasets(
            listOf(
                QueryDataset.of(dataset) {
                    tenant("tenant_id")
                    identity("id")
                    storage(InMemoryDatasetStorage.binding("sales"))
                    listOf("id", "tenant_id").forEach { name ->
                        field(name) {
                            types(QueryValueType.STRING)
                            nullable(false)
                        }
                    }
                },
            ),
        )
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val gateways = DatasetQueryGateways.of(
            datasets,
            catalog,
            storage,
            policies = listOf(
                ScopeQueryPolicy(ownerships = QueryOwnership.OWNERS, restrictions = OwnerRestrictions.BY_OWNERSHIP)
            )
        )
        HttpNode(manifest = queryManifest()) { HttpQueries(datasets = gateways, displayShared = true) }
    }

    /**
     * The operator's routes: the parked entries', the subscriptions', the query indexes' drop and the schedules', over
     * a node that is not started.
     */
    private val operatorRoutes: RouterFunction<ServerResponse> = run {
        val node = ServiceNode(
            "shop-service",
            "node-1",
            "node-1.internal:9090",
            listOf(cartModel),
            cartManifest(),
            BackendFactory {
                ContextBackends(
                    log = InMemoryEventLog(partitions = 2),
                    checkpoints = InMemoryCheckpointStore(),
                    leases = InMemoryLeaseStore(),
                    ledger = InMemoryFailureLedger(),
                    snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                )
            },
            ClusterChannel { _, _ -> error("A single node forwards nothing.") },
        )
        parkedRoutes(ParkedOps.of(emptyList()), cartManifest(), null, headerCallers) { _, _ -> null }
            .and(subscriptionRoutes(NodeSampler(node), cartManifest(), callerResolver = headerCallers))
            .and(queryIndexRoutes(QueryIndexDrops { null }, cartManifest(), callerResolver = headerCallers))
            .and(scheduleOpsRoutes(node.schedules, cartManifest(), callerResolver = headerCallers))
    }

    /**
     * Every public router: the query node's (commands, state reads, query models, documents), a dataset's, a service
     * route's, the operator's.
     */
    private val routers: List<RouterFunction<ServerResponse>> =
        listOf(QueryNode().http.routes, datasetNode.routes, matrixNode().routes, operatorRoutes)

    @Test
    fun `every public route should refuse a query parameter it does not read, naming it`() {
        val refused = routers.flatMap { routes -> routesOf(routes).map { route -> routes to route } }
            .filterNot { (_, route) -> route.second.endsWith("/**") }
            .mapNotNull { (routes, route) ->
                val answer = send(routes, route, "?unknown=1")
                val code = answer.body?.get("code")?.asString()
                val named = answer.body?.get("violations")?.get(0)?.get("path")?.asString()
                val expected = codeOf(route.second)
                "${route.first} ${route.second}: ${answer.status} $code $named"
                    .takeUnless { answer.status == 400 && code == expected && named == "unknown" }
            }
        refused.assert().isEmpty()
    }

    @Test
    fun `every public route should refuse a Wow-Scope that does not parse`() {
        val passed = routers.flatMap { routes -> routesOf(routes).map { route -> routes to route } }
            .filterNot { (_, route) -> route.second.endsWith("/**") }
            .mapNotNull { (routes, route) ->
                val answer = send(routes, route, "", mapOf(WowHeaders.SCOPE to "owner"))
                val code = answer.body?.get("code")?.asString()
                "${route.first} ${route.second}: ${answer.status} $code"
                    .takeUnless { answer.status == 400 && code == FrameworkCodes.REQUEST_MALFORMED }
            }
        passed.assert().isEmpty()
    }

    /**
     * A target the caller may not name, one tenant or every one: a route that reads `Wow-Scope` refuses it, and one that
     * answers 200 as without the header has dropped it, which only a route whose answer is the same in every scope may
     * do. Several tenants are a query's alone to name: any other route that reads the header refuses them as malformed.
     */
    @Test
    fun `every public route should read a Wow-Scope that parses, refuse it, or be one the reference names`() {
        listOf("tenant=\"elsewhere\"", "tenant=*").forEach { scope ->
            val answers = routers.flatMap { routes -> routesOf(routes).map { route -> routes to route } }
                .filterNot { (_, route) -> route.second.endsWith("/**") }
                .map { (routes, route) ->
                    val answer = send(routes, route, "", mapOf(WowHeaders.SCOPE to scope))
                    Triple(route, answer, answer.status == 200 && send(routes, route, "").told() == answer.told())
                }
            val dropped = answers.filter { (_, _, same) -> same }.map { (route, _, _) -> route }.toSet()
            dropped.assert().describedAs(scope).containsExactlyInAnyOrder(
                HttpMethod.GET to "/$CONTEXT/cart/snapshot/query",
                HttpMethod.GET to "/$CONTEXT/cart/events/query",
                HttpMethod.GET to WowPaths.MANIFEST,
                HttpMethod.GET to WowPaths.OPENAPI,
            )
            // Refused as a target its caller may not name, or as malformed: on an operator's route whatever it names.
            val otherwise = answers.filterNot { (_, _, same) -> same }.mapNotNull { (route, answer, _) ->
                val (_, path) = route
                val several = scope == "tenant=*" && !path.startsWith(WowPaths.DATASETS) && !path.endsWith("/query")
                val expected = when {
                    // Nobody may send the operational command here, which is told before its headers are read.
                    path.endsWith("/wow.snapshot.rebuild-snapshot") -> 403 to FrameworkCodes.AUTH_FORBIDDEN
                    several || path.startsWith("/wow/ops/") -> 400 to FrameworkCodes.REQUEST_MALFORMED
                    else -> 403 to FrameworkCodes.AUTH_FORBIDDEN
                }
                val answered = answer.status to answer.body?.get("code")?.asString()
                "$scope on ${route.first} $path: $answered".takeUnless { answered == expected }
            }
            otherwise.assert().isEmpty()
        }
    }

    /** The members a route takes are those its operation lists, and it refuses any other before it does anything. */
    @Test
    fun `every operator's route with a body should refuse a member its document does not list, naming it`() {
        val document = json.valueToTree<JsonNode>(ManifestOpenApi.write(cartManifest(), OpenApiOptions.of(ops = true)))
        val routes = routesOf(operatorRoutes)
        val documented = document["paths"].properties().filter { (path, _) -> path.startsWith("/wow/ops/") }
            .flatMap { (path, item) -> item.propertyNames().map { HttpMethod.valueOf(it.uppercase()) to path } }
        routes.assert().containsExactlyInAnyOrderElementsOf(documented)
        val bodies = routes.filter { (method, _) -> method == HttpMethod.POST }
        bodies.assert().hasSize(9)
        bodies.forEach { route ->
            val operation = document["paths"][route.second]["post"]
            val schema = operation["requestBody"]["content"]["application/json"]["schema"]
            schema.path("additionalProperties").asString().assert().describedAs(route.second).isEqualTo("false")
            val refused = send(operatorRoutes, route, "", body = """{"misspelt":null}""")
            refused.assertUnknownMember("misspelt")
            val listed = schema["properties"].propertyNames()
            refused.body!!["detail"].asString().substringAfter("which takes ").removeSuffix(".").split(", ")
                .assert().describedAs(route.second).containsExactlyInAnyOrderElementsOf(listed)
            listed.forEach { member ->
                val taken = send(operatorRoutes, route, "", body = """{"$member":null}""")
                taken.body!!.path("violations").toList().assert().describedAs("$member of ${route.second}").isEmpty()
            }
        }
    }

    @Test
    fun `every public route should refuse an unknown Wow header and the internal port's headers, the operator's too`() {
        // Each row: a header, and the status and code every public route refuses it with, before any route reads the
        // request (#8636): the operator's routes went around the port's filter.
        val rows = listOf(
            Triple("Wow-Wiat" to "committed", 400, FrameworkCodes.REQUEST_MALFORMED),
            Triple(WowHeaders.CALL to "{}", 403, FrameworkCodes.AUTH_FORBIDDEN),
            Triple(WowHeaders.REVEAL to WowHeaders.REVEAL_DISPLAY, 403, FrameworkCodes.AUTH_FORBIDDEN),
            Triple(WowHeaders.SERVICE to "shop-service", 403, FrameworkCodes.AUTH_FORBIDDEN),
        )
        val passed = rows.flatMap { (header, status, code) ->
            routers.flatMap { routes -> routesOf(routes).map { route -> routes to route } }
                .filterNot { (_, route) -> route.second.endsWith("/**") }
                .mapNotNull { (routes, route) ->
                    val answer = send(routes, route, "", mapOf(header))
                    val answered = answer.body?.get("code")?.asString()
                    "${header.first} on ${route.first} ${route.second}: ${answer.status} $answered"
                        .takeUnless { answer.status == status && answered == code }
                }
        }
        passed.assert().isEmpty()
    }

    @Test
    fun `every public route should refuse matrix parameters, the operator's too`() {
        val passed = routers.flatMap { routes -> routesOf(routes).map { route -> routes to route } }
            .filterNot { (_, route) -> route.second.endsWith("/**") }
            .mapNotNull { (routes, route) ->
                val answer = send(routes, route, "", matrix = ";x=1")
                val code = answer.body?.get("code")?.asString()
                "${route.first} ${route.second}: ${answer.status} $code"
                    .takeUnless { answer.status == 400 && code == FrameworkCodes.REQUEST_MALFORMED }
            }
        passed.assert().isEmpty()
    }

    /**
     * Which paths have a route is told to an authenticated caller alone: without credentials, whatever a request
     * carries is answered as on a path of the context no route takes, or as on every path for the operator's routes.
     */
    @Test
    fun `without credentials every public route should answer as a path that has none does`() {
        val unknown = HttpMethod.GET to "/$CONTEXT/no-such-route"
        val rows = listOf(
            "" to emptyMap(),
            "" to mapOf(WowHeaders.SCOPE to "owner"),
            "" to mapOf(WowHeaders.SCOPE to "tenant=(\"a\" \"b\")"),
            "?unknown=1" to emptyMap(),
            "?unknown=1" to mapOf(WowHeaders.SCOPE to "owner"),
            "" to mapOf("Content-Type" to "text/plain"),
            "" to mapOf("Accept" to "application/xml"),
            "" to mapOf("Wow-Wait" to "nowhere", "If-Match" to "nothing"),
            "" to mapOf("Wow-Wiat" to "committed"),
        )
        val told = rows.flatMap { (query, headers) ->
            // Whatever the method, a read's answer differing from a write's in its Cache-Control.
            val none = listOf(HttpMethod.GET, HttpMethod.POST, HttpMethod.DELETE).associateWith { method ->
                send(routers.first(), method to unknown.second, query, headers, user = null).told()
            }
            routers.flatMap { routes -> routesOf(routes).map { route -> routes to route } }
                .filterNot { (_, route) -> route.second.endsWith("/**") }
                .mapNotNull { (routes, route) ->
                    val answer = send(routes, route, query, headers, user = null)
                    "$query $headers on ${route.first} ${route.second}: ${answer.status} ${answer.body}"
                        .takeUnless { answer.told() == none.getValue(route.first) }
                }
        }
        told.assert().isEmpty()
        send(routers.first(), unknown, "?unknown=1", user = null).status.assert().isEqualTo(401)
        // A dataset's path that names none is told from one that does by its caller alone.
        val nameless = HttpMethod.GET to "/wow/dataset/%20/sales/query"
        send(datasetNode.routes, nameless, "?unknown=1", user = null).status.assert().isEqualTo(401)
        send(datasetNode.routes, nameless, "").status.assert().isEqualTo(404)
        send(datasetNode.routes, nameless, "?unknown=1").status.assert().isEqualTo(400)
        // Once the caller is known, such a path is the 404 it was.
        send(routers.first(), unknown, "?unknown=1", mapOf(WowHeaders.SCOPE to "owner")).status.assert().isEqualTo(404)
    }

    /** What an answer tells: its status, its body and its headers. */
    private fun Answer.told() = Triple(status, body, headers.headerNames().associateWith { headers.get(it) })

    /**
     * The code a route refuses a query parameter it does not read with, by its family, as the reference's table goes:
     * the read side's (a query, a descriptor, a dataset, a state read or trace) `wow.query.invalid`, a service route's
     * `wow.route.malformed`, every other (a command, a document, an operator's route) `wow.request.malformed`.
     */
    private fun codeOf(path: String): String = when {
        path.startsWith(WowPaths.DATASETS) || path.endsWith("/query") -> FrameworkCodes.QUERY_INVALID
        path.endsWith("/${WowPaths.STATE}") || path.endsWith("/${WowPaths.TRACE}") -> FrameworkCodes.QUERY_INVALID
        path.startsWith("/$CONTEXT/relay/") -> FrameworkCodes.ROUTE_MALFORMED
        else -> FrameworkCodes.REQUEST_MALFORMED
    }

    /** [route] of [routes] sent with [query] and [headers], its path variables named, a body where it takes one. */
    private fun send(
        routes: RouterFunction<ServerResponse>,
        route: Pair<HttpMethod, String>,
        query: String,
        headers: Map<String, String> = emptyMap(),
        matrix: String = "",
        user: String? = "alice",
        body: String? = null,
    ): Answer {
        val (method, pattern) = route
        val path = pattern
            .replace("{context}", dataset.context)
            .replace("{dataset}", dataset.name)
            .replace("{how}", "plain")
            .replace(Regex("\\{[^}]+}"), "c-1")
        val sent = body ?: if (path.endsWith("/query")) """{"kind":"list","filter":{"op":"match-all"}}""" else "{}"
        val client = WebTestClient.bindToRouterFunction(routes).build()
        return client.method(method).uri(URI.create(path + matrix + query)).headers { http ->
            if (user != null) {
                http.set("X-User", user)
                http.set(MatrixCallers.HEADER, user)
            }
            if (method != HttpMethod.GET) http.set("Content-Type", "application/json")
            headers.forEach { (name, value) -> http.set(name, value) }
        }.let { spec -> if (method == HttpMethod.GET) spec else spec.bodyValue(sent) }.answer()
    }

    /** Each route of [routes], by its method (`GET` for one that names none) and its path pattern. */
    private fun routesOf(routes: RouterFunction<*>): List<Pair<HttpMethod, String>> {
        val found = mutableListOf<Pair<HttpMethod, String>>()
        routes.accept(
            object : RouterFunctions.Visitor {
                override fun startNested(predicate: RequestPredicate) = error("No public route nests: $predicate")
                override fun endNested(predicate: RequestPredicate) = Unit
                override fun route(predicate: RequestPredicate, handlerFunction: HandlerFunction<*>) {
                    val verbs = mutableSetOf<HttpMethod>()
                    var path: String? = null
                    predicate.accept(
                        object : RequestPredicates.Visitor {
                            override fun method(methods: Set<HttpMethod>) {
                                verbs += methods
                            }

                            override fun path(pattern: String) {
                                path = pattern
                            }

                            override fun pathExtension(extension: String) = Unit
                            override fun header(name: String, value: String) = Unit
                            override fun queryParam(name: String, value: String) = Unit
                            override fun version(version: String) = Unit
                            override fun startAnd() = Unit
                            override fun and() = Unit
                            override fun endAnd() = Unit
                            override fun startOr() = Unit
                            override fun or() = Unit
                            override fun endOr() = Unit
                            override fun startNegate() = Unit
                            override fun endNegate() = Unit
                            override fun unknown(predicate: RequestPredicate) =
                                error("An unknown predicate: $predicate")
                        },
                    )
                    val pattern = checkNotNull(path) { "A route without a path: $predicate" }
                    verbs.ifEmpty { setOf(HttpMethod.GET) }.forEach { found += it to pattern }
                }

                override fun resources(lookupFunction: Function<ServerRequest, Mono<Resource>>) = Unit

                override fun attributes(attributes: Map<String, Any>) = Unit
                override fun unknown(routerFunction: RouterFunction<*>) =
                    error("A router no visitor sees: $routerFunction")
            },
        )
        check(found.isNotEmpty()) { "No route found in $routes" }
        return found
    }
}
