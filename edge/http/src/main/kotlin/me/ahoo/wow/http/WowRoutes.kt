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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.command.CommandHandler
import me.ahoo.wow.http.command.CommandTarget
import me.ahoo.wow.http.command.Negotiation
import me.ahoo.wow.http.command.RequestHeaders
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.FailureProblems
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.query.DatasetActionsHandler
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.query.QueryHandler
import me.ahoo.wow.http.query.QueryTarget
import me.ahoo.wow.http.read.StateHandler
import me.ahoo.wow.http.route.ServiceRouteHandling
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.withoutClassNames
import me.ahoo.wow.openapi.ManifestOpenApi
import me.ahoo.wow.openapi.OpenApiOptions
import me.ahoo.wow.openapi.OpenApiSecurityScheme
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.server.PathContainer
import org.springframework.web.reactive.function.server.HandlerFunction
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import reactor.core.publisher.Mono
import java.util.Locale

/**
 * The routes of the public port (.2; –), materialized from
 * [manifest] alone:
 *
 * - every route of every command (`CommandManifest.routes`) sends that command through [gateway]: a command a
 *   transformer finds the aggregate of (`@Unaddressed`, or mounted) has its route without an id there, as the
 *   compiler writes it. The system commands are among them, routed as the Manifest says ([systemTarget]): the
 *   lifecycle commands an aggregate lists, its snapshot rebuild, and the job commands of its context. An internal
 *   command's routes (`@InternalCommand`, `CommandManifest.internal`) are not served here but on the internal port
 *   ([callRoutes]): a request to one is answered as any unknown path is, which does not say the command exists;
 * - `GET /{context}/{aggregate}/{id}/state`, `?version=`, `?at=` and `GET …/{id}/state/trace` read [reads], and
 *   `GET /{context}/{aggregate}/state` and `…/state/trace` the caller's own aggregate of one whose id is its owner's,
 * in the tenant the gateway's [tenants][CommandGateway.tenants] decide, as for a command;
 * each state and each event of a trace masked as a snapshot query masks it, by the snapshot query
 *   gateway of [queries] or, without one, by [masks];
 * - `POST /{context}/{aggregate}/{model}/query` and its `GET` query the models of
 *   [AggregateManifest.queries] that [queries] serves, the snapshots and the events of each aggregate type;
 * - `POST /wow/dataset/{context}/{dataset}/query` and its `GET` query the datasets of [queries] as a
 *   snapshot model is queried, and `GET /wow/dataset` lists those the caller sees; a dataset that joins or leaves
 *   while the node runs is served or not from then on;
 * - `GET /wow/manifest` answers [manifest] without the `x-wow-class` keyword of its schemas ([withoutClassNames]),
 *   which the internal port's keeps (the keys of its `$defs` are neutral model names on both ports), unless
 *   [WowHttpOptions.manifestEndpoint] is off;
 * - `GET /wow/openapi` answers the OpenAPI 3.1 document of these routes ([openApiOf],.2), the internal commands left
 *   out, unless
 *   [WowHttpOptions.openApiEndpoint] is off;
 * - any other request under a context of the Manifest is a 404 problem, once its caller is authenticated.
 *
 * Every route is authenticated by [callerResolver] (401 `wow.auth.unauthenticated` when it returns null; 403
 * `wow.auth.forbidden` when it returns a service identity, which the internal port alone takes). Before it,
 * [PublicRequests] refuses what the port does not read outside a body: an unknown `Wow-` header, a Wow header given
 * twice, matrix parameters, and `Wow-Call` (403 `wow.auth.forbidden`) whatever the credential: the services'
 * synchronous calls are taken on the internal port alone ([callRoutes]). So is a system command of a built-in
 * aggregate, a job's or the snapshot rebuild's, on a node none of whose authorizers decides them
 * ([CommandGateway.decidesOperational]): never allowed by default, it needs an authorizer that decides them and allows it. Errors are
 * RFC 9457 problems whose statuses come from the Manifest's error tables ([ErrorStatuses]); a failure the framework
 * does not know is answered by the first of the application's [mappers] that knows it ([FailureProblems]), else as a
 * 500 that says nothing of its cause. A context's service
 * routes ([ServiceRoutes]) are mounted from the Manifest too, more specific templates first segment by segment
 * ([ServiceRoutes.order]), each with the handler its module binds:
 * a route without one, or a handler of no route, fails here, so the node does not start. The host serves other
 * routes under a context's path only by composing them before these.
 *
 * The streamed answers (`text/event-stream`) are produced in [scope], apart from their requests: the host passes one
 * it cancels as the node stops, so no producer outlives the node. `GET /wow/openapi` declares the [securitySchemes] the
 * caller resolver accepts, the same as the document the host merges into springdoc's ([wowOpenApi]).
 */
