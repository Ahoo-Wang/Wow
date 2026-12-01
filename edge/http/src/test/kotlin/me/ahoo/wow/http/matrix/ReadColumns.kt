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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.PeerClients
import me.ahoo.wow.client.PeerMode
import me.ahoo.wow.client.RoutedQueryApi
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.http.Answer
import me.ahoo.wow.http.CONTEXT
import me.ahoo.wow.http.HttpNode
import me.ahoo.wow.http.ItemAdded
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.cartModel
import me.ahoo.wow.http.cartType
import me.ahoo.wow.http.get
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.http.matrix.ReadAnswer.Allowed
import me.ahoo.wow.http.matrix.ReadAnswer.Refused
import me.ahoo.wow.http.peerReadRoutes
import me.ahoo.wow.http.post
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.queryManifest
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.runtime.matrix.MatrixKey
import me.ahoo.wow.spi.log.EventStreamRecord
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The entries a read comes in by (#7610), each driven as its users drive it. The state read reads the cart `c-1`;
 * every other entry lists the cart's snapshots, matching all.
 */
enum class ReadColumn(override val key: String) : MatrixKey {
    /** `GET /shop/cart/c-1/state`, the caller and its `Wow-Scope` in the request's headers. */
    STATE_READ_ROUTE("state-read-route"),

    /** `POST /shop/cart/snapshot/query`, the same headers. */
    QUERY_ROUTE("query-route"),

    /** A service route's handler listing through `call.queries`, the `Wow-Scope` on the route. */
    SERVICE_ROUTE_QUERIES("service-route-queries"),

    /** The node's own `QueryApi` (`InProcessQueryApi`), as the caller. */
    IN_PROCESS("in-process"),

    /**
     * A service's own `QueryApi` reading the node as a peer through the Kotlin client in user mode
     * (`RoutedQueryApi.of(caller, target)`): the caller's credential forwarded to the public routes, the target as
     * `Wow-Scope`.
     */
    KOTLIN_CLIENT_USER("kotlin-client-user"),

    /**
     * The same through the Kotlin client in service mode: on the internal read routes, the caller and the target
     * asserted as `Wow-Call`'s root.
     */
    KOTLIN_CLIENT_SERVICE("kotlin-client-service"),
    ;

    override fun toString(): String = key

    companion object {
        /** The entries whose read names no target: `QueryApi.of(caller)` in process. */
        val WITHOUT_TARGET: List<ReadColumn> = listOf(IN_PROCESS)

        /** The entries on the public port, which takes no service identity. */
        val PUBLIC: List<ReadColumn> = listOf(STATE_READ_ROUTE, QUERY_ROUTE, SERVICE_ROUTE_QUERIES, KOTLIN_CLIENT_USER)
    }
}

/**
 * What [column] answers for [case], on a fresh [ReadNode] of the case's tenant policy.
 *
 * - A list (five entries) reads in what the store was asked: the tenant, owner and space of the filter the store's
 *   backend received, the scope `ScopeQueryPolicy` ANDs to every query ([scopeOf]).
 * - The state read reads in the tenant of the ref the state was read at, and as the owner and space of the query caller
 *   the visibility check admitted: the store is asked the ref alone, and the state handler compares the caller's scope
 *   with the state's after the load. The cart is seeded where [case] expects the read to land, so that a state is there
 *   to admit; an entry that reads elsewhere finds none, or another scope's, and answers not found.
 * - A refusal is its code and message, as the entry answers them.
 */
fun readOf(case: ReadCase, column: ReadColumn): ReadAnswer {
    val node = ReadNode(case)
    return when (column) {
        ReadColumn.STATE_READ_ROUTE ->
            node.overHttp(node.http.get("/$CONTEXT/cart/$CART/state", null, headersOf(case))) { state ->
                val admitted = node.admitted.single().principal
                Allowed(state.body!!["tenantId"].asString(), admitted.ownerId, admitted.spaceId)
            }
        ReadColumn.QUERY_ROUTE ->
            node.overHttp(node.http.post("/$CONTEXT/cart/snapshot/query", LIST, null, headersOf(case))) { node.asked() }
        ReadColumn.SERVICE_ROUTE_QUERIES ->
            node.overHttp(node.http.post("/$CONTEXT/reads", null, null, headersOf(case))) { node.asked() }
        // In process, a refusal is the problem of the read side's own error: its message is the detail.
        ReadColumn.IN_PROCESS -> node.listing({ it.message.orEmpty() }) { node.api.of(case.row.sender) }
        ReadColumn.KOTLIN_CLIENT_USER -> node.overClient(case, user = true)
        ReadColumn.KOTLIN_CLIENT_SERVICE -> node.overClient(case, user = false)
    }
}

private const val LIST = """{"kind":"list","filter":{"op":"match-all"}}"""

private fun headersOf(case: ReadCase): Map<String, String> =
    mapOf(MatrixCallers.HEADER to case.row.caller) + case.row.scope?.let { mapOf(WowHeaders.SCOPE to it) }.orEmpty()

/**
 * A node of [case]'s tenant policy whose cart is read: its snapshots from a store in memory, whose backend keeps the
 * filter of every query it is asked ([asked]), through one query engine the routes, the service route `reads`
 * (`call.queries`) and the node's own [api] share, with a policy of the cart's snapshots that keeps every query caller
 * it admits ([admitted]); its log holds the cart where [case] expects a read to land.
 */
private class ReadNode(case: ReadCase) {
    private val filters = CopyOnWriteArrayList<FilterExpression>()
    val admitted = CopyOnWriteArrayList<QueryCaller>()

    private val storage = InMemoryQueryStorage()
    private val engine = QueryEngine.Builder(readManifest)
        .snapshots(QueryBindings<AggregateType> { type -> storage.binding(type).recording(filters) })
        .tenants(case.row.tenants)
        .policies(
            listOf(
                QueryPolicy { caller, _ ->
                    admitted += caller
                    MatchAllFilter
                },
            ),
        )
        .build()
    val api = InProcessQueryApi(engine, ReadModels.NONE)
    val http = HttpNode(
        manifest = readManifest,
        callers = MatrixCallers.resolver,
        tenants = case.row.tenants,
        serviceRoutes = ServiceRoutes(listOf(reads), queries = api),
    ) { HttpQueries.of(engine, displayShared = true) }

    init {
        (case.expected as? Allowed)?.let { seed(it) }
    }

    /** Where the one query the store was asked reads. */
    fun asked(): Allowed = scopeOf(filters.single())

    /** [answer] read as a list or a state, by [allowed]; its problem's code and detail otherwise. */
    fun overHttp(answer: Answer, allowed: (Answer) -> Allowed): ReadAnswer = if (answer.status == 200) {
        allowed(answer)
    } else {
        Refused(answer.body!!["code"].asString(), answer.body["detail"].asString())
    }

    /**
     * The list of the cart's snapshots through the queries [queries] gives, read as the store was asked; a problem's
     * code and [detail]: by default the client's wording of a peer's problem ([detailOf]).
     */
    fun listing(detail: (WowProblemException) -> String = ::detailOf, queries: () -> Queries): ReadAnswer = try {
        runBlocking { queries().snapshots(cartType).list(ListQuery(MatchAllFilter)).toList() }
        asked()
    } catch (refused: WowProblemException) {
        Refused(refused.code, detail(refused))
    } catch (refused: RuntimeException) {
        // A refusal of the read side in process is a query error, its code beside its message.
        val error = refused as? QueryError ?: throw refused
        Refused(error.errorCode, refused.message.orEmpty())
    }

    /**
     * The Kotlin client listing as [case]'s caller, in user mode ([user]: the caller's credential to the public routes)
     * or in service mode (on the internal read routes as [SERVICE], the caller asserted as the read's root).
     */
    fun overClient(case: ReadCase, user: Boolean): ReadAnswer = InternalServer(http.routes).use { public ->
        val services = DeclaredServices.resolver(TENANT)
        val internalRoutes = peerReadRoutes(http.manifest, http.gateway, services, http.httpQueries, http.reads)
        InternalServer(internalRoutes).use { internal ->
            val client = WowClient.builder()
                .endpoints(
                    EndpointResolver.of(
                        mapOf(CONTEXT to URI.create("http://${public.address}")),
                        mapOf(CONTEXT to URI.create("http://${internal.address}")),
                    ),
                )
                .apply {
                    val credential = UserCredential { mapOf(MatrixCallers.HEADER to case.row.caller) }
                    if (user) user(credential) else service(serviceOf(case.row.sender))
                }
                .contracts(listOf(ManifestFragment(CONTEXT, http.manifest)))
                .build()
            // The node read as a peer, as a service's own QueryApi reads one: in the row's target when it names one.
            val mode = if (user) PeerMode.USER else PeerMode.SERVICE
            val peers = PeerClients(
                modes = mapOf(CONTEXT to mode),
                local = emptySet(),
                contracts = setOf(CONTEXT),
                service = lazyOf(client),
                user = lazyOf(client),
                defaultMode = mode,
                serviceName = SERVICE,
            )
            val routed = RoutedQueryApi(api, peers, emptySet())
            val sender = case.row.sender
            listing { case.row.target?.let { routed.of(sender, sender, it) } ?: routed.of(sender) }
        }
    }

    /** The cart, committed once in [where]'s tenant and scope, as the kernel would append it. */
    private fun seed(where: Allowed) = runBlocking {
        http.log.append(
            EventStreamRecord(
                ref = cartType.ref(checkNotNull(where.tenant), CART),
                version = 1,
                commandId = "cmd-1",
                requestId = "req-1",
                commandType = "shop.cart.AddItem",
                commitTime = 1000L,
                events = listOf(EventCodec().encode(cartModel, ItemAdded("apple", 1))),
                scope = Scope(where.owner, where.space),
            ),
        )
    }
}

/** [queryManifest] with the service route `reads`, `POST /shop/reads`. */
private val readManifest: Manifest = queryManifest().let { manifest ->
    val context = manifest.contexts.single()
    manifest.copyWith(
        contexts = listOf(
            context.copyWith(
                routes = listOf(ServiceRouteManifest(name = "reads", route = RouteManifest("POST", "/$CONTEXT/reads"))),
            ),
        ),
    )
}

/** The service route `reads`: lists the cart's snapshots through `call.queries`. */
private val reads = object : ServiceRouteHandler {
    override val context: String = CONTEXT
    override val name: String = "reads"

    override suspend fun handle(call: RouteCall, request: RouteRequest): Any =
        call.queries.snapshots(cartType).list(ListQuery(MatchAllFilter)).toList().size
}

/** This binding, its backend keeping in [filters] the filter of every query it is asked. */
private fun QueryBackendBinding<QueryBackend>.recording(filters: MutableList<FilterExpression>) =
    QueryBackendBinding(Recording(backend, filters), storage)

private class Recording(private val backend: QueryBackend, private val filters: MutableList<FilterExpression>) :
    QueryBackend by backend {
    override fun stream(query: AdmittedQuery<ListQuery>) = backend.stream(query.also { filters += it.query.filter })

    override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
        backend.page(query.also { filters += it.query.filter }, window)

    override suspend fun count(query: AdmittedQuery<CountQuery>): Long =
        backend.count(query.also { filters += it.query.filter })

    override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow) =
        backend.aggregate(query.also { filters += it.query.filter }, window)
}

/** Where [filter] reads: its tenant, owner and space restrictions, alone or ANDed at any depth. */
private fun scopeOf(filter: FilterExpression): Allowed {
    val parts = generateSequence(listOf(filter)) { level ->
        level.filterIsInstance<AndFilter>().flatMap { it.operands }.takeIf { it.isNotEmpty() }
    }.flatten().toList()
    fun one(values: List<String>) =
        values.distinct().also { check(it.size <= 1) { "$filter reads in $it" } }.singleOrNull()
    return Allowed(
        one(parts.filterIsInstance<TenantIdFilter>().map { it.value }),
        one(parts.filterIsInstance<OwnerIdFilter>().map { it.value }),
        one(parts.filterIsInstance<SpaceIdFilter>().map { it.value }),
    )
}
