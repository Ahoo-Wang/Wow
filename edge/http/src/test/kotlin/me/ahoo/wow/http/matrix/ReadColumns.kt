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

import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.ReservedTargets
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.http.Answer
import me.ahoo.wow.http.CONTEXT
import me.ahoo.wow.http.Cart
import me.ahoo.wow.http.HttpNode
import me.ahoo.wow.http.ItemAdded
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.cartModel
import me.ahoo.wow.http.cartType
import me.ahoo.wow.http.get
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.http.matrix.ReadAnswer.Allowed
import me.ahoo.wow.http.matrix.ReadAnswer.NotReached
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
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.test.matrix.MatrixKey
import me.ahoo.wow.test.routeCall
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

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

    /** The node's own `QueryApi` (`InProcessQueryApi`), as the caller (with its target when the row names one). */
    IN_PROCESS("in-process"),

    /**
     * The Kotlin client's `QueryApi` reading the node in user mode (`WowClient.queries.of(caller, target)`): the
     * caller's credential forwarded to the public routes, the target as `Wow-Scope`.
     */
    KOTLIN_CLIENT_USER("kotlin-client-user"),

    /**
     * The same through the Kotlin client in service mode: on the internal read routes, the caller and the target
     * asserted as `Wow-Call`'s root.
     */
    KOTLIN_CLIENT_SERVICE("kotlin-client-service"),

    /** `GET /shop/cart/c-1/state` on a node without the query engine: the edge's own read facade (#8454). */
    STATE_READ_WITHOUT_ENGINE("state-read-without-engine"),

    /**
     * The same state read on the internal port of a node without the query engine, through the Kotlin client in
     * service mode: the caller and the target asserted as `Wow-Call`'s root (#8454).
     */
    PEER_STATE_READ_WITHOUT_ENGINE("peer-state-read-without-engine"),

    /**
     * The test DSL's `routeCall` in the row's target, the node's reserved targets reserved, listing through its
     * `queries`, the node's own `QueryApi`: what a service route's test sees (#8454).
     */
    TEST_DSL_ROUTE_CALL("test-dsl-route-call"),
    ;

    override fun toString(): String = key

    companion object {
        /** The entries on the public port, which takes no service identity. */
        val PUBLIC: List<ReadColumn> =
            listOf(STATE_READ_ROUTE, QUERY_ROUTE, SERVICE_ROUTE_QUERIES, KOTLIN_CLIENT_USER, STATE_READ_WITHOUT_ENGINE)
    }
}

/**
 * What [column] answers for [case], on a fresh [ReadNode] of the case's tenant policy.
 *
 * - A list (six entries) reads in what the store was asked: the tenant, owner and space of the filter the store's
 *   backend received, the scope `ScopeQueryPolicy` ANDs to every query ([scopeOf]).
 * - The state read reads in the tenant of the ref the state was read at, and as the owner and space of the query caller
 *   the visibility check admitted, as the cart's ownership keeps them: the store is asked the ref alone, and the state
 *   handler compares the caller's scope with the state's after the load. Without the query engine nothing records
 *   the caller admitted: the state read reads where the state it answered is. The cart is seeded where [case] expects
 *   the read to land, so that a state is there to admit; an entry that reads elsewhere finds none, or another
 *   scope's, and answers not found.
 * - A cart the read does not reach is [NotReached]: a list that does not hold it, a state that is not found (#10304).
 * - A refusal is its code and message, as the entry answers them.
 */
fun readOf(case: ReadCase, column: ReadColumn): ReadAnswer {
    val node = ReadNode(case)
    return when (column) {
        ReadColumn.STATE_READ_ROUTE -> node.stateRead(case)
        ReadColumn.QUERY_ROUTE ->
            node.overHttp(node.http.post("/$CONTEXT/cart/snapshot/query", LIST, null, headersOf(case))) { node.asked() }
        ReadColumn.SERVICE_ROUTE_QUERIES ->
            node.overHttp(node.http.post("/$CONTEXT/reads", null, null, headersOf(case))) { node.asked() }
        // In process, a refusal is the problem of the read side's own error: its message is the detail.
        ReadColumn.IN_PROCESS -> node.listing({ it.message.orEmpty() }) {
            case.row.target?.let { node.api.of(case.row.sender, it) } ?: node.api.of(case.row.sender)
        }
        ReadColumn.KOTLIN_CLIENT_USER -> node.overClient(case, user = true)
        ReadColumn.KOTLIN_CLIENT_SERVICE -> node.overClient(case, user = false)
        ReadColumn.STATE_READ_WITHOUT_ENGINE -> ReadNode(case, withEngine = false).let { bare ->
            bare.overHttp(bare.http.get("/$CONTEXT/cart/$CART/state", null, headersOf(case))) { state ->
                val body = state.body!!
                Allowed(body["tenantId"].asString(), body["ownerId"].stringOrNull(), body["spaceId"].stringOrNull())
            }
        }
        ReadColumn.PEER_STATE_READ_WITHOUT_ENGINE -> ReadNode(case, withEngine = false).overClient(case, user = false) {
            val state = runBlocking { it.snapshots(cartType).state(CART) }
                ?: return@overClient NotReached
            Allowed(state.ref.tenantId, state.scope.ownerId, state.scope.spaceId)
        }
        ReadColumn.TEST_DSL_ROUTE_CALL -> node.routeCallListing(case)
    }
}

