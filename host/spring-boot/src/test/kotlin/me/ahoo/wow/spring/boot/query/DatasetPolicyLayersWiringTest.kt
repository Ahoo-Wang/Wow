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

package me.ahoo.wow.spring.boot.query

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.AccessResolveClient
import me.ahoo.wow.client.AccessResolveException
import me.ahoo.wow.client.AccessResolveResult
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.ForwardedHeaders
import me.ahoo.wow.client.Port
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.cosec.CoSecCallerOptions
import me.ahoo.wow.cosec.CoSecIdentity
import me.ahoo.wow.cosec.CoSecIdentityCallerResolver
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.internal.InternalPort
import me.ahoo.wow.http.internal.InternalPortSettings
import me.ahoo.wow.http.internal.accessResolveRoutes
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.wowRoutes
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.ColumnAction
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.GovernedAccessPolicy
import me.ahoo.wow.query.policy.GovernedAggregates
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.http.AccessResolveCallerResolver
import me.ahoo.wow.spring.boot.http.NodeInternalPort
import me.ahoo.wow.spring.boot.http.NodePeers
import me.ahoo.wow.spring.boot.security.CoSecAutoConfiguration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end verification of a dataset's policy across Layers 1 (declarative IR), 2 (internal HTTP partial evaluation
 * with forwarded `CoSec-Identity` and fail-closed caching), and 3 (multi-bean `@WowSpi DatasetPolicyResolver`
 * composition via `AND` + per-role HTTP `ETag` isolation).
 */
@OptIn(ExperimentalWowApi::class)
class DatasetPolicyLayersWiringTest {
    private data class OrderState(val id: String)
    private data class CustomerState(val id: String)

    private val orderType = AggregateType("ordering", "order")
    private val customerType = AggregateType("crm", "customer")
    private val datasetType = DatasetName.of("analytics", "orders_with_customer")

    private val deptAttr: AccessAttribute.Single<OrderState, String> =
        AccessAttribute.single("department", String::class.java)
    private val regionAttr: AccessAttribute.Single<CustomerState, String> =
        AccessAttribute.single("region", String::class.java)
    private val channelAttr: AccessAttribute.Single<Any, String> =
        AccessAttribute.single("channel", String::class.java)

    private val orderDeclarativePolicy = accessPolicy<OrderState> {
        read(deptAttr eq callerClaim("dept"))
        write(denyAll())
    }

