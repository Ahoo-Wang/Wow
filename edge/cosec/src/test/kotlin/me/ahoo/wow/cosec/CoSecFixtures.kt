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

@file:OptIn(ExperimentalCoSecApi::class) // A pipeline without Spring, as wow-cosec's tests need one.

package me.ahoo.wow.cosec

import io.mockk.coEvery
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.cosec.api.context.SecurityScope
import me.ahoo.cosec.api.principal.CoSecPrincipal
import me.ahoo.cosec.document.SnapshotDocuments
import me.ahoo.cosec.document.route.RouteMap
import me.ahoo.cosec.model.AppId
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.model.scope.HostScope
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.runtime.Pipeline
import me.ahoo.cosec.runtime.event.DecisionEvent
import me.ahoo.cosec.runtime.event.DecisionListener
import me.ahoo.cosec.runtime.event.Delivery
import me.ahoo.cosec.runtime.http.Cookies
import me.ahoo.cosec.runtime.http.Headers
import me.ahoo.cosec.runtime.http.HttpFacts
import me.ahoo.cosec.spi.authn.AuthenticatedPrincipal
import me.ahoo.cosec.spi.authn.AuthnResult
import me.ahoo.cosec.spi.authn.Credentials
import me.ahoo.cosec.spi.identity.Identity
import me.ahoo.cosec.spi.membership.MembershipClaims
import me.ahoo.cosec.spi.snapshot.InMemorySnapshotDocumentStore
import me.ahoo.cosec.spi.snapshot.SnapshotKey
import me.ahoo.cosec.testkit.webflux.CoSecTestBindings
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.callRoutes
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.http.wowRoutes
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.CommandInput
import me.ahoo.wow.runtime.admission.CommandTarget
import me.ahoo.wow.runtime.admission.CommandTransformer
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.NodeRouteCommandNames
import me.ahoo.wow.runtime.snapshot.SnapshotRebuildModel
import me.ahoo.wow.runtime.state.KernelStateReads
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.wait.Origin
import org.springframework.test.web.reactive.server.WebTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import me.ahoo.wow.api.decide.Decision as WowDecision
const val CONTEXT = "shop"

data class OpenCart(val note: String = "")
data class AddItem(val sku: String)

/** A command mounted under the cart (decision D182): [importer] turns it into [OpenCart]. */
data class ImportCart(val legacyNote: String = "")

class Cart {
    var items = 0
}

data class CartOpened(val note: String)
data class ItemAdded(val sku: String)

/**
 * The cart named [name] of [context]: `cart` of [CONTEXT], or longer names a test of the routes' lengths gives; with
 * [ImportCart] mounted when [mounted].
 */
fun cartModelOf(name: String, context: String = CONTEXT, mounted: Boolean = false) = aggregate<Cart>(context, name) {
    initial { Cart() }
    decide<OpenCart>(Creation.REQUIRED) { _, body -> WowDecision.events(CartOpened(body.note)) }
    decide<AddItem> { _, body -> WowDecision.events(ItemAdded(body.sku)) }
    if (mounted) {
        mount<ImportCart>()
    }
    evolve<CartOpened> { }
    evolve<ItemAdded> { items++ }
}

val cartModel = cartModelOf("cart")

/** Imports a cart of [CONTEXT]: the mounted [ImportCart] becomes [OpenCart], to the aggregate the request names, if any. */
val importer = object : CommandTransformer {
    override val input = CommandType("$CONTEXT.cart.ImportCart", ImportCart::class.java)

    override suspend fun transform(input: CommandInput): CommandTarget = CommandTarget(
        CommandType("$CONTEXT.cart.OpenCart", OpenCart::class.java),
        OpenCart((input.body as ImportCart).legacyNote),
        input.aggregateId,
        input.headers,
    )
}

/**
 * The Manifest of [cartModel], or of the cart named [aggregate] of [context], as the compiler writes it: its commands,
 * [ImportCart] mounted when [mounted], the commands [internal] lists `@InternalCommand`, `DeleteAggregate`, its
 * rebuild, and jobs.
 */
