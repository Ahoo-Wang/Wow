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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.reactor.mono
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.command.RequestHeaders
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.FailureProblems
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.query.PeerDatasetListing
import me.ahoo.wow.http.query.QueryHandler
import me.ahoo.wow.http.query.QueryTarget
import me.ahoo.wow.http.read.StateHandler
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.state.StateReads
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.CoRouterFunctionDsl
import org.springframework.web.reactive.function.server.HandlerFilterFunction
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import java.util.Locale

/**
 * The read routes of the services' peer reads, served on the internal port beside the call
 * routes ([callRoutes]): the same paths and answers as the public port's query routes, state reads and dataset routes,
 * for the services that read this one through `wow-client`'s service mode, without the end user's credential.
 *
 * - `POST` and `GET /{context}/{aggregate}/{model}/query` of each query model of the Manifest, 404 for one [queries]
 *   does not serve (never the call routes' unknown command);
 * - `GET /{context}/{aggregate}/{id}/state` (`?version=`, `?at=`) of each aggregate, over [reads];
 * - `GET /wow/dataset` (`?tag=`), and `POST` and `GET /wow/dataset/{context}/{dataset}/query` of the datasets
 *   [queries] has;
 * - `GET /wow/manifest`, the service's Manifest, for a service that calls it by its Manifest alone
 *   (`wow.peers.<context>.contract: manifest`): any service may read it, whatever models [permits] list.
 *
 * Each request must come from a [service][Caller.service] identity, which [callerResolver] resolves (the service the
 * request names, [me.ahoo.wow.http.caller.DeclaredServices]), and carry `Wow-Call`, the root context it
 * reads for; any other, one that names no service too, is answered 403 `wow.auth.forbidden`, and so is a model
 * [permits] does not let the service read
 * ([CallPermits.readRefusal]). The read then runs as the root context's caller ([PeerRoots.rootOf]): its tenant and
 * its owner and space, its operator as the subject, its application (`app_id` of the root request's facts) as the
 * caller's [app][Caller.app] and its reach across scopes, in the target its request names, which the read side's
 * admission decides as it decides a `Wow-Scope` on the public port (the caller's reach or a target this service
 * reserves, a type's fixed tenant, a reserved subject), so the scope policy, the access policies and the application's
 * query policies restrict it as they would the root request's, and it is masked alike. The calling service's own root,
 * a subscription handler's read for a commit of its own, reads as that service: a [service][Caller.service] identity,
 * trusted, which no access policy restricts, bounded by the models [permits] let the calling service read. A root
 * whose subject the framework reserves (`service:`, `system:`) and is not the calling service's own is refused as the
 * edge refuses such a caller (#7509). The root carries its end user's identity and scope, not the claims the end
 * user's credential holds: an access policy reads such a root's claims as missing, and denies on them. The read
 * authorizers are told that such a root's caller is one the calling service vouches for
 * ([me.ahoo.wow.query.policy.ReadAction.vouched], #7729); the calling service's own root is not. Its command id
 * and causation say nothing here. A `Wow-Scope` is refused, `wow.request.malformed`: a peer's read names its target
 * in its root. None of these routes is in the OpenAPI document: they are the services' own. The streamed answers are
 * produced in [scope], as [wowRoutes]'s are.
 *
 * **Fail-closed reads across adjacent minors (#8637)**: unlike cluster writes, a peer read with a member, query
 * parameter, or `Wow-Reveal` value the reader does not know is refused 400 — never answered with the unknown member
 * ignored. A new query feature therefore needs both sides upgraded, while unknown `Wow-` headers on the internal port
 * remain ignored.
 */