@InternalWowApi
fun wowRoutes(
    manifest: Manifest,
    gateway: CommandGateway,
    reads: StateReads = StateReads.NONE,
    callerResolver: CallerResolver = CallerResolver.ANONYMOUS,
    options: WowHttpOptions = WowHttpOptions(),
    queries: HttpQueries = HttpQueries.NONE,
    masks: PayloadMasks = PayloadMasks(manifest),
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    routes: ServiceRoutes = ServiceRoutes.NONE,
    mappers: List<ProblemMapper> = emptyList(),
    securitySchemes: Map<String, OpenApiSecurityScheme> = emptyMap(),
    includeFallback: Boolean = true,
): RouterFunction<ServerResponse> {
    val statuses = ErrorStatuses(manifest, options.errorStatuses)
    val problems = FailureProblems.of(manifest, statuses, mappers)
    val boundRoutes = routes.bind(manifest)
    val authenticator = Authenticator.public(callerResolver, statuses, options, problems)
    // The public port: its commands carry the default request facts.
    val headers = RequestHeaders(statuses, publicPort = true, clientFacts = options.clientFacts)
    val commands = CommandHandler(gateway, authenticator, headers, statuses, options, scope)
    // The read side's scope rules are:query's, over the tenants commands act in, the Manifest's ownerships, which the
    // reserved targets' rule and the state reads' scope check both read, and what a reserved target of another tenant
    // opens of each type, by its access policy (a dataset's by its rows' aggregate's), as the query engine's do (#8499).
    val restrictions = queries.access.ownerRestrictions { queries.datasets[it]?.dataset }
    val targets = QueryTargets(gateway.tenants, QueryOwnership.of(manifest), restrictions, queries.crossTenant)
    val queryHandler = QueryHandler(queries, authenticator, headers, statuses, targets, scope, problems)
    val states = StateHandler(reads, authenticator, headers, statuses, targets, queries, masks)
    val serviceRoutes = ServiceRouteHandling(routes, authenticator, headers, statuses, targets, options)
    // Which query parameters each route reads, as it is built: the public port's filter refuses the rest.
    val parameters = RouteParameters()
    return wowRouter {
        if (options.manifestEndpoint) {
            val document = HttpJson.write(ManifestTree.write(manifest.withoutClassNames()))
            document(WowPaths.MANIFEST, document, problems, authenticator)
        }
        if (options.openApiEndpoint) {
            val openApi = openApiOf(manifest, options, queries, securitySchemes)
            document(WowPaths.OPENAPI, HttpJson.write(openApi), problems, authenticator)
        }
        if (queries.datasets !== DatasetQueryGateways.NONE) {
            val actionsHandler = queries.datasetActions?.let {
                DatasetActionsHandler(queries, it, authenticator, headers, statuses, targets, problems)
            }
            datasetRoutes(queryHandler, actionsHandler, parameters)
        }
        aggregateRoutes(manifest) { context, aggregate ->
            val type = AggregateType(context, aggregate.name)
            val state = "/$context/${aggregate.name}/${CommandRoutes.ID}/${WowPaths.STATE}"
            // State reads and traces mount before command routes so no command route can shadow them (#7929).
            // A state read and a trace check their own parameters (version, at, minVersion; from, to, limit).
            listOf(state, "$state/${WowPaths.TRACE}").forEach(parameters::own)
            get(state) { request -> problems.answering { states.handle(request, type) } }
            get("$state/${WowPaths.TRACE}") { request -> problems.answering { states.trace(request, type) } }
            if (aggregate.idSource == AggregateIdSource.OWNER) {
                // The caller's own aggregate, whose id is its owner's: the same reads by no id.
                val own = "/$context/${aggregate.name}/${WowPaths.STATE}"
                listOf(own, "$own/${WowPaths.TRACE}").forEach(parameters::own)
                get(own) { request -> problems.answering { states.handle(request, type) } }
                get("$own/${WowPaths.TRACE}") { request -> problems.answering { states.trace(request, type) } }
            }
            commandRoutes(context, aggregate, commands, problems, publicPort = true, parameters)
            queryRoutes(type, aggregate, queries, queryHandler, parameters)
        }
        manifest.contexts.forEach { context -> contextRoutes(context, commands, problems, parameters) }
        manifest.contexts.forEach { context ->
            // More specific templates mount first, segment by segment, whatever the routes are named (#7627).
            ServiceRoutes.order(context.routes).forEach { route ->
                val handler = boundRoutes.getValue(context.name to route.name)
                // A service route checks the query parameters it declares (#7053).
                parameters.own(route.route.path)
                route(HttpMethod.valueOf(route.route.method), route.route.path) { request ->
                    problems.answering(context.name) { serviceRoutes.handle(request, context, route, handler) }
                }
            }
        }
        if (includeFallback) {
            contextFallback(manifest, parameters, problems, authenticator)
        }
    }.filter(PublicRequests.of(statuses, options, parameters))
}

