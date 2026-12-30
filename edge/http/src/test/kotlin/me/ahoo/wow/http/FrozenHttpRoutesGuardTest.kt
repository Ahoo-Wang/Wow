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
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.internal.InternalHttp
import me.ahoo.wow.http.internal.StandbyControl
import me.ahoo.wow.http.internal.accessResolveRoutes
import me.ahoo.wow.http.internal.internalRoutes
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.RouteParameterManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.runtime.cluster.ClusterChannelHandler
import me.ahoo.wow.runtime.cluster.ClusterMembers
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.core.io.Resource
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.HandlerFunction
import org.springframework.web.reactive.function.server.RequestPredicate
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import reactor.core.publisher.Mono
import java.nio.file.Path
import java.util.function.Function
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Golden fail-on-change guard for frozen non-experimental HTTP routes, internal/node control routes, and header names
 * (#8631):
 * - Walks every route registered on the public [wowRoutes] router via [RouterFunctions.Visitor] and asserts exact
 *   bidirectional parity with `GET /wow/openapi` (excluding experimental ops surfaces, and the context 404 catch-all).
 * - Pins the sorted public route inventory and OpenAPI operationIds in a golden snapshot.
 * - Pins the frozen internal/node route paths and wire payloads (`GET /wow/internal/members`,
 *   `POST /wow/internal/access/resolve`, `GET /wow/node/standby`, `POST /wow/node/activate`, plus the forward, parked
 *   and signals paths) and frozen `Wow-*` header names (`Wow-Call`, `Wow-Reveal`, etc.).
 *
 * Only before `10.0.0` does `-Dwow-test.snapshot.update=true` rewrite `frozen/http-routes.json` after a deliberate
 * route change. From `10.0.0` on that file stays as it is (`pr-rules.mjs`): for an additive change, copy it to
 * `frozen/<x.Y.0>/http-routes.json` of the next minor, point [GOLDEN_DIR] there and rewrite the copy.
 * `breaking-label.mjs` compares a new copy with the golden file before it.
 */
class FrozenHttpRoutesGuardTest {
    @Test
    fun `every served non-experimental public HTTP route should be documented in OpenAPI and match the frozen golden`() {
        val snapshots = InMemoryQueryStorage()
        val manifest = fullPublicManifest()
        val node = HttpNode(
            manifest = manifest,
            aggregates = listOf(basketModel),
            authorizer = operatorsOnly,
            jobs = listOf(REPORT_JOB),
            rebuilds = true,
            serviceRoutes = ServiceRoutes(listOf(routeHandler("summary"), routeHandler("addNote"))),
        ) { log ->
            HttpQueries(
                snapshots = listOf(cartSnapshots(snapshots, manifest = manifest)),
                events = listOf(cartEvents(log, manifest = manifest)),
                datasets = datasets(),
                displayShared = false,
            )
        }

        val servedRoutes = collectRoutes(node.routes)
            .filterNot { (_, path) -> path.endsWith("/**") }
            .filterNot { (_, path) -> isExperimental(path) }
            .toSortedSet(compareBy({ it.second }, { it.first }))

        val document = node.get(WowPaths.OPENAPI, user = OPERATOR).body!!
        val documentedOperations = linkedMapOf<String, String>()
        val documentedRoutes = sortedSetOf<Pair<String, String>>(compareBy({ it.second }, { it.first }))
        document["paths"].properties().forEach { (path, pathItem) ->
            isExperimental(path).assert().describedAs("Non-experimental OpenAPI should not contain $path").isFalse()
            pathItem.properties().forEach { (method, operation) ->
                val pair = method.uppercase() to path
                documentedRoutes += pair
                documentedOperations["${pair.first} ${pair.second}"] = operation["operationId"].asString()
            }
        }

        (servedRoutes - documentedRoutes).assert()
            .describedAs("Served public HTTP routes missing from GET /wow/openapi")
            .isEmpty()
        (documentedRoutes - servedRoutes).assert()
            .describedAs("OpenAPI operations not registered on wowRoutes")
            .isEmpty()

        val golden = linkedMapOf<String, Any?>(
            "headers" to frozenHeaders(),
            "public_routes" to documentedOperations.toSortedMap(),
            "internal_and_node_routes" to verifyInternalAndNodeRoutes(),
        )
        val rendered = WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(golden) + "\n"
        assertGolden(rendered, GOLDEN_DIR.resolve("http-routes.json"))
    }

    private fun frozenHeaders(): Map<String, String> = linkedMapOf(
        "request_id" to WowHeaders.REQUEST_ID,
        "wait" to WowHeaders.WAIT,
        "wait_timeout" to WowHeaders.WAIT_TIMEOUT,
        "scope" to WowHeaders.SCOPE,
        "space" to WowHeaders.SPACE,
        "call" to WowHeaders.CALL,
        "service" to WowHeaders.SERVICE,
        "reveal" to WowHeaders.REVEAL,
        "reveal_display" to WowHeaders.REVEAL_DISPLAY,
        "if_match" to WowHeaders.IF_MATCH,
        "etag" to WowHeaders.ETAG,
        "freshness" to WowHeaders.FRESHNESS,
    )

    private fun verifyInternalAndNodeRoutes(): Map<String, Any?> {
        val router = buildInternalRouter()
        val accessRouter = buildAccessResolveRouter()
        val registered = (collectRoutes(router) + collectRoutes(accessRouter))
            .map { (method, path) -> "$method $path" }
            .sorted()

        val client = WebTestClient.bindToRouterFunction(router).build()
        val membersBody = client.get().uri(InternalHttp.MEMBERS_PATH)
            .header(WowHeaders.SERVICE, "peer-service")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java).returnResult().responseBody!!
        val standbyBeforeBody = client.get().uri(InternalHttp.STANDBY_PATH)
            .header(WowHeaders.SERVICE, "shop-service")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java).returnResult().responseBody!!
        val activateBody = client.post().uri(InternalHttp.ACTIVATE_PATH)
            .header(WowHeaders.SERVICE, "shop-service")
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .bodyValue("""{"by":"operator-1","reason":"cut-over"}""")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java).returnResult().responseBody!!

        return linkedMapOf(
            "paths" to linkedMapOf(
                "forward" to InternalHttp.FORWARD_PATH,
                "parked" to InternalHttp.PARKED_PATH,
                "signals" to InternalHttp.SIGNALS_PATH,
                "members" to InternalHttp.MEMBERS_PATH,
                "access_resolve" to InternalHttp.ACCESS_RESOLVE_PATH,
                "standby" to InternalHttp.STANDBY_PATH,
                "activate" to InternalHttp.ACTIVATE_PATH,
            ),
            "registered" to registered,
            "members_response" to WowJson.mapper.readTree(membersBody),
            "access_resolve_response" to WowJson.mapper.readTree(verifyAccessResolve(accessRouter)),
            "standby_before_response" to WowJson.mapper.readTree(standbyBeforeBody),
            "activate_response" to WowJson.mapper.readTree(activateBody),
        )
    }

    private fun buildInternalRouter(): RouterFunction<ServerResponse> {
        var standby = true
        val standbyControl = object : StandbyControl {
            override fun status(): StandbyControl.Status = StandbyControl.Status(
                node = "node-1",
                standby = standby,
                activatedAt = if (standby) null else 1_760_950_800_000L,
                activatedBy = if (standby) null else "operator-1",
                reason = if (standby) null else "cut-over",
            )

            override suspend fun activate(by: String, reason: String?): StandbyControl.Status {
                standby = false
                return status()
            }
        }
        val members = ClusterMembers(
            service = "shop-service",
            members = listOf(
                ClusterMembers.NodeEndpoint("node-1", "10.0.0.1:9090"),
                ClusterMembers.NodeEndpoint("node-2", "10.0.0.2:9090"),
            ),
        )
        return internalRoutes(
            forward = ClusterChannelHandler { ForwardReply.refused("test") },
            signals = {},
            service = "shop-service",
            standby = standbyControl,
            members = { members },
        )
    }

    private fun buildAccessResolveRouter(): RouterFunction<ServerResponse> {
        val manifest = queryManifest()
        return accessResolveRoutes(
            manifest = manifest,
            access = AccessPolicies.of(manifest, setOf(CONTEXT), emptyList(), { emptyList() }),
            callerResolver = CallerResolver {
                Caller.of(tenantId = "t-1", scope = Scope(ownerId = "alice"), subject = "alice")
            },
        )
    }

    private fun verifyAccessResolve(accessRouter: RouterFunction<ServerResponse>): String =
        WebTestClient.bindToRouterFunction(accessRouter).build()
            .post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .bodyValue(
                """{"requests":[{"aggregate":"shop.cart","queryType":"list"},""" +
                    """{"aggregate":"shop.unknown","queryType":"list"}]}""",
            )
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java).returnResult().responseBody!!

    private fun collectRoutes(router: RouterFunction<ServerResponse>): Set<Pair<String, String>> {
        val routes = linkedSetOf<Pair<String, String>>()
        router.accept(
            object : RouterFunctions.Visitor {
                override fun startNested(predicate: RequestPredicate) = Unit
                override fun endNested(predicate: RequestPredicate) = Unit
                override fun route(predicate: RequestPredicate, handlerFunction: HandlerFunction<*>) {
                    val methods = linkedSetOf<String>()
                    val paths = linkedSetOf<String>()
                    predicate.accept(
                        object : RequestPredicates.Visitor {
                            override fun method(httpMethods: Set<HttpMethod>) {
                                httpMethods.forEach { methods += it.name() }
                            }

                            override fun path(pattern: String) {
                                paths += pattern
                            }

                            @Suppress("OVERRIDE_DEPRECATION")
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
                            override fun unknown(predicate: RequestPredicate) = Unit
                        },
                    )
                    if (paths.isNotEmpty()) {
                        val effectiveMethods = methods.ifEmpty { setOf("*") }
                        effectiveMethods.forEach { method ->
                            paths.forEach { path -> routes += method to path }
                        }
                    }
                }

                override fun resources(lookupFunction: Function<ServerRequest, Mono<Resource>>) = Unit
                override fun attributes(attributes: Map<String, Any>) = Unit
                override fun unknown(routerFunction: RouterFunction<*>) = Unit
            },
        )
        return routes
    }

    /** Whether [path] is one of the ops routes, the only public ones that are `@ExperimentalWowApi` (D374). */
    private fun isExperimental(path: String): Boolean = path.startsWith("/wow/ops")

    /** One dataset kept in memory: its routes are mounted, and documented, as on any node that serves a dataset. */
    private fun datasets(): DatasetQueryGateways {
        val rows = InMemoryDatasetStorage()
        val datasets = QueryDatasets(
            listOf(
                QueryDataset.of(DatasetName.of(CONTEXT, "sales")) {
                    tenant("tenant_id")
                    owner("owner_id")
                    identity("id")
                    storage(InMemoryDatasetStorage.binding("sales"))
                    listOf("id", "tenant_id", "owner_id").forEach { name ->
                        field(name) {
                            types(QueryValueType.STRING)
                            nullable(false)
                        }
                    }
                },
            ),
        )
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = rows, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        return DatasetQueryGateways.of(
            datasets,
            catalog,
            rows,
            policies = listOf(
                ScopeQueryPolicy(ownerships = QueryOwnership.OWNERS, restrictions = OwnerRestrictions.BY_OWNERSHIP),
            ),
            freshness = { FreshnessSignal.CURRENT },
        )
    }

    private fun routeHandler(name: String): ServiceRouteHandler = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = name
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any? = mapOf("route" to name)
    }

    private fun fullPublicManifest(): Manifest = queryManifest().let { manifest ->
        fun command(name: String, creation: Creation) = CommandManifest(
            name = name,
            schema = Manifest.schemaRef(name),
            creation = creation,
            routes = CommandRoutes.of(CONTEXT, "basket", name, creation, unaddressed = true),
        )
        val basket = AggregateManifest(
            name = "basket",
            state = StateManifest(Manifest.schemaRef("Basket")),
            commands = listOf(command("OpenBasket", Creation.REQUIRED)) +
                Lifecycle.COMMANDS.filterValues { it != TransferOwner::class.java }.keys.sorted().map {
                    SystemCommands.lifecycle(CONTEXT, "basket", it, owned = true)
                },
            events = listOf(EventManifest("BasketOpened", schema = Manifest.schemaRef("BasketOpened"))),
            idSource = AggregateIdSource.OWNER,
        )
        val serviceRoutes = listOf(
            ServiceRouteManifest(
                name = "summary",
                route = RouteManifest("GET", "/$CONTEXT/summaries/{day}"),
                parameters = listOf(
                    RouteParameterManifest(
                        "day",
                        RouteParameterManifest.Location.PATH,
                        mapOf("type" to "string"),
                    ),
                ),
                response = mapOf("type" to "object"),
            ),
            ServiceRouteManifest(
                name = "addNote",
                route = RouteManifest("POST", "/$CONTEXT/notes"),
                request = Manifest.refSchema("Note"),
            ),
        )
        manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates + basket,
                    routes = serviceRoutes,
                )
            },
            defs = manifest.defs + mapOf(
                "Basket" to mapOf("type" to "object", "properties" to mapOf("items" to mapOf("type" to "integer"))),
                "OpenBasket" to mapOf("type" to "object", "properties" to mapOf("note" to mapOf("type" to "string"))),
                "BasketOpened" to mapOf("type" to "object", "properties" to mapOf("note" to mapOf("type" to "string"))),
                "Note" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("text" to mapOf("type" to "string")),
                    "required" to listOf("text"),
                ),
            ),
        )
    }

    data class OpenBasket(val note: String = "")
    data class BasketOpened(val note: String)
    class Basket {
        var items = 0
    }

    private val basketModel = aggregate<Basket>(CONTEXT, "basket") {
        id(AggregateIdSource.OWNER)
        initial { Basket() }
        decide<OpenBasket>(Creation.REQUIRED) { _, body -> Decision.events(BasketOpened(body.note)) }
        evolve<BasketOpened> { }
    }

    private fun assertGolden(actual: String, file: Path) {
        if (UPDATE) {
            file.parent.createDirectories()
            file.writeText(actual)
            return
        }
        if (!file.exists()) {
            throw AssertionError("Missing golden file $file: run with -D$UPDATE_PROP=true to write it.")
        }
        actual.assert().describedAs("Frozen HTTP routes guard $file (rewrite with -D$UPDATE_PROP=true)")
            .isEqualTo(file.readText())
    }

    private companion object {
        val REPORT_JOB = ScheduleJob("report", ScheduleRule.Cron("0 0 9 * * *"), JobScope.TENANT)
        const val UPDATE_PROP = "wow-test.snapshot.update"
        val UPDATE = System.getProperty(UPDATE_PROP).equals("true", ignoreCase = true)
        val GOLDEN_DIR: Path = Path.of("src/test/resources/frozen")
    }
}