@InternalWowApi
fun peerReadRoutes(
    manifest: Manifest,
    gateway: CommandGateway,
    callerResolver: CallerResolver,
    queries: HttpQueries,
    reads: StateReads = StateReads.NONE,
    options: WowHttpOptions = WowHttpOptions(),
    permits: CallPermits = CallPermits(emptyMap()),
    masks: PayloadMasks = PayloadMasks(manifest),
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    datasetTags: (QueryDataset) -> List<String> = QueryDataset::tags,
): RouterFunction<ServerResponse> {
    val statuses = ErrorStatuses(manifest, options.errorStatuses)
    val roots = PeerRoots(callerResolver, permits, statuses, queries.displayShared)
    val authenticator = rootAuthenticator(statuses, options.platformRoles)
    // A peer's read names its target in its root, where a request on the public port names it in Wow-Scope.
    val headers = RequestHeaders(statuses, targetOf = PeerRoots::targetOf)
    // The read side's scope rules are:query's, over the tenants commands act in, the Manifest's ownerships, which the
    // reserved targets' rule and the state reads' scope check both read, and what a reserved target of another tenant
    // opens of each type, by its access policy (a dataset's by its rows' aggregate's), as the query engine's do (#8499).
    val restrictions = queries.access.ownerRestrictions { queries.datasets[it]?.dataset }
    val targets = QueryTargets(gateway.tenants, QueryOwnership.of(manifest), restrictions, queries.crossTenant)
    // A peer's reads: the failures the framework knows, never the application's mappers.
    val problems = FailureProblems(statuses)
    val queryHandler = QueryHandler(queries, authenticator, headers, statuses, targets, scope, problems)
    val datasetListing = PeerDatasetListing(queries, authenticator, headers, statuses, targets, permits, datasetTags)
    val states = StateHandler(reads, authenticator, headers, statuses, targets, queries, masks)
    val document = HttpJson.write(ManifestTree.write(manifest))
    val parameters = RouteParameters()
    return coRouter {
        GET(WowPaths.MANIFEST) { request ->
            roots.reading(request, model = null) {
                ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait(document)
            }
        }
        manifest.contexts.forEach { context ->
            context.aggregates.forEach { aggregate ->
                val type = AggregateType(context.name, aggregate.name)
                val statePath = "/${context.name}/${aggregate.name}/${CommandRoutes.ID}/${WowPaths.STATE}"
                parameters.own(statePath)
                GET(statePath) { request ->
                    roots.reading(request, "$type.${WowPaths.STATE}") { states.handle(request, type) }
                }
                peerQueryRoutes(type, aggregate.queries, queries, roots, queryHandler, parameters)
            }
        }
        if (queries.datasets !== DatasetQueryGateways.NONE) {
            peerDatasetRoutes(roots, queryHandler, datasetListing, parameters)
        }
        // Peer reads of a model or aggregate this node's Manifest lacks (e.g. during a rolling update): answered 404
        // `wow.route.not-found` so the caller fails over to another node and never falls into `callRoutes` (#8558).
        manifest.contexts.map { it.name }.distinct().forEach { context ->
            val unknownQuery = "/$context/*/*/${QueryRoutes.SEGMENT}"
            val unknownState = "/$context/*/${CommandRoutes.ID}/${WowPaths.STATE}"
            listOf(unknownQuery, unknownState).forEach(parameters::noRoute)
            POST(unknownQuery) { request ->
                roots.reading(request, model = null) { internalUnknownRoute(request, statuses) }
            }
            GET(unknownQuery) { request ->
                roots.reading(request, model = null) { internalUnknownRoute(request, statuses) }
            }
            GET(unknownState) { request ->
                roots.reading(request, model = null) { internalUnknownRoute(request, statuses) }
            }
        }
    }.filter(peerReadFilter(statuses, parameters))
}

/** Query model routes of one aggregate on the internal port, each refusing query parameters (#7789, #7930). */
private fun CoRouterFunctionDsl.peerQueryRoutes(
    type: AggregateType,
    models: List<me.ahoo.wow.manifest.QueryManifest>,
    queries: HttpQueries,
    roots: PeerRoots,
    queryHandler: QueryHandler,
    parameters: RouteParameters,
) {
    models.forEach { query ->
        val target = QueryTarget(type, query.model)
        val model = "$type.${query.model}"
        val served = queries.gateway(type, query.model) != null
        query.routes.forEach { route ->
            parameters.read(route.path)
            val httpMethod = HttpMethod.valueOf(route.method.uppercase(Locale.ROOT))
            (method(httpMethod) and path(route.path)).invoke { request ->
                roots.reading(request, model) {
                    when {
                        !served -> notServed(model)
                        httpMethod == HttpMethod.GET -> queryHandler.describe(request, target)
                        else -> queryHandler.query(request, target)
                    }
                }
            }
        }
    }
}