/**
 * The 404 fallback routes for every context in [manifest], filtered by [PublicRequests] with [RouteParameters.noRoute].
 * Mount at a lower priority than Spring WebFlux's `RequestMappingHandlerMapping` when calling [wowRoutes] with
 * `includeFallback = false`, so application `@RestController` routes under a context path match first while genuinely
 * unmatched paths still receive 404 `application/problem+json`. As on every route, the caller is authenticated first,
 * with [callerResolver]: a request without credentials is 401 whether the context has such a route or not, so which
 * commands and queries a service has is told to an authenticated caller alone, as its documents are. A resolver that
 * fails is answered as on those routes, by the application's [mappers] for a failure of its own.
 */
@InternalWowApi
fun wowFallbackRoutes(
    manifest: Manifest,
    callerResolver: CallerResolver,
    options: WowHttpOptions = WowHttpOptions(),
    mappers: List<ProblemMapper> = emptyList(),
): RouterFunction<ServerResponse> {
    val statuses = ErrorStatuses(manifest, options.errorStatuses)
    val parameters = RouteParameters()
    val problems = FailureProblems.of(manifest, statuses, mappers)
    val authenticator = Authenticator.public(callerResolver, statuses, options, problems)
    return wowRouter { contextFallback(manifest, parameters, problems, authenticator) }
        .filter(PublicRequests.of(statuses, options, parameters))
}

private fun WowRouterDsl.contextFallback(
    manifest: Manifest,
    parameters: RouteParameters,
    problems: FailureProblems,
    authenticator: Authenticator,
) {
    manifest.contexts.map { it.name }.distinct().forEach { context ->
        parameters.noRoute("/$context/**")
        path("/$context/**") { request ->
            problems.answering {
                authenticator.authenticate(request)
                Problem.ofStatus(HttpStatus.NOT_FOUND, "No route ${request.method()} ${request.path()}.").toResponse()
            }
        }
    }
}

/**
 * The OpenAPI document of the routes [wowRoutes] serves from [manifest], [options] and [queries], the one
 * `GET /wow/openapi` answers, with the [securitySchemes] the host's caller resolver accepts: the
 * document the host merges into springdoc's. The public port's routes alone: the internal port's call routes, cluster
 * channel and signals are never in it.
 */
@InternalWowApi
fun wowOpenApi(
    manifest: Manifest,
    options: WowHttpOptions = WowHttpOptions(),
    queries: HttpQueries = HttpQueries.NONE,
    securitySchemes: Map<String, OpenApiSecurityScheme> = emptyMap(),
): Map<String, Any?> = openApiOf(manifest, options, queries, securitySchemes)

/**
 * The OpenAPI document of the routes of [served] as [options] and
 * [queries] serve them: the query models [queries] serves, the datasets when it has them, the Manifest endpoint and the
 * error statuses the host configures; the [securitySchemes] when it has them.
 */
