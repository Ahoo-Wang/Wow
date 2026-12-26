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

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.query.QueryStreams
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.engine.ReadFacade
import me.ahoo.wow.query.events.EventQueryGateways
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.state.SnapshotPolicyGateway
import me.ahoo.wow.runtime.state.KernelStateReads
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.springframework.http.MediaType
import tools.jackson.databind.JsonNode

val cartType = AggregateType(CONTEXT, "cart")

/** [cartManifest] with the cart's query models (decision D128) and its state schema. */
fun queryManifest(
    ownership: Ownership = Ownership.OWNER,
    idSource: AggregateIdSource = AggregateIdSource.ASSIGNED,
): Manifest {
    val manifest = cartManifest(ownership = ownership, idSource = idSource)
    return manifest.copyWith(
        contexts = manifest.contexts.map { context ->
            context.copyWith(
                aggregates = context.aggregates.map {
                    it.copyWith(
                        queries = QueryRoutes.queries(context.name, it.name, snapshots = true),
                        events = listOf(
                            EventManifest("CartOpened", schema = Manifest.schemaRef("CartOpened")),
                            EventManifest("ItemAdded", schema = Manifest.schemaRef("ItemAdded")),
                        ),
                    )
                },
            )
        },
        defs = mapOf(
            "Cart" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "items" to mapOf("type" to "integer"),
                    "note" to mapOf("type" to "string"),
                ),
            ),
            "CartOpened" to mapOf("type" to "object", "properties" to mapOf("note" to mapOf("type" to "string"))),
            "ItemAdded" to mapOf(
                "type" to "object",
                "properties" to mapOf("sku" to mapOf("type" to "string"), "quantity" to mapOf("type" to "integer")),
            ),
        ),
    )
}

/**
 * The events query gateway of the cart over [log] (decision D235), as the host builds one over a log in memory:
 * the Manifest's events schema, the scope policy and [masks].
 */
fun cartEvents(
    log: EventLog,
    entryPolicy: QueryEntryPolicy = QueryEntryPolicy.DEFAULT,
    tenants: TenantPolicy = TenantPolicy.CALLERS,
    manifest: Manifest = queryManifest(),
    masks: PayloadMasks = PayloadMasks.NONE,
    storage: QueryBindings<AggregateType> = InMemoryEventQueryStorage.of(log),
    crossTenant: Boolean = false,
    authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    freshness: () -> FreshnessSignal = { FreshnessSignal.UNKNOWN },
): QueryGateway {
    val schemas = EventsQuerySchemas(manifest)
    val catalog = QuerySchemaCatalog(
        QueryBackendStorages(events = storage),
        QueryModelCompiler.of(events = schemas),
    )
    return EventQueryGateways.create(
        cartType,
        checkNotNull(storage.binding(cartType)).backend,
        catalog.provider(QueryModelRef.Events(cartType)),
        policies = listOf(
            ScopeQueryPolicy(
                tenants,
                ownerships = QueryOwnership.of(manifest),
                restrictions = OwnerRestrictions.BY_OWNERSHIP,
                crossTenant = crossTenant
            ),
        ),
        entryPolicy = entryPolicy,
        masks = masks,
        authorizer = authorizer,
        freshness = freshness,
    )
}

/** The snapshot query gateway of the cart over [storage], as the host builds one: Manifest schema, scope policy. */
fun cartSnapshots(
    storage: QueryBindings<AggregateType>,
    entryPolicy: QueryEntryPolicy = QueryEntryPolicy.DEFAULT,
    tenants: TenantPolicy = TenantPolicy.CALLERS,
    policies: List<QueryPolicy> = emptyList(),
    manifest: Manifest = queryManifest(),
    crossTenant: Boolean = false,
    authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    freshness: () -> FreshnessSignal = { FreshnessSignal.UNKNOWN },
): QueryGateway {
    val catalog = QuerySchemaCatalog(
        QueryBackendStorages(storage),
        QueryModelCompiler.of(listOf(ManifestQuerySchemaSource(manifest))),
    )
    return DefaultQueryGateway(
        QueryModelRef.Snapshot(cartType),
        checkNotNull(storage.binding(cartType)).backend,
        catalog.provider(QueryModelRef.Snapshot(cartType)),
        policies = listOf(
            ScopeQueryPolicy(tenants, ownerships = QueryOwnership.of(manifest), restrictions = OwnerRestrictions.BY_OWNERSHIP, crossTenant = crossTenant),
        ) + policies,
        entryPolicy = entryPolicy,
        authorizer = authorizer,
        freshness = freshness,
    )
}