/** Dataset listing, query and descriptor routes on the internal port, refusing blank segments after auth (#7789). */
private fun CoRouterFunctionDsl.peerDatasetRoutes(
    roots: PeerRoots,
    queryHandler: QueryHandler,
    datasetListing: PeerDatasetListing,
    parameters: RouteParameters,
) {
    parameters.own(WowPaths.DATASETS)
    GET(WowPaths.DATASETS) { request ->
        roots.reading(request, model = null) {
            datasetListing.list(request, PeerRoots.serviceOf(request))
        }
    }
    val path = "${WowPaths.DATASETS}/{$DATASET_CONTEXT}/{$DATASET_NAME}/${QueryRoutes.SEGMENT}"
    parameters.read(path)
    POST(path) { request ->
        val name = datasetNameOrNull(request)
        roots.reading(request, name?.toString()) {
            name?.let { queryHandler.queryDataset(request, it) } ?: queryHandler.noDataset(request)
        }
    }
    GET(path) { request ->
        val name = datasetNameOrNull(request)
        roots.reading(request, name?.toString()) {
            name?.let { queryHandler.describeDataset(request, it) } ?: queryHandler.noDataset(request)
        }
    }
}

/** Refuses matrix parameters and unexpected query parameters on peer-read routes, matching the public port (#7789). */
private fun peerReadFilter(
    statuses: ErrorStatuses,
    parameters: RouteParameters,
): HandlerFilterFunction<ServerResponse, ServerResponse> {
    val matrix = MatrixParameters(statuses)
    val routeQuery = RouteQuery(statuses)
    return HandlerFilterFunction { request, next ->
        val refusal = matrix.refusal(request) ?: when (parameters.ruleOf(request)) {
            RouteParameters.Rule.READ -> routeQuery.parameterRefusal(request, FrameworkCodes.QUERY_INVALID)
            RouteParameters.Rule.NONE -> routeQuery.parameterRefusal(request, FrameworkCodes.REQUEST_MALFORMED)
            else -> null
        }
        refusal?.let { problem -> mono { problem.respond() } } ?: next.handle(request)
    }
}

private const val DATASET_CONTEXT = "context"
private const val DATASET_NAME = "dataset"

/** The request attribute that holds the root context's caller a peer read runs as. */
private const val ROOT_CALLER = "me.ahoo.wow.http.peerReadCaller"

/** The request attribute that holds the target a peer read's root names, when it names one. */
private const val ROOT_TARGET = "me.ahoo.wow.http.peerReadTarget"

/** The request attribute that holds the authenticated calling service identity. */
private const val ROOT_SERVICE = "me.ahoo.wow.http.peerReadService"

/**
 * The caller of a peer's read: the root caller [PeerRoots] put on the request, on the internal port, held to this
 * node's [platformRoles] as on its public port.
 */
private fun rootAuthenticator(statuses: ErrorStatuses, platformRoles: PlatformRoles): Authenticator = Authenticator(
    CallerResolver { request -> request.attribute(ROOT_CALLER).orElse(null) as Caller? },
    statuses,
    internalPort = true,
    platformRoles = platformRoles,
)

private suspend fun notServed(model: String): ServerResponse =
    Problem.ofStatus(HttpStatus.NOT_FOUND, "No query of $model is served on this node.").respond()

/** The dataset name of [request]'s path, or null when its segments cannot name one (#7789). */
private fun datasetNameOrNull(request: ServerRequest): AggregateType? = try {
    AggregateType(request.pathVariable(DATASET_CONTEXT), request.pathVariable(DATASET_NAME))
} catch (_: IllegalArgumentException) {
    null
}