fun cartManifest(
    aggregate: String = "cart",
    context: String = CONTEXT,
    mounted: Boolean = false,
    internal: Set<String> = emptySet(),
): Manifest {
    fun command(name: String, creation: Creation) = CommandManifest(
        name = name,
        schema = Manifest.schemaRef(name),
        creation = creation,
        routes = CommandRoutes.of(context, aggregate, name, creation),
        internal = name in internal,
    )
    return Manifest(
        service = ServiceInfo("shop-service"),
        contexts = listOf(
            ContextManifest(
                name = context,
                aggregates = listOf(
                    AggregateManifest(
                        name = aggregate,
                        state = StateManifest(Manifest.schemaRef("Cart")),
                        commands = listOf(
                            command("AddItem", Creation.NONE),
                            command("OpenCart", Creation.REQUIRED),
                        ) + listOfNotNull(
                            CommandManifest(
                                name = "ImportCart",
                                schema = Manifest.schemaRef("ImportCart"),
                                routes = CommandRoutes.of(context, aggregate, "ImportCart", Creation.NONE, true),
                                mounted = true,
                                transformsTo = listOf("$context.$aggregate.OpenCart"),
                                internal = "ImportCart" in internal,
                            ).takeIf { mounted },
                        ) + listOf(
                            SystemCommands.lifecycle(context, aggregate, SystemCommands.DELETE_AGGREGATE),
                            SystemCommands.rebuild(context, aggregate),
                        ),
                    ),
                ),
                commands = SystemCommands.jobs(context),
            ),
        ),
        errors = FrameworkErrors.ALL,
    )
}

/** What CoSec is asked: the action (`service:verb`) and the resource (`type/id`) of a request or of a check. */
class Asked(val action: String, val resource: String, val principal: String?, val app: String, val space: String) {
    override fun toString(): String = "$action $resource"
}

/**
 * CoSec's pipeline over the [platform] document, by default one that permits every request: the principal of the bearer
 * token `<id>;<tenant>;<roles>;<app>;<attributes>` (roles comma-separated, `role@space` in a space; the app the token is
 * for; attributes `name=value`, comma-separated; empty parts left out), the route map of [manifest], and its
 * [checker], which permits what [permits] says. [asked] records what the pipeline decided and what the checker was
 * asked, in that order.
 */