    private fun crmManifest(ownership: Ownership = Ownership.TENANT): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "crm",
                aggregates = listOf(
                    AggregateManifest(
                        name = "customer",
                        ownership = ownership,
                        state = StateManifest(schema = "{}"),
                        access = listOf(AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING, false)),
                    ),
                ),
            ),
        ),
    )

    private fun cosecIdentityHeader(
        subject: String,
        tenant: String = "t1",
        roles: List<String> = emptyList(),
        attributes: Map<String, List<String>> = emptyMap(),
        ttl: Duration = Duration.ofMinutes(5),
    ): String = CoSecIdentity(
        subject = subject,
        roles = roles,
        tenant = tenant,
        ttl = ttl,
        attributes = attributes,
    ).header()

    private fun wideDataset(
        crmMode: DatasetJoinAccessMode = DatasetJoinAccessMode.MASK_COLUMNS,
        crmRole: DatasetAccessSourceRole = DatasetAccessSourceRole.LEFT,
    ): QueryDataset = QueryDataset.of(datasetType) {
        tenant("tenant_id")
        identity("order_id")
        lineage(QueryDatasetLineage.NONE)
        storage(WowJson.mapper.createObjectNode().put("table", "orders_with_customer"))
        // Layer 1 declarative IR on PRIMARY order source (0 RPC).
        accessSource(
            QueryDatasetAccessSource(
                alias = "ord",
                aggregate = orderType,
                role = DatasetAccessSourceRole.PRIMARY,
                mode = DatasetJoinAccessMode.RESTRICT,
                accessColumnPrefix = "__access_ord_",
                rawAccessColumn = "__access_ord__raw",
                ownership = Ownership.TENANT,
                accessRule = orderDeclarativePolicy.readRule!!,
            ),
        )
        // Layer 2 delegated closure policy on CRM customer source (no local policy, no Layer 1 IR -> HTTP RPC).
        accessSource(
            QueryDatasetAccessSource(
                alias = "cust",
                aggregate = customerType,
                role = crmRole,
                mode = crmMode,
                accessColumnPrefix = "__access_cust_",
                rawAccessColumn = "__access_cust__raw",
                ownership = Ownership.TENANT,
                dependentColumns = if (crmMode == DatasetJoinAccessMode.MASK_COLUMNS) {
                    setOf("customer_tier")
                } else {
                    emptySet()
                },
            ),
        )
        field("tenant_id") { types(QueryValueType.STRING) }
        field("order_id") { types(QueryValueType.STRING) }
        field("channel") { types(QueryValueType.STRING) }
        field("amount") { types(QueryValueType.INTEGER) }
        field("customer_tier") { types(QueryValueType.STRING) }
        field("customer_ssn") { types(QueryValueType.STRING) }
        sensitive("customer_ssn", SensitivityLevel.CONFIDENTIAL, QueryMask.FULL)
    }

    /** The wide dataset with its CRM source joined so that a denial refuses the query, and so that it masks columns. */
    private val restricted = wideDataset(DatasetJoinAccessMode.RESTRICT, DatasetAccessSourceRole.INNER)
    private val masked = wideDataset(DatasetJoinAccessMode.MASK_COLUMNS, DatasetAccessSourceRole.LEFT)

    private class CapturingBindings : QueryBindings<QueryDataset> {
        var lastFilter: FilterExpression? = null
        private val delegate = InMemoryDatasetStorage()

        override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend> {
            val row = WowJson.mapper.createObjectNode().apply {
                put("tenant_id", "t1")
                put("order_id", "o1")
                put("channel", "web")
                put("amount", 100)
                put("customer_tier", "gold")
                put("customer_ssn", "123-45-6789")
            }
            val inMemory = delegate.binding(key)!!
            val backend = object : QueryBackend {
                override val ref: QueryModelRef = QueryModelRef.Dataset(key.name)
                override val cursorPositions: CursorPositionCodec = inMemory.backend.cursorPositions

                override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> {
                    lastFilter = query.query.filter
                    return flowOf(row.deepCopy())
                }

                override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage {
                    lastFilter = query.query.filter
                    return BackendPage(listOf(row.deepCopy()))
                }

                override suspend fun count(query: AdmittedQuery<me.ahoo.wow.api.query.CountQuery>): Long {
                    lastFilter = query.query.filter
                    return 1L
                }

                override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> {
                    lastFilter = query.query.filter
                    return emptyFlow()
                }
            }
            return QueryBackendBinding.of(backend, inMemory.storage)
        }
    }

    @Test
    @Suppress("LongMethod")
    fun `Layers 1, 2 (real internal HTTP with CoSec-Identity + cache), and 3 (AND resolvers) cooperate end to end`() =
        runTest {
            val crmHits = AtomicInteger(0)
            // Layer 2 closure policy on the CRM owning service (arbitrary Kotlin logic, no declarative IR).
            val crmClosurePolicy = accessPolicy<CustomerState> {
                read { caller ->
                    crmHits.incrementAndGet()
                    val region = caller.attributes["region"]?.firstOrNull()
                    if (region != null) {
                        AccessPredicate.Comparison(regionAttr, AccessOperator.EQUAL, listOf(region))
                    } else {
                        AccessPredicate.Denied
                    }
                }
                write(denyAll())
            }
            val crmAccess = AccessPolicies.of(
                manifest = crmManifest(),
                contexts = setOf("crm"),
                policies = listOf(crmClosurePolicy),
                aggregatesOf = { listOf(customerType) },
            )
            val cosecResolver = CoSecIdentityCallerResolver(CoSecCallerOptions(defaultTenant = "t1"))
            val internalPort = InternalPort.of(
                InternalPortSettings(port = 0, bindHost = "127.0.0.1"),
                accessResolveRoutes(
                    manifest = crmManifest(),
                    access = crmAccess,
                    callerResolver = NodeInternalPort.accessResolveCallerResolver(listOf(cosecResolver), null),
                    options = WowHttpOptions(),
                ),
            )
            internalPort.start()
            try {
                val baseUri = URI.create("http://127.0.0.1:${internalPort.boundPort}")
                val endpoints = EndpointResolver { context, port ->
                    if (context == "crm" && port == Port.INTERNAL) baseUri else null
                }
                val resolveClient = AccessResolveClient(
                    service = "analytics-service",
                    endpoints = endpoints,
                    identityHeaders = UserCredential.FORWARDED::headers,
                )
                val sourceResolver = RemoteDatasetAccessSourceResolver(resolveClient)
                val bindings = CapturingBindings()

                // Two Layer 3 enterprise resolvers composed via AND.
                val layer3A = DatasetPolicyResolver { _, _, _ ->
                    DatasetPolicyDecision.of(
                        rowFilter = AccessPredicate.Comparison(channelAttr, AccessOperator.EQUAL, listOf("web")),
                        columnActions = mapOf(
                            "customer_tier" to ColumnAction.MASK,
                            "customer_ssn" to ColumnAction.ALLOW, // Cannot weaken CONFIDENTIAL floor.
                        ),
                    )
                }
                val layer3B = DatasetPolicyResolver { caller, _, _ ->
                    if (caller.hasRole("k_anon") == true) {
                        DatasetPolicyDecision.of(minGroupCount = 3)
                    } else {
                        DatasetPolicyDecision.of(minGroupCount = 1)
                    }
                }

                val engine = QueryEngine.Builder(Manifest())
                    .datasets(QueryDatasets(listOf(wideDataset())), bindings)
                    .datasetAccessSourceResolver(sourceResolver)
                    .datasetPolicyResolvers(listOf(layer3A, layer3B))
                    .build()
                val gw = engine.datasets[datasetType]!!
                val alice = QueryCaller.of(
                    Caller.of(
                        subject = "alice",
                        tenantId = "t1",
                        roles = setOf("analyst"),
                        attributes = mapOf("dept" to listOf("sales"), "region" to listOf("east")),
                    ),
                )
                val aliceIdentity = cosecIdentityHeader(
                    subject = "alice",
                    tenant = "t1",
                    roles = listOf("analyst"),
                    attributes = mapOf("dept" to listOf("sales"), "region" to listOf("east")),
                )

                // Run under forwarded CoSec-Identity: Layer 1 (0 RPC) + Layer 2 (1 HTTP RPC) + Layer 3 (AND).
                val rows = withContext(ForwardedHeaders(mapOf(CoSecIdentity.HEADER to aliceIdentity))) {
                    gw.list(ListQuery(MatchAllFilter), alice).toList()
                }
                rows.size.assert().isEqualTo(1)
                rows[0]["customer_tier"].asString().assert().isEqualTo("***")
                rows[0]["customer_ssn"].asString().assert().isNotEqualTo("123-45-6789")
                crmHits.get().assert().isEqualTo(1)

                // Verify all 3 layers' filters were composed via AND into the admitted query!
                val conjuncts = flattenAnd(bindings.lastFilter!!)
                val sourceRestrictions = conjuncts.mapNotNull { DatasetAccess.sourcePredicateOf(it) }.toMap()
                sourceRestrictions.keys.assert().containsExactlyInAnyOrder("ord", "cust")
                sourceRestrictions["ord"].assert().isEqualTo(EqualFilter(QueryField("department"), "sales"))
                sourceRestrictions["cust"].assert().isEqualTo(EqualFilter(QueryField("region"), "east"))
                conjuncts.any { it == EqualFilter(QueryField("channel"), "web") }.assert().isTrue()

                // Second call hits Layer 2 short-TTL cache: 0 additional CRM HTTP calls!
                withContext(ForwardedHeaders(mapOf(CoSecIdentity.HEADER to aliceIdentity))) {
                    gw.list(ListQuery(MatchAllFilter), alice).toList()
                }
                crmHits.get().assert().isEqualTo(1)

                // Bare Wow-Call is ALWAYS refused fail-closed -> LEFT + MASK_COLUMNS masks cust to MatchNoneFilter!
                val bob = QueryCaller.of(
                    Caller.of(
                        subject = "bob",
                        tenantId = "t1",
                        attributes = mapOf("dept" to listOf("sales")),
                    ),
                )
                withContext(ForwardedHeaders(mapOf(WowHeaders.CALL to "vouched-service"))) {
                    gw.list(ListQuery(MatchAllFilter), bob).toList()
                }
                val bobSources = flattenAnd(bindings.lastFilter!!)
                    .mapNotNull { DatasetAccess.sourcePredicateOf(it) }.toMap()
                bobSources["ord"].assert().isEqualTo(EqualFilter(QueryField("department"), "sales"))
                bobSources["cust"].assert().isEqualTo(MatchNoneFilter)

                // A caller subject to minGroupCount > 1 fails closed on row-level list reads.
                val kAnonCaller = QueryCaller.of(
                    Caller.of(
                        subject = "carol",
                        tenantId = "t1",
                        roles = setOf("analyst", "k_anon"),
                        attributes = mapOf("dept" to listOf("sales")),
                    ),
                )
                val kAnonDenied = assertThrows<RuntimeException> {
                    gw.list(ListQuery(MatchAllFilter), kAnonCaller).toList()
                }
                (kAnonDenied as QueryError).errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            } finally {
                internalPort.stop()
            }
        }

    @Test
    fun `Layer 2 upstream failure refuses the query on RESTRICT and on LEFT MASK_COLUMNS alike (#10683)`() =
        runTest {
            val client = AccessResolveClient(
                service = "analytics-service",
                endpoints = EndpointResolver { _, _ -> null },
                identityHeaders = UserCredential.FORWARDED::headers,
            )
            withContext(ForwardedHeaders(mapOf(CoSecIdentity.HEADER to cosecIdentityHeader("alice")))) {
                refusalOf(client, restricted).assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                refusalOf(client, masked).assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
            }
            // A caller without an identity to send is refused, not unanswered: its LEFT source is masked.
            refusalOf(client, restricted).assert().isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
            refusalOf(client, masked).assert().isNull()
        }

    @Test
    fun `a service that said no masks a LEFT source and one that could not be asked refuses the query (#10683)`() =
        runTest {
            val denial = AccessResolveResult.of(customerType, false, "crm.closed", null, 0)
            val saidNo = mapOf<String, suspend () -> Map<AggregateType, AccessResolveResult>>(
                "crm.closed" to { mapOf(customerType to denial) },
                // The caller has no identity to send, or the service refused it.
                FrameworkCodes.AUTH_UNAUTHENTICATED to { throw refused(401, FrameworkCodes.AUTH_UNAUTHENTICATED) },
                FrameworkCodes.AUTH_FORBIDDEN to { throw refused(403, FrameworkCodes.AUTH_FORBIDDEN) },
            )
            val notAsked = mapOf<String, suspend () -> Map<AggregateType, AccessResolveResult>>(
                FrameworkCodes.PEER_UNAVAILABLE to { throw refused(null, FrameworkCodes.PEER_UNAVAILABLE) },
                FrameworkCodes.NODE_CLOSING to { throw refused(503, FrameworkCodes.NODE_CLOSING) },
                "crm.broken" to { throw refused(500, "crm.broken") },
            )
            (saidNo + notAsked).forEach { (code, answer) ->
                val client = mockk<AccessResolveClient> {
                    coEvery { resolve(any(), any(), any(), any()) } coAnswers { answer() }
                }
                refusalOf(client, restricted).assert().describedAs(code).isEqualTo(code)
                refusalOf(client, masked).assert().describedAs(code).isEqualTo(code.takeIf { it in notAsked })
            }
            // An answer without the aggregate says nothing of it.
            val silent = mockk<AccessResolveClient> {
                coEvery { resolve(any(), any(), any(), any()) } returns emptyMap()
            }
            refusalOf(silent, restricted).assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
            refusalOf(silent, masked).assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        }

    private fun refused(status: Int?, code: String) = AccessResolveException(status, code, "refused")

    /**
     * The code alice's list of the wide [dataset] is refused with, [client] asking for the policy of its CRM source;
     * null when it answers its row, with that source's columns masked.
     */
    private suspend fun refusalOf(client: AccessResolveClient, dataset: QueryDataset): String? {
        val bindings = CapturingBindings()
        val engine = QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset)), bindings)
            .datasetAccessSourceResolver(RemoteDatasetAccessSourceResolver(client))
            .build()
        val alice = QueryCaller.of(
            Caller.of(subject = "alice", tenantId = "t1", attributes = mapOf("dept" to listOf("sales"))),
        )
        val rows = try {
            engine.datasets[datasetType]!!.list(ListQuery(MatchAllFilter), alice).toList()
        } catch (refusal: RuntimeException) {
            bindings.lastFilter.assert().isNull()
            return (refusal as QueryError).errorCode
        }
        rows.assert().hasSize(1)
        flattenAnd(bindings.lastFilter!!).mapNotNull { DatasetAccess.sourcePredicateOf(it) }.toMap()["cust"]
            .assert().isEqualTo(MatchNoneFilter)
        return null
    }

    /**
     * A dataset that joins customers in, held to their owner and space: by [rule], which the dataset carries, or by the
     * CRM's closure of the same meaning without one.
     */
    private fun ownedCustomers(rule: AccessRule?): QueryDataset = QueryDataset.of(datasetType) {
        tenant("tenant_id")
        owner("owner_id")
        space("space_id")
        identity("order_id")
        lineage(QueryDatasetLineage.NONE)
        storage(WowJson.mapper.createObjectNode().put("table", "owned_customers"))
        accessSource(
            QueryDatasetAccessSource(
                alias = "cust",
                aggregate = customerType,
                role = DatasetAccessSourceRole.INNER,
                mode = DatasetJoinAccessMode.RESTRICT,
                accessColumnPrefix = "__access_cust_",
                rawAccessColumn = "__access_cust__raw",
                ownership = Ownership.OWNER,
                accessRule = rule,
            ),
        )
        listOf("tenant_id", "owner_id", "space_id", "order_id").forEach { column ->
            field(column) { types(QueryValueType.STRING) }
        }
    }

    /** Runs [block] with a client of a CRM whose closure holds customers to their owner and space, under [tenants]. */
    private suspend fun withOwnedCrm(tenants: TenantPolicy, block: suspend (AccessResolveClient) -> Unit) {
        val manifest = crmManifest(Ownership.OWNER)
        val policy = accessPolicy<CustomerState> {
            read { caller -> ownerAndSpace(caller) }
            write { denyAll() }
        }
        val access = AccessPolicies.of(manifest, setOf("crm"), listOf(policy), { listOf(customerType) })
        // As an edge resolves them: who the credential says, in the space the request selects.
        val callers = CallerResolver { request ->
            val space = request.headers().firstHeader(WowHeaders.SPACE)
            when (request.headers().firstHeader(IDENTITY)) {
                "root" -> Caller.of("t1", Scope(spaceId = space), "root", crossScope = true)
                "alice" -> Caller.of("t1", Scope("alice", space), "alice")
                else -> null
            }
        }
        val port = InternalPort.of(
            InternalPortSettings(port = 0, bindHost = "127.0.0.1"),
            accessResolveRoutes(
                manifest = manifest,
                access = access,
                callerResolver = callers,
                targets = QueryTargets(tenants, QueryOwnership.of(manifest), access.ownerRestrictions { null }),
            ),
        )
        port.start()
        try {
            val baseUri = URI.create("http://127.0.0.1:${port.boundPort}")
            block(
                AccessResolveClient(
                    service = "analytics-service",
                    endpoints = EndpointResolver { context, target ->
                        if (context == "crm" && target == Port.INTERNAL) baseUri else null
                    },
                    identityHeaders = UserCredential.FORWARDED::headers,
                ),
            )
        } finally {
            port.stop()
        }
    }

    /**
     * What a list of [dataset] requires of its customers for [caller] reading in [target], while serving a request
     * whose [headers] are forwarded, [client] asking the CRM.
     */
    private suspend fun requiredOf(
        client: AccessResolveClient,
        dataset: QueryDataset,
        caller: Caller,
        headers: Map<String, String>,
        target: TargetScope? = null,
        tenants: TenantPolicy = TenantPolicy.CALLERS,
    ): Set<FilterExpression> {
        val bindings = CapturingBindings()
        val engine = QueryEngine.Builder(Manifest())
            .tenants(tenants)
            .datasets(QueryDatasets(listOf(dataset)), bindings)
            .datasetAccessSourceResolver(RemoteDatasetAccessSourceResolver(client))
            .build()
        val reading = engine.targets.of(QueryModelRef.Dataset(datasetType), caller, target)
        withContext(ForwardedHeaders(headers)) {
            engine.datasets[datasetType]!!.list(ListQuery(MatchAllFilter, limit = 10), reading).toList()
        }
        val restrictions = flattenAnd(bindings.lastFilter!!).mapNotNull { DatasetAccess.sourcePredicateOf(it) }.toMap()
        return flattenAnd(restrictions.getValue("cust")).toSet()
    }

    private val rootInSpace = Caller.of("t1", Scope(spaceId = "s1"), "root", crossScope = true)
    private val aliceInSpace = Caller.of("t1", Scope("alice", "s1"), "alice")

    private fun ownedBy(id: String): FilterExpression = EqualFilter(QueryField("owner"), id)

    private fun inSpace(id: String): FilterExpression = EqualFilter(QueryField("space"), id)

    @Test
    fun `a closure asked over HTTP should decide as the same rule carried along, in a target and in a space`() =
        runTest {
            val team = TargetScope.of("t2", Scope("(team)"))
            val tenants = TenantPolicy.CALLERS.withReserved(listOf(team))
            val rule = accessPolicy<CustomerState> {
                read(ownerAndSpace())
                write(denyAll())
            }.readRule!!
            withOwnedCrm(tenants) { client ->
                suspend fun decided(caller: Caller, target: TargetScope?, expected: Set<FilterExpression>) {
                    val headers = mapOf(IDENTITY to caller.subject!!, WowHeaders.SPACE to "s1")
                    listOf(rule, null).forEach { carried ->
                        requiredOf(client, ownedCustomers(carried), caller, headers, target, tenants)
                            .assert().describedAs("$target, carried: ${carried != null}").isEqualTo(expected)
                    }
                }
                decided(rootInSpace, null, setOf(inSpace("s1")))
                decided(aliceInSpace, null, setOf(ownedBy("alice"), inSpace("s1")))
                // An operator's target of another tenant and scope, of another scope alone, and of a tenant alone,
                // which keeps the space it came with.
                decided(rootInSpace, TargetScope.of("t2", Scope("bob", "s2")), setOf(ownedBy("bob"), inSpace("s2")))
                decided(rootInSpace, TargetScope.of(scope = Scope("bob")), setOf(ownedBy("bob")))
                decided(rootInSpace, TargetScope.of("t2"), setOf(inSpace("s1")))
                // A target both services reserve, which any caller names.
                decided(aliceInSpace, team, setOf(ownedBy("(team)")))
            }
        }

    @Test
    fun `credentials of another caller, or of another space, should refuse the query and leave nothing cached`() =
        runTest {
            withOwnedCrm(TenantPolicy.CALLERS) { client ->
                val dataset = ownedCustomers(rule = null)
                listOf(
                    mapOf(IDENTITY to "root", WowHeaders.SPACE to "s1"),
                    mapOf(IDENTITY to "alice", WowHeaders.SPACE to "s2"),
                    mapOf(IDENTITY to "alice"),
                ).forEach { headers ->
                    val refused = assertThrows<RuntimeException> { requiredOf(client, dataset, aliceInSpace, headers) }
                    (refused as QueryError).errorCode.assert().describedAs("$headers")
                        .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                    client.cacheSize().assert().isEqualTo(0)
                }
                requiredOf(client, dataset, aliceInSpace, mapOf(IDENTITY to "alice", WowHeaders.SPACE to "s1"))
                    .assert().isEqualTo(setOf(ownedBy("alice"), inSpace("s1")))
            }
        }

    @Test
    fun `a service with a read authorizer should export each of its aggregates as delegated, and none without one`() {
        val invoiceType = AggregateType("ordering", "invoice")
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "ordering",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "order",
                            ownership = Ownership.TENANT,
                            state = StateManifest(schema = "{}"),
                            access = listOf(
                                AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING, false),
                            ),
                        ),
                        AggregateManifest(name = "invoice", state = StateManifest(schema = "{}")),
                    ),
                ),
            ),
        )
        fun exportedUnder(authorizers: List<ReadAuthorizer>): GovernedAggregates {
            val engine = QueryEngine.Builder(manifest)
                .contexts(setOf("ordering"))
                .accessPolicies(listOf(orderDeclarativePolicy), { listOf(orderType) })
                .readAuthorizers(authorizers)
                .build()
            // What this node reads the invoices by stays the default rule.
            engine.access.governs(invoiceType).assert().isFalse()
            val beanFactory = StaticListableBeanFactory().apply { addBean("queryEngine", engine) }
            return QueryAutoConfiguration.NodeQueries()
                .wowGovernedAggregates(beanFactory.getBeanProvider(QueryEngine::class.java))
        }
        val delegated = exportedUnder(listOf(ReadAuthorizer { _, _ -> Authorization.Allowed }))
        listOf(orderType, invoiceType).forEach { type ->
            delegated.governs(type).assert().describedAs("$type").isTrue()
            delegated.policyOf(type).assert().describedAs("$type").isEqualTo(GovernedAccessPolicy(mode = "delegated"))
        }
        listOf(emptyList<ReadAuthorizer>(), listOf(ReadAuthorizer.ALLOW_ALL)).forEach { authorizers ->
            val exported = exportedUnder(authorizers)
            exported.policyOf(orderType)!!.mode.assert().isEqualTo("declarative")
            exported.governs(invoiceType).assert().isFalse()
            exported.policyOf(invoiceType).assert().isNull()
        }
    }

    @Test
    @Suppress("LongMethod")
    fun `QueryHandler describeDataset isolates HTTP ETag and If-None-Match across roles with distinct ColumnActions`() {
        val storage = InMemoryDatasetStorage().apply {
            put("orders_wide", emptyList())
        }
        val simpleDataset = QueryDataset.of(DatasetName.of("sales", "orders_wide")) {
            tenant("tenant_id")
            identity("order_id")
            lineage(QueryDatasetLineage.NONE)
            storage(InMemoryDatasetStorage.binding("orders_wide"))
            field("tenant_id") { types(QueryValueType.STRING) }
            field("order_id") { types(QueryValueType.STRING) }
            field("customer_email") { types(QueryValueType.STRING) }
            field("internal_margin") { types(QueryValueType.INTEGER) }
        }
        val resolver = DatasetPolicyResolver { caller, _, _ ->
            if (caller.hasRole("analyst") == true) {
                DatasetPolicyDecision.of(
                    columnActions = mapOf(
                        "customer_email" to ColumnAction.MASK,
                        "internal_margin" to ColumnAction.DENY,
                    ),
                )
            } else {
                DatasetPolicyDecision.ALLOW
            }
        }
        val engine = QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(simpleDataset)), storage)
            .datasetPolicyResolvers(listOf(resolver))
            .build()
        val callerResolver = CallerResolver { request ->
            val role = request.headers().firstHeader("X-Test-Role") ?: "admin"
            Caller.of(
                subject = "user-$role",
                tenantId = Caller.DEFAULT_TENANT,
                roles = setOf(role),
                tenantLevel = true,
            )
        }
        val gateway = mockk<CommandGateway>(relaxed = true).apply {
            every { tenants } returns TenantPolicy.CALLERS
        }
        val routes = wowRoutes(
            manifest = Manifest(),
            gateway = gateway,
            callerResolver = callerResolver,
            queries = HttpQueries.of(engine, displayShared = false),
        )
        val web = WebTestClient.bindToRouterFunction(routes).build()

        // Admin gets full descriptor + ETag A.
        val adminRes = web.get().uri("/wow/dataset/sales/orders_wide/query")
            .header("X-Test-Role", "admin")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .returnResult()
        val adminTag = adminRes.responseHeaders.eTag!!
        adminRes.responseBody!!.assert().contains("internal_margin")

        // Admin replaying its own ETag gets 304 Not Modified.
        web.get().uri("/wow/dataset/sales/orders_wide/query")
            .header("X-Test-Role", "admin")
            .header(HttpHeaders.IF_NONE_MATCH, adminTag)
            .exchange()
            .expectStatus().isEqualTo(HttpStatus.NOT_MODIFIED)

        // Analyst replaying Admin's ETag MUST NOT get 304 — gets 200 OK with distinct ETag B and denied column removed!
        val analystRes = web.get().uri("/wow/dataset/sales/orders_wide/query")
            .header("X-Test-Role", "analyst")
            .header(HttpHeaders.IF_NONE_MATCH, adminTag)
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .returnResult()
        val analystTag = analystRes.responseHeaders.eTag!!
        analystTag.assert().isNotEqualTo(adminTag)
        analystRes.responseBody!!.assert().doesNotContain("internal_margin")
    }

    @Test
    fun `wowGovernedAggregates exports declarative policy IR and CoSecAutoConfiguration wires identity forwarding`() {
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "ordering",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "order",
                            ownership = Ownership.TENANT,
                            state = StateManifest(schema = "{}"),
                            access = listOf(
                                AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING, false)
                            ),
                        ),
                    ),
                ),
            ),
        )
        val engine = QueryEngine.Builder(manifest)
            .contexts(setOf("ordering"))
            .accessPolicies(listOf(orderDeclarativePolicy), { listOf(orderType) })
            .build()
        val beanFactory = StaticListableBeanFactory().apply { addBean("queryEngine", engine) }
        val governed = QueryAutoConfiguration.NodeQueries()
            .wowGovernedAggregates(beanFactory.getBeanProvider(QueryEngine::class.java))
        governed.governs(orderType).assert().isTrue()
        val exported = governed.policyOf(orderType)!!
        exported.mode.assert().isEqualTo("declarative")
        exported.digest.assert().isNotEmpty()
        exported.ruleJson.assert().contains("department")

        // Verify CoSecAutoConfiguration registers AccessResolveCallerResolver & CoSec-Identity forwarding WebFilter
        // that merges with Wow's ForwardedHeadersFilter without clobbering Authorization.
        ReactiveWebApplicationContextRunner().withPropertyValues("cosec.pipeline.mode=gateway")
            .withConfiguration(AutoConfigurations.of(CoSecAutoConfiguration::class.java))
            .run { ctx ->
                ctx.getBeansOfType(AccessResolveCallerResolver::class.java).size.assert().isEqualTo(1)
                val cosecFilter = ctx.getBean(
                    "wowCoSecIdentityForwardedFilter",
                    org.springframework.web.server.WebFilter::class.java
                )
                val defaultFilter = NodePeers().wowForwardedHeadersFilter(WowProperties())
                var captured: Map<String, String>? = null
                val routes = coRouter {
                    GET("/probe") {
                        captured = currentCoroutineContext()[ForwardedHeaders]?.headers
                        ServerResponse.ok().bodyValueAndAwait("ok")
                    }
                }
                WebTestClient.bindToRouterFunction(routes)
                    .webFilter<WebTestClient.RouterFunctionSpec>(defaultFilter, cosecFilter)
                    .build()
                    .get().uri("/probe")
                    .header("Authorization", "Bearer tok")
                    .header(CoSecIdentity.HEADER, "encoded-id")
                    .exchange()
                    .expectStatus().isOk
                captured.assert().isEqualTo(
                    mapOf("Authorization" to "Bearer tok", CoSecIdentity.HEADER to "encoded-id"),
                )
            }
    }

    private fun flattenAnd(filter: FilterExpression): List<FilterExpression> = when (filter) {
        is AndFilter -> filter.operands.flatMap(::flattenAnd)
        else -> listOf(filter)
    }

    private companion object {
        /** The header the CRM of these tests takes a caller's credential from. */
        const val IDENTITY = "X-Identity"
    }
}