/** Admits the peer reads: a service's, with `Wow-Call`, of a model it may read; the read runs as the root's caller. */
internal class PeerRoots(
    private val services: CallerResolver,
    private val permits: CallPermits,
    private val statuses: ErrorStatuses,
    /** Whether this service reveals `DISPLAY` values to a peer that asks ([HttpQueries.displayShared]); no default. */
    private val displayShared: Boolean,
) {
    /**
     * [read]'s response once [request] is admitted to read [model] (any service's read when null), or the problem it
     * is refused with.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever fails admitting a read is answered as a problem.
    suspend fun reading(request: ServerRequest, model: String?, read: suspend () -> ServerResponse): ServerResponse =
        try {
            val root = rootOf(request, model)
            request.attributes()[ROOT_CALLER] = root.caller
            root.service?.let { request.attributes()[ROOT_SERVICE] = it }
            root.target?.let { request.attributes()[ROOT_TARGET] = it }
            if (root.vouched) request.attributes()[VOUCHED_READER] = true
            if (reveals(request, root.caller)) request.attributes()[REVEALS_DISPLAY] = true
            read()
        } catch (problem: ProblemException) {
            problem.problem.respond()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.error(failure) { "A peer read failed with an unexpected error." }
            Problem.ofFailure(failure).respond()
        }

    /**
     * A peer read's root: the [caller] it runs as, the [target] it names, null for none, whether the calling
     * service vouches for that caller ([vouched]), and the calling [service] identity.
     */
    class Root(val caller: Caller, val target: TargetScope?, val vouched: Boolean, val service: Caller? = null)

    /**
     * The root context [request] reads for, once it may read [model] (any service when null): its caller as the
     * calling service asserts it ([CallContext.callerOf]: of its tenant and scope, its operator as the subject, its
     * application, its reach across scopes; a service identity only when it is the calling service itself), vouched
     * for unless the call is the calling service's own ([CallContext.isOwn]), as a command's caller is
     * ([me.ahoo.wow.runtime.admission.CommandAction.vouched]); and the target its request names
     * ([CallContext.request]), which the read side's admission decides as it decides a `Wow-Scope`. A `Wow-Scope` is
     * refused: a peer's read names its target in its root alone.
     */
    @Suppress("ThrowsCount") // Each refusal of a read, answered with its own problem.
    suspend fun rootOf(request: ServerRequest, model: String?): Root {
        val service = services.resolve(request) ?: Caller.ANONYMOUS
        val value = request.headers().firstHeader(WowHeaders.CALL)
        if (!service.service || value == null) {
            throw forbidden(
                "The internal port serves only a service identity's read with ${WowHeaders.CALL}."
            )
        }
        model?.let { permits.readRefusal(service, it) }?.let { throw forbidden(it) }
        val call = try {
            CallHeaders.parse(value)
        } catch (invalid: IllegalArgumentException) {
            throw ProblemException(
                statuses.problemOf(FrameworkCodes.COMMAND_MALFORMED, invalid.message ?: "Wow-Call does not parse.")
            )
        }
        if (request.headers().firstHeader(WowHeaders.SCOPE) != null) {
            throw ProblemException(
                statuses.problemOf(
                    FrameworkCodes.REQUEST_MALFORMED,
                    "A peer's read names its target in its root (${WowHeaders.CALL}), not in ${WowHeaders.SCOPE}.",
                ),
            )
        }
        return Root(call.callerOf(service), call.request?.target, vouched = !call.isOwn, service = service)
    }

    /**
     * Whether [request] asks to reveal `DISPLAY` values ([WowHeaders.REVEAL]), once it may: its root, [root], is a
     * service's own and this service shares them ([displayShared]). A read on behalf of an end caller is refused, as
     * is any read that asks while the owner shares nothing: never answered masked, so the reader learns why.
     */
    @Suppress("ThrowsCount") // Each refusal of a reveal, answered with its own problem.
    private fun reveals(request: ServerRequest, root: Caller): Boolean {
        val value = request.headers().firstHeader(WowHeaders.REVEAL) ?: return false
        if (value.trim() != WowHeaders.REVEAL_DISPLAY) {
            throw ProblemException(
                statuses.problemOf(
                    FrameworkCodes.QUERY_INVALID,
                    "${WowHeaders.REVEAL} is '$value': it asks for '${WowHeaders.REVEAL_DISPLAY}' alone.",
                ),
            )
        }
        if (!root.service) {
            throw forbidden(
                "This read is on behalf of an end caller, whose DISPLAY values are masked whoever relays the read: " +
                    "${WowHeaders.REVEAL} is a service's read for itself."
            )
        }
        if (!displayShared) {
            throw forbidden(
                "This service shares no DISPLAY value with its peers: wow.query.sensitivity.display-shared is off."
            )
        }
        return true
    }

    private fun forbidden(detail: String) =
        ProblemException(statuses.problemOf(FrameworkCodes.AUTH_FORBIDDEN, detail))

    internal companion object {
        private val logger = KotlinLogging.logger {}

        /** The target the root of [request], a peer's read [PeerRoots] admitted, names; null for none. */
        fun targetOf(request: ServerRequest): TargetScope? =
            request.attribute(ROOT_TARGET).orElse(null) as TargetScope?

        /** The authenticated service identity of [request], when [PeerRoots] admitted it. */
        fun serviceOf(request: ServerRequest): Caller? =
            request.attribute(ROOT_SERVICE).orElse(null) as Caller?
    }
}