class CoSecPipeline(
    private val host: String? = null,
    var permits: (Asked) -> Boolean = { true },
    manifest: Manifest = cartManifest(),
    platform: String = PERMIT_ALL,
) {
    val asked = CopyOnWriteArrayList<Asked>()

    private val documents = InMemorySnapshotDocumentStore().apply {
        put(SnapshotKey.Platform, SnapshotDocuments.read(platform.toByteArray()))
    }

    private val recorder = object : DecisionListener {
        override val name: String = "asked"

        // Delivered before the outcome, so a test reads what the request was decided as once it is answered.
        override val delivery: Delivery = Delivery.REQUIRED

        override suspend fun onDecision(event: DecisionEvent) {
            val action = event.action ?: return
            val resource = checkNotNull(event.resource)
            asked += Asked(
                "${action.namespace}:${action.verb}",
                if (resource.id.isEmpty()) resource.type else "${resource.type}/${resource.id}",
                event.subject.id.takeIf { event.subject.authenticated },
                event.scope?.app?.value.orEmpty(),
                event.scope?.space?.value.orEmpty(),
            )
        }
    }

    val pipeline: Pipeline = Pipeline.builder({ credentials -> authenticate(credentials) }, documents)
        .routes(
            RouteMap.of(
                CoSecActions.routes(manifest).routes.map { RouteMap.Located(it, "cosec-routes.json") }
            )
        )
        .listener(recorder)
        .build()
        .also { pipeline -> check(runBlocking { pipeline.awaitDocuments() }.isEmpty()) }

    /** CoSec's checker of this pipeline, asked as the authorizers ask it, deciding as [permits] says. */
    val checker: AuthorizationChecker = spyk(AuthorizationChecker(pipeline)).also { checker ->
        coEvery { checker.check(any<SecurityContext>(), any<String>(), any<String>()) } coAnswers {
            val security = firstArg<SecurityContext>()
            val asked = Asked(
                secondArg(),
                thirdArg(),
                security.principal.id.takeIf { security.principal.authenticated },
                security.scope.appId,
                security.scope.spaceId,
            )
            this@CoSecPipeline.asked += asked
            permits(asked) && callOriginal()
        }
    }

    /** The security context the pipeline permits a `POST [path]` with [token] and [headers] in. */
    suspend fun security(
        token: String?,
        headers: Map<String, String> = emptyMap(),
        path: String = "/shop/cart/c-1/add-item",
    ): SecurityContext {
        val all = headers + (token?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty())
        val outcome = pipeline.evaluate(
            HttpFacts(
                method = "POST",
                rawPath = path,
                rawQuery = null,
                headers = Headers.of(all.mapValues { listOf(it.value) }),
                cookies = Cookies.of(emptyMap()),
                remoteAddress = "10.0.0.1",
                host = HostScope(host?.let(::AppId)),
            )
        )
        asked.clear()
        return checkNotNull(outcome.security) { "The pipeline refused the request: ${outcome.status}" }
            .securityContext
    }

    private fun authenticate(credentials: Credentials): AuthnResult {
        val token = credentials.token ?: return AuthnResult.Anonymous
        val parts = token.removePrefix("Bearer ").split(';') + List(5) { "" }
        val tenant = parts[1].ifBlank { SecurityContext.DEFAULT_TENANT_ID }
        val attributes = parts[4].split(',').filter { '=' in it }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        val (method, credential) = credentialOf(parts[5].trim())
        return AuthnResult.Authenticated(
            AuthenticatedPrincipal(
                PrincipalId(parts[0]),
                TenantId(tenant),
                MembershipClaims.parse(parts[2].split(',').filter(String::isNotBlank), emptyList()),
                attributes,
                credential = credential,
                app = parts[3].ifBlank { null }?.let(::AppId),
            ),
            method,
        )
    }

    private fun credentialOf(spec: String): Pair<Identity.Method, Identity.Credential?> {
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val expiresAt = now.plusSeconds(300)
        val customMethod = Identity.Method("test")
        return when (spec) {
            "" -> customMethod to null
            "person" -> customMethod to Identity.Credential(
                customMethod,
                Identity.Credential.Kind.PERSON,
                "jti-person",
                expiresAt,
                issuedAt = now,
            )
            "workload" -> customMethod to Identity.Credential(
                customMethod,
                Identity.Credential.Kind.WORKLOAD,
                "jti-workload",
                expiresAt,
                issuedAt = now,
            )
            "api-key" -> Identity.Method.API_KEY to Identity.Credential(
                Identity.Method.API_KEY,
                Identity.Credential.Kind.WORKLOAD,
                "key-1",
                expiresAt,
                issuedAt = now,
            )
            else -> error("Unknown test credential spec: $spec")
        }
    }

    companion object {
        /** Every request and check permitted, for anyone, in any app and space. */
        const val PERMIT_ALL = """
            {
              "schema": 2,
              "revision": 1,
              "publishedAt": "2026-11-17T00:00:00Z",
              "policies": [{ "id": "all", "statements": [{ "name": "all", "effect": "allow", "action": "*" }] }],
              "bindings": [{ "id": "all", "subject": "*", "app": "*", "space": "*", "policy": "all" }]
            }
        """
    }
}

/** A security context whose principal [id] no credential proved: one no request of CoSec's pipeline gives a caller. */
fun unproven(id: String, tenant: String = "acme", roles: List<String> = emptyList()): SecurityContext =
    handBuilt(id, tenant, roles, authenticated = false)

/**
 * A security context of the principal [id], [authenticated] or not, built by code of the application's own rather
 * than by CoSec's pipeline: the only way to one whose authenticated principal's id is blank, since CoSec 8.0.0-beta.8
 * makes no principal of a blank id (`IDN-38`).
 */
fun handBuilt(
    id: String,
    tenant: String = "acme",
    roles: List<String> = emptyList(),
    authenticated: Boolean = true,
): SecurityContext =
    object : SecurityContext {
        override val tenantId = tenant
        override val principal = object : CoSecPrincipal {
            override val id = id
            override val authenticated = authenticated
            override val attributes = emptyMap<String, Any>()
        }
        override val scope = object : SecurityScope {
            override val appId = ""
            override val spaceId = ""
            override val roles = roles
        }
        override val forwardedIdentity = null
    }

/** The caller `alice` of tenant `acme` in space `s1`, as the resolver makes it of `alice;acme;editor@s1`. */
fun editor(): Caller = Caller(
    tenantId = "acme",
    scope = Scope("alice", "s1"),
    subject = "alice",
    attributes = mapOf(Caller.ROLES to listOf("editor")),
)

/**
 * An in-memory node serving [cartModel], or the cart named [aggregate] of [context], behind [wowRoutes], its commands and its state
 * reads, authenticated by [callers] behind CoSec's [cosec]; with the service [routes] of its context, which [handlers]
 * serve, their commands sent through the node's own client; with [ImportCart] mounted, and [importer], when [mounted];
 * the commands [internal] lists `@InternalCommand`.
 */