private fun tools.jackson.databind.JsonNode.stringOrNull(): String? = takeUnless { it.isNull }?.asString()

private const val LIST = """{"kind":"list","filter":{"op":"match-all"}}"""

private fun headersOf(case: ReadCase): Map<String, String> =
    mapOf(MatrixCallers.HEADER to case.row.caller) + case.row.scope?.let { mapOf(WowHeaders.SCOPE to it) }.orEmpty()

/**
 * A node of [case]'s tenant policy whose cart is read: its snapshots from a store in memory, whose backend keeps the
 * filter of every query it is asked and counts the carts it lists ([asked]), through one query engine the routes, the
 * service route `reads` (`call.queries`) and the node's own [api] share, with a policy of the cart's snapshots that keeps
 * every query caller it admits ([admitted]); its log and its store hold the cart where [case] expects a read to land.
 */
private class ReadNode(case: ReadCase, withEngine: Boolean = true) {
    private val filters = CopyOnWriteArrayList<FilterExpression>()
    private val listed = AtomicInteger()
    val admitted = CopyOnWriteArrayList<QueryCaller>()

    private val storage = InMemoryQueryStorage()
    private val manifest = readManifestOf(case.row.ownership, case.row.idSource)
    private val engine = QueryEngine.Builder(manifest)
        .snapshots(QueryBindings<AggregateType> { type -> storage.binding(type).recording(filters, listed) })
        .tenants(case.row.tenants)
        .accessPolicies(
            listOfNotNull(case.row.access),
            { state -> if (state == Cart::class.java) listOf(cartType) else emptyList() },
        )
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
        manifest = manifest,
        callers = MatrixCallers.resolver,
        tenants = case.row.tenants,
        serviceRoutes = ServiceRoutes(listOf(reads), queries = api),
        ownership = case.row.ownership,
        cart = { cartModel(it, ownership = case.row.ownership, idSource = case.row.idSource) },
        writePolicies = writePoliciesOf(case.row.access),
    ) { if (withEngine) HttpQueries.of(engine, displayShared = true) else HttpQueries.NONE }

    init {
        case.seededAt?.let { seed(it) }
    }

    /**
     * The state read of [case]: in the tenant of the state read, as the owner and space of the query caller the
     * visibility check admitted, as the state handler holds the caller to them by the cart's ownership; where a policy
     * governs the cart, which holds the caller to what it says instead, where the state it answered is.
     */
    fun stateRead(case: ReadCase): ReadAnswer =
        overHttp(http.get("/$CONTEXT/cart/$CART/state", null, headersOf(case))) { state ->
            val body = state.body!!
            if (case.row.access != null) {
                Allowed(body["tenantId"].asString(), body["ownerId"].stringOrNull(), body["spaceId"].stringOrNull())
            } else {
                val held = case.row.ownership.scopeOf(admitted.single().principal)
                Allowed(body["tenantId"].asString(), held.ownerId, held.spaceId)
            }
        }

    /** Where the one query the store was asked reads; [NotReached] when its answer does not hold the cart. */
    fun asked(): ReadAnswer = scopeOf(filters.single()).let { where -> if (listed.get() == 0) NotReached else where }

    /**
     * [answer] read as a list or a state, by [allowed]; [NotReached] for a state it does not find; its problem's code
     * and detail otherwise.
     */
    fun overHttp(answer: Answer, allowed: (Answer) -> ReadAnswer): ReadAnswer = if (answer.status == 200) {
        allowed(answer)
    } else if (answer.body!!["code"].asString() == FrameworkCodes.AGGREGATE_NOT_FOUND) {
        NotReached
    } else {
        Refused(answer.body["code"].asString(), answer.body["detail"].asString())
    }

    /**
     * The list of the cart's snapshots through the queries [queries] gives, read as the store was asked; a problem's
     * code and [detail]: by default the client's wording of a peer's problem ([detailOf]).
     */
    fun listing(detail: (WowProblemException) -> String = ::detailOf, queries: () -> Queries): ReadAnswer =
        answering(detail) {
            runBlocking { queries().snapshots(cartType).list(ListQuery(MatchAllFilter)).toList() }
            asked()
        }

    /**
     * The test DSL's `routeCall` of [case]'s caller in its target, the node's reserved targets reserved, listing
     * through its `queries`, the node's own [api]; a refusal as the read side's own error in process.
     */
    @OptIn(ExperimentalWowApi::class)
    fun routeCallListing(case: ReadCase): ReadAnswer = listing({ it.message.orEmpty() }) {
        routeCall(case.row.sender, case.row.target, ReservedTargets.of(RESERVED), queries = api).queries
    }

    /** What [read] answers; a problem's code and [detail] when it is refused. */
    private fun answering(
        detail: (WowProblemException) -> String = ::detailOf,
        read: () -> ReadAnswer,
    ): ReadAnswer = try {
        read()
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
    fun overClient(
        case: ReadCase,
        user: Boolean,
        read: (Queries) -> ReadAnswer = { queries ->
            runBlocking { queries.snapshots(cartType).list(ListQuery(MatchAllFilter)).toList() }
            asked()
        },
    ): ReadAnswer = InternalServer(http.routes).use { public ->
        val services = DeclaredServices.resolver(TENANT)
        val internalRoutes = peerReadRoutes(http.manifest, http.gateway, services, http.httpQueries, http.reads)
        InternalServer(internalRoutes).use { internal ->
            val endpoints = EndpointResolver.of(
                mapOf(CONTEXT to URI.create("http://${public.address}")),
                mapOf(CONTEXT to URI.create("http://${internal.address}")),
            )
            val contracts = listOf(ManifestFragment(CONTEXT, http.manifest))
            val client = if (user) {
                WowClient.openUser(
                    UserCredential { mapOf(MatrixCallers.HEADER to case.row.caller) },
                    endpoints,
                    contracts = contracts,
                )
            } else {
                WowClient.openService(serviceOf(case.row.sender), endpoints, contracts = contracts)
            }
            val sender = case.row.sender
            answering { read(case.row.target?.let { client.queries.of(sender, it) } ?: client.queries.of(sender)) }
        }
    }

    /** The cart, committed once in [where]'s tenant and scope, as the kernel would append it, and its snapshot. */
    private fun seed(where: Allowed) = runBlocking {
        val ref = cartType.ref(checkNotNull(where.tenant), CART)
        storage.save(
            SnapshotRecord(
                ref = ref,
                version = 1,
                schemaFingerprint = "fp",
                state = """{"items":1,"note":""}""",
                scope = Scope(where.owner, where.space),
                firstEventTime = 1000L,
                lastEventTime = 1000L,
            ),
        )
        http.log.append(
            EventStreamRecord(
                ref = ref,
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

/** [queryManifest] of a cart of [ownership] and [idSource] with the service route `reads`, `POST /shop/reads`. */
private fun readManifestOf(
    ownership: Ownership,
    idSource: AggregateIdSource,
): Manifest = queryManifest(ownership, idSource).let { manifest ->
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

/**
 * This binding, its backend keeping in [filters] the filter of every query it is asked, and counting in [listed] the
 * records its lists hold.
 */
private fun QueryBackendBinding<QueryBackend>.recording(
    filters: MutableList<FilterExpression>,
    listed: AtomicInteger,
) = QueryBackendBinding(Recording(backend, filters, listed), storage)

private class Recording(
    private val backend: QueryBackend,
    private val filters: MutableList<FilterExpression>,
    private val listed: AtomicInteger,
) : QueryBackend by backend {
    override fun stream(query: AdmittedQuery<ListQuery>) =
        backend.stream(query.also { filters += it.query.filter }).onEach { listed.incrementAndGet() }

    override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
        backend.page(query.also { filters += it.query.filter }, window)

    override suspend fun count(query: AdmittedQuery<CountQuery>): Long =
        backend.count(query.also { filters += it.query.filter })

    override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow) =
        backend.aggregate(query.also { filters += it.query.filter }, window)
}

/**
 * Where [filter] reads: its tenant, owner and space restrictions, the scope's or an access policy's, alone or ANDed at
 * any depth.
 */
private fun scopeOf(filter: FilterExpression): Allowed {
    val parts = generateSequence(listOf(filter)) { level ->
        level.filterIsInstance<AndFilter>().flatMap { it.operands }.takeIf { it.isNotEmpty() }
    }.flatten().toList()
    fun one(values: List<String>) =
        values.distinct().also { check(it.size <= 1) { "$filter reads in $it" } }.singleOrNull()

    // An access policy's comparison of the owner or the space reads as an equality of the snapshot's field (#8499).
    fun equalOf(field: String) =
        parts.filterIsInstance<EqualFilter>().filter { it.field.path == field }.map { it.value as String }
    return Allowed(
        one(parts.filterIsInstance<TenantIdFilter>().map { it.value }),
        one(parts.filterIsInstance<OwnerIdFilter>().map { it.value } + equalOf(SnapshotFields.OWNER_ID)),
        one(parts.filterIsInstance<SpaceIdFilter>().map { it.value } + equalOf(SnapshotFields.SPACE_ID)),
    )
}