/**
 * An [HttpNode] whose cart is queried: its snapshots from [storage] (or the gateway [snapshots] makes of it), its
 * events from the node's log.
 */
class QueryNode(
    val storage: InMemoryQueryStorage = InMemoryQueryStorage(),
    entryPolicy: QueryEntryPolicy = QueryEntryPolicy.DEFAULT,
    defaultListSize: Int = HttpQueries.DEFAULT_LIST_SIZE,
    tenants: TenantPolicy = TenantPolicy.CALLERS,
    snapshots: (QueryGateway) -> QueryGateway? = { it },
    snapshotFreshness: () -> FreshnessSignal = { FreshnessSignal.UNKNOWN },
    eventsFreshness: () -> FreshnessSignal = { FreshnessSignal.UNKNOWN },
    /** The application's query policies of the cart's snapshots, beside the scope policy. */
    policies: List<QueryPolicy> = emptyList(),
    /** The node's Manifest: the cart's query models and state schema, its sensitive fields among them. */
    manifest: Manifest = queryManifest(),
    /** How lists stream as server-sent events. */
    val streams: QueryStreams = QueryStreams(),
    /** Whether queries may cross tenants (`wow.query.allow-cross-tenant`). */
    crossTenant: Boolean = false,
    /** The application's problem mappers, in order (#6510). */
    mappers: List<ProblemMapper> = emptyList(),
    /** Whether the node shares its `DISPLAY` values with a peer that asks (`wow.query.sensitivity.display-shared`). */
    displayShared: Boolean = true,
    /** The most streams a state read replays. */
    maxReplay: Int = KernelStateReads.DEFAULT_MAX_REPLAY,
    /** The application's read authorizer, asked of the cart's queries, descriptors and state reads. */
    readAuthorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    /** The cart model's ownership, matching [manifest]. */
    ownership: Ownership = Ownership.OWNER,
    /** The application's caller resolver. */
    callers: CallerResolver = headerCallers,
) {
    private val cart = cartSnapshots(
        storage,
        entryPolicy,
        tenants = tenants,
        policies = policies,
        manifest = manifest,
        crossTenant = crossTenant,
        authorizer = readAuthorizer,
        freshness = snapshotFreshness,
    )
    private val gateway = snapshots(cart)

    /** As the host builds one (review R3.3-3): the policies of a cart whose snapshots are not queried. */
    private val policyGateway = if (gateway == null && policies.isNotEmpty()) {
        val catalog = QuerySchemaCatalog(compiler = QueryModelCompiler.of(listOf(ManifestQuerySchemaSource(manifest))))
        SnapshotPolicyGateway(
            cartType,
            catalog.policyProvider(cartType),
            listOf(
                ScopeQueryPolicy(tenants, ownerships = QueryOwnership.of(manifest), restrictions = OwnerRestrictions.BY_OWNERSHIP, crossTenant = crossTenant),
            ) + policies,
            entryPolicy,
        )
    } else {
        null
    }
    val http: HttpNode = HttpNode(
        manifest = manifest,
        tenants = tenants,
        mappers = mappers,
        maxReplay = maxReplay,
        ownership = ownership,
        callers = callers,
    ) { log ->
        HttpQueries(
            snapshots = listOfNotNull(gateway),
            events = listOf(
                cartEvents(
                    log,
                    entryPolicy = entryPolicy,
                    tenants = tenants,
                    manifest = manifest,
                    masks = PayloadMasks(manifest),
                    crossTenant = crossTenant,
                    authorizer = readAuthorizer,
                    freshness = eventsFreshness,
                ),
            ),
            defaultListSize = defaultListSize,
            policies = listOfNotNull(policyGateway),
            streams = streams,
            crossTenant = crossTenant,
            displayShared = displayShared,
            // The state reads' facade, as the host's engine builds it, when the application has a read authorizer.
            reads = if (readAuthorizer === ReadAuthorizer.ALLOW_ALL) {
                null
            } else {
                ReadFacade(
                    { type -> if (type == cartType) gateway ?: policyGateway else null },
                    PayloadMasks(manifest),
                    targets = QueryTargets(
                        tenants,
                        QueryOwnership.of(manifest),
                        OwnerRestrictions.BY_OWNERSHIP,
                        crossTenant
                    ),
                    authorizer = readAuthorizer,
                )
            },
        )
    }

    /** Stores the snapshot of cart [id] at [version] owned by [owner], with [items] items. */
    fun save(
        id: String,
        owner: String? = "alice",
        items: Int = 1,
        version: Int = 1,
        deleted: Boolean = false,
        tenant: String = TENANT,
        space: String? = null,
    ) {
        storage.save(
            SnapshotRecord(
                ref = cartType.ref(tenant, id),
                version = version,
                schemaFingerprint = "fp",
                state = """{"items":$items,"note":"cart $id"}""",
                scope = Scope(owner, space),
                deleted = deleted,
                firstEventTime = 1000L,
                lastEventTime = 1000L + version,
            ),
        )
    }

    /** `POST /shop/cart/{model}/query` with [body] as [user]. */
    fun query(
        body: String?,
        user: String? = "alice",
        model: String = QueryRoutes.SNAPSHOT,
        headers: Map<String, String> = emptyMap(),
    ): Answer = http.post("/shop/cart/$model/query", body, user, headers)

    /** `GET /shop/cart/{model}/query`, the descriptor. */
    fun describe(
        model: String = QueryRoutes.SNAPSHOT,
        user: String? = "alice",
        headers: Map<String, String> = emptyMap(),
    ): Answer = http.get("/shop/cart/$model/query", user, headers)

    /** A streamed `list` of [body]: its events, each `event` to `data`. */
    fun stream(
        body: String,
        model: String = QueryRoutes.SNAPSHOT,
        user: String = "alice",
        lastEventId: String? = null,
    ): Streamed {
        val result = http.client.post().uri("/shop/cart/$model/query")
            .header("X-User", user)
            .header("Content-Type", "application/json")
            .headers { headers -> lastEventId?.let { headers.set("Last-Event-ID", it) } }
            .accept(MediaType.TEXT_EVENT_STREAM)
            .bodyValue(body)
            .exchange()
            .expectBody(String::class.java)
            .returnResult()
        val body = result.responseBody.orEmpty()
        val contentType = result.responseHeaders.contentType?.toString()
        if (contentType?.startsWith("text/event-stream") != true) {
            return Streamed(result.status.value(), contentType, emptyList(), body)
        }
        val events = body.split("\n\n").filter { it.isNotBlank() }.map { block ->
            val lines = block.lines()
            val event = lines.firstOrNull { it.startsWith("event:") }?.removePrefix("event:")?.trim()
            val id = lines.firstOrNull { it.startsWith("id:") }?.removePrefix("id:")?.trim()
            val data = lines.filter { it.startsWith("data:") }.joinToString("\n") { it.removePrefix("data:") }
            StreamedEvent(event, id, json.readTree(data))
        }
        return Streamed(result.status.value(), contentType, events, body)
    }
}

class StreamedEvent(val event: String?, val id: String?, val data: tools.jackson.databind.JsonNode)

class Streamed(val status: Int, val contentType: String?, val events: List<StreamedEvent>, val body: String) {
    /** The `row` events. */
    val rows: List<StreamedEvent>
        get() = events.filter { it.event == "row" }

    /** The data of the `end` event, the last one, or null when the stream ended without one. */
    val end: tools.jackson.databind.JsonNode?
        get() = events.lastOrNull()?.takeIf { it.event == "end" }?.data
}