internal fun openApiOf(
    served: Manifest,
    options: WowHttpOptions,
    queries: HttpQueries,
    securitySchemes: Map<String, OpenApiSecurityScheme> = emptyMap(),
): Map<String, Any?> {
    val documented = served.copyWith(
        contexts =
        served.contexts.map { context ->
            context.copyWith(
                aggregates =
                context.aggregates.map { aggregate ->
                    val type = AggregateType(context.name, aggregate.name)
                    aggregate.copyWith(queries = aggregate.queries.filter { queries.serves(type, it.model) })
                },
            )
        },
    )
    return ManifestOpenApi.write(
        documented,
        OpenApiOptions(
            datasets = queries.datasets !== DatasetQueryGateways.NONE,
            manifestEndpoint = options.manifestEndpoint,
            openApiEndpoint = options.openApiEndpoint,
            errorStatuses = options.errorStatuses,
            requestFacts = options.requestFacts,
            requestIdHeaders = options.requestIdHeaders - WowHeaders.REQUEST_ID,
            filterCodes = options.filterCodes,
            spaceHeader = options.spaceHeader,
            ops = options.opsEndpoints,
        ).withSecuritySchemes(securitySchemes),
    )
}

/** Whether [this] serves the query [model] of [type]: the snapshots and the events of the types it has gateways for. */
private fun HttpQueries.serves(type: AggregateType, model: String): Boolean = gateway(type, model) != null

/** `GET [path]`: [body], as JSON, to an authenticated caller that accepts it. */
private fun WowRouterDsl.document(
    path: String,
    body: ByteArray,
    problems: FailureProblems,
    authenticator: Authenticator,
) {
    get(path) { request ->
        problems.answering {
            authenticator.authenticate(request)
            Negotiation.checkAcceptable(request, alsoEventStream = false)
            jsonBytesResponse(HttpStatus.OK, body)
        }
    }
}

/**
 * The routes of the services' synchronous calls, served on the internal port beside
 * the cluster channel and the wait signals: every command route of [manifest], the same paths and answers as on the
 * public port, sending the command through [gateway], an internal command's (`@InternalCommand`) included, which the
 * public port does not serve. Each request must come from a
 * [service][me.ahoo.wow.api.caller.Caller.service] identity, which [callerResolver] resolves (the service the request
 * names, [me.ahoo.wow.http.caller.DeclaredServices]), and carry `Wow-Call`; any other, one that names no
 * service too, is answered 403
 * `wow.auth.forbidden`. The public port
 * refuses `Wow-Call` ([wowRoutes]), so the root command a call asserts reaches a node only through its internal
 * network, from a service it trusts. A service calls only the commands [permits] lets it:
 * the domain commands by default, a system command (`wow.*`: the lifecycle, the snapshot rebuild, the schedules and the
 * jobs, whose routes are the public port's too) only when listed; any other is answered 403
 * [CallPermits.COMMAND_FORBIDDEN]. A call of a command route the Manifest does not have, in a context it serves, is
 * answered 400 `wow.command.unhandled` with its REJECTED result, not 404: the caller's contract names a
 * command this service does not decide, which a retry does not mend. A caller's request there, any call but the
 * service's own, is the public port's 404 of a path it has no route for (#7692). Reserved last segments (`query`,
 * `state`, `trace`, anything starting `wow.`, [CommandRoutes.isReserved]) are excluded from the command catch-all and
 * answered 404 `wow.route.not-found` (`retry: same-request`, no command result) after authenticating the call, so an
 * unknown peer read or system route during a rolling update is retried against another node rather than executed as a
 * command (#8558). A path with matrix parameters is refused 400
 * `wow.request.malformed` before any route ([MatrixParameters]), as on the public port. The streamed answers are
 * produced in [scope], as [wowRoutes]'s are.
 */
@InternalWowApi
fun callRoutes(
    manifest: Manifest,
    gateway: CommandGateway,
    callerResolver: CallerResolver,
    options: WowHttpOptions = WowHttpOptions(),
    permits: CallPermits = CallPermits(emptyMap()),
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
): RouterFunction<ServerResponse> {
    val statuses = ErrorStatuses(manifest, options.errorStatuses)
    val commands = CommandHandler(
        gateway = gateway,
        // A request that names no service is no service identity either: 403, as for any other caller.
        authenticator = Authenticator(
            CallerResolver { request -> callerResolver.resolve(request) ?: Caller.ANONYMOUS },
            statuses,
            internalPort = true,
            platformRoles = options.platformRoles,
        ),
        headers = RequestHeaders(statuses),
        statuses = statuses,
        options = options,
        scope = scope,
        internal = true,
        permits = permits,
    )
    // The internal port: the failures the framework knows, never the application's mappers.
    val problems = FailureProblems(statuses)
    return wowRouter {
        aggregateRoutes(manifest) { context, aggregate ->
            commandRoutes(context, aggregate, commands, problems, publicPort = false)
        }
        // The job commands, which a service calls when its permits list them.
        manifest.contexts.forEach { context -> contextRoutes(context, commands, problems) }
        // A command route of a served context that is none of the above, by a name no route of the Manifest carries: a
        // command the caller's contract names and this service does not decide, such as one of a newer version of it,
        // the gateway refuses as `wow.command.unhandled` with its REJECTED result, which the calling saga takes as a
        // rejection, not as a failure to retry. A caller's request there is the public port's 404 of a path it has no
        // route for (#7692). Reserved segments (`query`, `state`, `trace`, `wow.*`) are excluded so an unknown peer
        // read or system route is never executed as a command (#8558).
        manifest.contexts.forEach { context ->
            post("/${context.name}/{$AGGREGATE}/${CommandRoutes.ID}/{$COMMAND}") { request ->
                problems.answering { unknownCall(context.name, request, byId = true, commands, statuses) }
            }
            post("/${context.name}/{$AGGREGATE}/{$COMMAND}") { request ->
                problems.answering { unknownCall(context.name, request, byId = false, commands, statuses) }
            }
        }
    }.filter(MatrixParameters(statuses))
}