class CoSecNode(
    callers: CallerResolver,
    val cosec: CoSecPipeline = CoSecPipeline(),
    options: WowHttpOptions = WowHttpOptions(),
    transformers: List<CommandTransformer> = emptyList(),
    authorizer: CommandAuthorizer = CommandAuthorizer.ALLOW_ALL,
    aggregate: String = "cart",
    context: String = CONTEXT,
    rebuilds: Boolean = false,
    routes: List<ServiceRouteManifest> = emptyList(),
    handlers: List<ServiceRouteHandler> = emptyList(),
    routeAuthorizers: List<ServiceRouteAuthorizer> = emptyList(),
    mounted: Boolean = false,
    internal: Set<String> = emptySet(),
) {
    private val registry = WaitRegistry()
    private val kernel = Kernel(InMemoryEventLog(partitions = 2))
    private val models = ModelRegistry(
        listOf(
            if (aggregate == "cart" && context == CONTEXT && !mounted) {
                cartModel
            } else {
                cartModelOf(aggregate, context, mounted)
            },
        ) +
            listOfNotNull(SnapshotRebuildModel.model(context, setOf(aggregate)).takeIf { rebuilds }),
    )
    private val manifest = cartManifest(aggregate, context, mounted, internal).let { manifest ->
        manifest.copyWith(contexts = manifest.contexts.map { it.copyWith(routes = routes) })
    }
    private val reads = KernelStateReads(
        models,
        mapOf(context to KernelStateReads.ContextReads(kernel, InMemorySnapshotStore())),
    )
    private val coordinator = WaitCoordinator(
        Executor(kernel),
        registry,
        SubscriptionDirectory.NONE,
        LocalSignalSender("node-1", registry),
        Origin("shop-service", "node-1"),
        WaitOptions(maxTimeout = 30.seconds),
    )
    private val gateway = CommandGateway(
        models,
        mapOf(context to coordinator),
        authorizer = authorizer,
        transformers = transformers + listOfNotNull(importer.takeIf { mounted }),
        committed = CommittedRequests.NONE,
        policies = WritePolicies.NONE,
    )

    /**
     * The internal port's call routes (decision D193) of this node, their callers from [internalCallers], each service
     * calling what [permits] lets it.
     */
    fun calls(internalCallers: CallerResolver, permits: CallPermits = CallPermits(emptyMap())): WebTestClient =
        WebTestClient.bindToRouterFunction(callRoutes(manifest, gateway, internalCallers, permits = permits)).build()
    val client: WebTestClient = WebTestClient
        .bindToRouterFunction(
            wowRoutes(
                manifest,
                gateway,
                reads = reads,
                callerResolver = callers,
                options = options,
                routes = ServiceRoutes(handlers, routeAuthorizers, commands = InProcessCommandClient(gateway)),
                commandNames = NodeRouteCommandNames(models, ContractDirectory(manifest)),
            ),
        )
        .webFilter<WebTestClient.RouterFunctionSpec>(CoSecTestBindings.filter(cosec.pipeline))
        .build()
        .mutate()
        .responseTimeout(Duration.ofSeconds(10))
        .build()

    /** Sends `POST [path]` with [headers] and answers the status and the JSON body. */
    fun post(path: String, body: String = "{}", headers: Map<String, String> = emptyMap()): Pair<Int, JsonNode?> {
        val result = client.post().uri(path)
            .headers { http -> headers.forEach { (name, value) -> http.set(name, value) } }
            .header("Content-Type", "application/json")
            .bodyValue(body)
            .exchange()
            .expectBody(String::class.java)
            .returnResult()
        return result.status.value() to result.responseBody?.takeIf { it.isNotBlank() }?.let(json::readTree)
    }

    /** Sends `GET [path]` with [headers] and answers the status and the JSON body. */
    fun get(path: String, headers: Map<String, String> = emptyMap()): Pair<Int, JsonNode?> {
        val result = client.get().uri(path)
            .headers { http -> headers.forEach { (name, value) -> http.set(name, value) } }
            .exchange()
            .expectBody(String::class.java)
            .returnResult()
        return result.status.value() to result.responseBody?.takeIf { it.isNotBlank() }?.let(json::readTree)
    }
}

val json: JsonMapper = JsonMapper.builder().build()