/**
 * The [routes] of each aggregate of [served], found by the path's first two segments, `/{context}/{aggregate}`, in one
 * lookup (performance item 11): WebFlux matches a request against the routes in order, about 50 ns each,
 * so a command of the 50th of 50 aggregates (18 routes each) took 46 µs to match, against under 1 µs within its
 * aggregate's routes. When some command or query route of [served] is not under its aggregate's
 * `/{context}/{aggregate}/` (a Manifest read from elsewhere may say any path), the routes stay one list, in order, so
 * that no request matches another route than before.
 */
private fun WowRouterDsl.aggregateRoutes(
    served: Manifest,
    routes: WowRouterDsl.(context: String, aggregate: AggregateManifest) -> Unit,
) {
    val prefixed = served.contexts.all { context ->
        context.aggregates.all { aggregate ->
            val prefix = "/${context.name}/${aggregate.name}/"
            (aggregate.commands.flatMap { it.routes } + aggregate.queries.flatMap { it.routes })
                .all { it.path.startsWith(prefix) }
        }
    }
    if (!prefixed) {
        served.contexts.forEach { context -> context.aggregates.forEach { routes(context.name, it) } }
        return
    }
    val byContext = served.contexts.groupBy { it.name }.mapValues { (name, contexts) ->
        contexts.flatMap { it.aggregates }.associate { aggregate ->
            aggregate.name to wowRouter { routes(name, aggregate) }
        }
    }
    add(AggregateRouter(byContext))
}

/** Routes a request to the routes of the aggregate its path's first two segments name, if any. */
private class AggregateRouter(
    private val byContext: Map<String, Map<String, RouterFunction<ServerResponse>>>,
) : RouterFunction<ServerResponse> {
    override fun route(request: ServerRequest): Mono<HandlerFunction<ServerResponse>> {
        // A separator before each segment: "/", context, "/", aggregate, ...
        val elements = request.requestPath().pathWithinApplication().elements()
        val context = (elements.getOrNull(1) as? PathContainer.PathSegment)?.valueToMatch()
        val aggregate = (elements.getOrNull(AGGREGATE_SEGMENT) as? PathContainer.PathSegment)?.valueToMatch()
        val routes = byContext[context]?.get(aggregate) ?: return Mono.empty()
        return routes.route(request)
    }

    /** Each aggregate's routes, as its own router shows them: a visitor sees every route this one serves. */
    override fun accept(visitor: RouterFunctions.Visitor) {
        byContext.values.forEach { aggregates -> aggregates.values.forEach { it.accept(visitor) } }
    }

    private companion object {
        const val AGGREGATE_SEGMENT = 3
    }
}

private const val AGGREGATE = "aggregate"
private const val COMMAND = "command"

/**
 * Handles a `POST` matching the internal port's catch-all: reserved segments (`query`, `state`, `trace`, `wow.*`) are
 * never executed as commands and are answered 404 `wow.route.not-found` after authenticating the call (#8558).
 */
private suspend fun unknownCall(
    context: String,
    request: ServerRequest,
    byId: Boolean,
    commands: CommandHandler,
    statuses: ErrorStatuses,
): ServerResponse {
    val command = request.pathVariable(COMMAND)
    if (CommandRoutes.isReserved(command)) {
        commands.authenticateCall(request)
        return internalUnknownRoute(request, statuses)
    }
    return commands.handle(request, unknownTarget(context, request, byId))
}

/** The retryable unknown-route answer of the internal port: 404 `wow.route.not-found`, with no command result. */
internal suspend fun internalUnknownRoute(request: ServerRequest, statuses: ErrorStatuses): ServerResponse =
    statuses.problemOf(FrameworkCodes.ROUTE_NOT_FOUND, "No route ${request.method()} ${request.path()}.").respond()

/** The target of a call [request] to a command route of [context] that no route of the Manifest matched. */
private fun unknownTarget(context: String, request: ServerRequest, byId: Boolean): CommandTarget = CommandTarget(
    context,
    request.pathVariable(AGGREGATE),
    request.pathVariable(COMMAND),
    idVariable = CommandHandler.ID.takeIf { byId },
    routed = false,
)

/**
 * The routes of [aggregate]'s commands, its system commands among them; on the [publicPort], its internal commands'
 * left out, each named in the public port's [parameters] as checking its own query parameters (none, on either port).
 */
private fun WowRouterDsl.commandRoutes(
    context: String,
    aggregate: AggregateManifest,
    handler: CommandHandler,
    problems: FailureProblems,
    publicPort: Boolean,
    parameters: RouteParameters? = null,
) {
    aggregate.commands.filterNot { publicPort && it.internal }.forEach { command ->
        command.routes.forEach { route ->
            val idVariable = CommandRoutes.idVariable(route.path)
            val target = if (command.system) {
                // A lifecycle command of an aggregate whose id is its owner's has a route by no id, the caller's own.
                systemTarget(context, aggregate.name, command.name, idVariable)
            } else {
                CommandTarget(
                    context,
                    aggregate.name,
                    command.name,
                    idVariable = idVariable,
                    creates = command.creation == Creation.REQUIRED,
                    internal = command.internal,
                )
            }
            route(route, target, handler, problems, parameters)
        }
    }
}

/**
 * The routes of [context]'s own commands ([ContextManifest.commands]): the job commands of its built-in job aggregate
 * when it has jobs, `POST /{context}/schedule/{id}/wow.schedule.enable-job`, `.../wow.schedule.reschedule-job` and
 * `.../wow.schedule.disable-job`, the instance's id being the job's name.
 */
private fun WowRouterDsl.contextRoutes(
    context: ContextManifest,
    handler: CommandHandler,
    problems: FailureProblems,
    parameters: RouteParameters? = null,
) {
    context.commands.forEach { command ->
        command.routes.forEach { route ->
            val target = systemTarget(context.name, null, command.name, CommandRoutes.idVariable(route.path))
            route(route, target, handler, problems, parameters)
        }
    }
}

/**
 * [route] sends [target] through [handler], which refuses every query parameter itself (#7053), as [parameters]
 * records on the public port.
 */
private fun WowRouterDsl.route(
    route: RouteManifest,
    target: CommandTarget,
    handler: CommandHandler,
    problems: FailureProblems,
    parameters: RouteParameters?,
) {
    parameters?.own(route.path)
    route(HttpMethod.valueOf(route.method.uppercase(Locale.ROOT)), route.path) { request ->
        problems.answering { handler.handle(request, target) }
    }
}

/**
 * The command the route of the system command [name] sends, of [aggregate] (null for a context's command) in
 * [context]: a lifecycle command to the aggregate of the path's id; the snapshot rebuild to the instance of the
 * built-in rebuild aggregate named by [aggregate], whose snapshots it rebuilds; a job command to the instance of the
 * built-in job aggregate the path's id names. Each is sent through the gateway like any command, so its authorizer
 * (CoSec's, by the action of the route) decides who may send it in their tenant. The built-in aggregates' commands, the
 * rebuild and the jobs', are operational ones: a node without an authorizer refuses them on the public port
 * ([CommandTarget.operational]), as it refuses the operator's actions.
 */
private fun systemTarget(
    context: String,
    aggregate: String?,
    name: String,
    idVariable: String? = CommandHandler.ID,
): CommandTarget = when {
    name == SnapshotRebuilds.REBUILD_SNAPSHOT -> CommandTarget(
        context,
        SnapshotRebuilds.AGGREGATE,
        name,
        idVariable = null,
        id = checkNotNull(aggregate),
    )

    name in ScheduleJobs.COMMANDS -> CommandTarget(
        context,
        ScheduleJobs.AGGREGATE,
        name,
        idVariable = idVariable,
    )

    else -> CommandTarget(
        context,
        checkNotNull(aggregate) { "The system command $name has no aggregate." },
        name,
        idVariable = idVariable,
    )
}

/**
 * The query routes of [aggregate]'s query models ([AggregateManifest.queries]) that [queries] serves:
 * `POST` runs a query, `GET` answers the descriptor; neither reads a query parameter ([parameters]).
 */
private fun WowRouterDsl.queryRoutes(
    type: AggregateType,
    aggregate: AggregateManifest,
    queries: HttpQueries,
    handler: QueryHandler,
    parameters: RouteParameters,
) {
    aggregate.queries.forEach { query ->
        if (!queries.serves(type, query.model)) return@forEach
        val target = QueryTarget(type, query.model)
        query.routes.forEach { route ->
            parameters.read(route.path)
            val httpMethod = HttpMethod.valueOf(route.method.uppercase(Locale.ROOT))
            if (httpMethod == HttpMethod.GET) {
                get(route.path) { request -> handler.describe(request, target) }
            } else {
                route(httpMethod, route.path) { request -> handler.query(request, target) }
            }
        }
    }
}

/**
 * The dataset routes: the list, and each dataset's query and descriptor by its path variables; none reads a query
 * parameter ([parameters]).
 */
private fun WowRouterDsl.datasetRoutes(
    handler: QueryHandler,
    actions: DatasetActionsHandler?,
    parameters: RouteParameters,
) {
    get(WowPaths.DATASETS) { request -> handler.listDatasets(request) }
    val path = "${WowPaths.DATASETS}/{$DATASET_CONTEXT}/{$DATASET_NAME}/${QueryRoutes.SEGMENT}"
    parameters.own(WowPaths.DATASETS)
    parameters.read(path)
    post(path) { request ->
        datasetOf(request)?.let { handler.queryDataset(request, it) } ?: handler.noDataset(request)
    }
    get(path) { request ->
        datasetOf(request)?.let { handler.describeDataset(request, it) } ?: handler.noDataset(request)
    }
    if (actions != null) {
        val actionsPath = "${WowPaths.DATASETS}/{$DATASET_CONTEXT}/{$DATASET_NAME}/$DATASET_ACTIONS"
        val statePath = "$actionsPath/{$DATASET_FIELD}/${WowPaths.STATE}"
        val commandPath = "$actionsPath/{$DATASET_FIELD}/{$DATASET_COMMAND}"
        parameters.read(actionsPath)
        parameters.own(statePath)
        parameters.read(commandPath)
        get(actionsPath) { request ->
            datasetOf(request)?.let { actions.actions(request, it) } ?: handler.noDataset(request)
        }
        get(statePath) { request ->
            datasetOf(request)?.let { actions.readState(request, it, request.pathVariable(DATASET_FIELD)) }
                ?: handler.noDataset(request)
        }
        post(commandPath) { request ->
            datasetOf(request)?.let {
                actions.send(request, it, request.pathVariable(DATASET_FIELD), request.pathVariable(DATASET_COMMAND))
            } ?: handler.noDataset(request)
        }
    }
}

private const val DATASET_CONTEXT = "context"
private const val DATASET_NAME = "dataset"
private const val DATASET_ACTIONS = "actions"
private const val DATASET_FIELD = "field"
private const val DATASET_COMMAND = "command"

/** The dataset name of [request]'s path, or null when its segments cannot name one. */
private fun datasetOf(request: ServerRequest): AggregateType? = try {
    AggregateType(request.pathVariable(DATASET_CONTEXT), request.pathVariable(DATASET_NAME))
} catch (_: IllegalArgumentException) {
    null
}

/**
 * [block]'s response, or the problem it was answered with on a route of [context] ([FailureProblems]): what the
 * framework knows, a store that is unavailable where no result carries it (a state read, say) among it, as the
 * application's routes answer it; else the application's mappers' problem; else a 500 that says nothing of its cause,
 * which is logged: never Spring's bare error page.
 */
@Suppress("TooGenericExceptionCaught") // Whatever else a route throws is answered as a problem, not a bare 500.
private suspend inline fun FailureProblems.answering(
    context: String? = null,
    block: () -> ServerResponse,
): ServerResponse = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    problemOf(failure, context).respond()
}
