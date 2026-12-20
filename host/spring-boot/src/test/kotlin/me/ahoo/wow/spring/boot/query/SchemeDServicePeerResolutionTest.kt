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
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.client.AccessResolveClient
import me.ahoo.wow.client.ForwardedHeaders
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.cosec.CoSecCallerOptions
import me.ahoo.wow.cosec.CoSecIdentity
import me.ahoo.wow.cosec.CoSecIdentityCallerResolver
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.internal.InternalPort
import me.ahoo.wow.http.internal.InternalPortSettings
import me.ahoo.wow.http.internal.accessResolveRoutes
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.admission.AdmittedQuery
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
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spi.peer.PeerDiscoveryConfig
import me.ahoo.wow.spi.peer.PeerTargets
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.http.NodeInternalPort
import me.ahoo.wow.spring.boot.http.PeerDiscoveries
import me.ahoo.wow.spring.boot.http.PeerEndpoints
import me.ahoo.wow.spring.boot.http.PeerTargetProperties
import me.ahoo.wow.spring.boot.transport.ProviderSettingsSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end verification of zero-config Layer 2 service peer resolution via [PeerEndpoints] (`DnsPeerDiscovery` /
 * `wow.peer.services`) and explicit `wow.peers.<context>.url` override precedence.
 */
@OptIn(ExperimentalWowApi::class)
class SchemeDServicePeerResolutionTest {
    private data class CustomerState(val id: String)

    private val customerType = AggregateType("crm", "customer")
    private val datasetType = AggregateType("analytics", "customer_summary")
    private val regionAttr: AccessAttribute.Single<CustomerState, String> =
        AccessAttribute.single("region", String::class.java)

    private fun crmManifest(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "crm",
                aggregates = listOf(
                    AggregateManifest(
                        name = "customer",
                        ownership = Ownership.TENANT,
                        state = StateManifest(schema = "{}"),
                        access = listOf(AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING, false)),
                    ),
                ),
            ),
        ),
    )

    private fun cosecIdentityHeader(subject: String, region: String): String {
        val payload = linkedMapOf<String, Any>(
            "v" to 1,
            "sub" to subject,
            "tenant" to "t1",
            "roles" to listOf("analyst"),
            "attributes" to mapOf("region" to listOf(region)),
            "auth" to mapOf("exp" to Instant.now().epochSecond + 300),
        )
        val json = WowJson.mapper.writeValueAsString(payload)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(StandardCharsets.UTF_8))
    }

    private fun startCrmInternalPort(hits: AtomicInteger): InternalPort {
        val policy = accessPolicy<CustomerState> {
            read { caller ->
                hits.incrementAndGet()
                val region = caller.attributes["region"]?.firstOrNull()
                if (region != null) {
                    AccessPredicate.Comparison(regionAttr, AccessOperator.EQUAL, listOf(region))
                } else {
                    AccessPredicate.Denied
                }
            }
            write(denyAll())
        }
        val access = AccessPolicies.of(
            manifest = crmManifest(),
            contexts = setOf("crm"),
            policies = listOf(policy),
            aggregatesOf = { listOf(customerType) },
        )
        val cosecResolver = CoSecIdentityCallerResolver(CoSecCallerOptions(defaultTenant = "t1"))
        return InternalPort.of(
            InternalPortSettings(port = 0, bindHost = "127.0.0.1"),
            accessResolveRoutes(
                manifest = crmManifest(),
                access = access,
                callerResolver = NodeInternalPort.accessResolveCallerResolver(listOf(cosecResolver), null),
                options = WowHttpOptions(),
            ),
        ).also { it.start() }
    }

    private class CapturingBindings : QueryBindings<QueryDataset> {
        var lastFilter: FilterExpression? = null
        private val delegate = InMemoryDatasetStorage()

        override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend> {
            val row = WowJson.mapper.createObjectNode().apply {
                put("tenant_id", "t1")
                put("customer_id", "c1")
            }
            val inMemory = delegate.binding(key)!!
            val backend = object : QueryBackend {
                override val aggregateType: AggregateType = key.name
                override val cursorPositions: CursorPositionCodec = inMemory.backend.cursorPositions
                override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> {
                    lastFilter = query.query.filter
                    return flowOf(row.deepCopy())
                }

                override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
                    BackendPage(listOf(row.deepCopy()))

                override suspend fun count(query: AdmittedQuery<CountQuery>): Long = 1L
                override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> =
                    emptyFlow()
            }
            return QueryBackendBinding.of(backend, readingGovernedSources(inMemory.storage))
        }
    }

    @Test
    fun `resolves delegated Layer 2 policy via PeerEndpoints discovery without manual wow peers context url`() =
        runTest {
            val hits = AtomicInteger(0)
            val crmPort = startCrmInternalPort(hits)
            try {
                val baseUri = URI.create("http://127.0.0.1:${crmPort.boundPort}")
                val discovery = object : PeerDiscovery {
                    override val type: String = "fake-dns"
                    override fun open(config: PeerDiscoveryConfig): PeerTargets = object : PeerTargets {
                        override suspend fun targetsOf(service: String, context: String): List<URI> =
                            if (service == "crm-service") listOf(baseUri) else emptyList()
                    }
                }
                val properties = WowProperties().apply {
                    peer.discovery = "fake-dns"
                }
                val endpoints = PeerEndpoints.of(
                    properties = properties,
                    discoveries = PeerDiscoveries.load(javaClass.classLoader, listOf(discovery)),
                    settings = ProviderSettingsSource(MockEnvironment()),
                    localContexts = emptySet(),
                    serviceOf = { null },
                )
                val dataset = customerDataset(service = "crm-service")
                val resolveClient = AccessResolveClient(
                    service = "analytics-catalog-service",
                    endpoints = endpoints,
                    identityHeaders = UserCredential.FORWARDED::headers,
                )
                val bindings = CapturingBindings()
                val engine = QueryEngine.Builder(Manifest())
                    .datasets(QueryDatasets(listOf(dataset)), bindings)
                    .datasetAccessSourceResolver(RemoteDatasetAccessSourceResolver(resolveClient))
                    .build()
                val alice = QueryCaller.of(
                    Caller.of(
                        subject = "alice",
                        tenantId = "t1",
                        roles = setOf("analyst"),
                        attributes = mapOf("region" to listOf("east")),
                    ),
                )
                val headers = ForwardedHeaders(mapOf(CoSecIdentity.HEADER to cosecIdentityHeader("alice", "east")))
                val rows = withContext(headers) {
                    engine.datasets[datasetType]!!.list(ListQuery(MatchAllFilter), alice).toList()
                }
                rows.size.assert().isEqualTo(1)
                hits.get().assert().isEqualTo(1)
                val predicates = flattenAnd(bindings.lastFilter!!)
                    .mapNotNull { DatasetAccess.sourcePredicateOf(it) }
                    .toMap()
                predicates["c"].assert().isEqualTo(EqualFilter(QueryField("region"), "east"))
            } finally {
                crmPort.stop()
            }
        }

    @Test
    fun `explicit wow peers context url overrides source service`() = runTest {
        val discoveryHits = AtomicInteger(0)
        val overrideHits = AtomicInteger(0)
        val discoveryPort = startCrmInternalPort(discoveryHits)
        val overridePort = startCrmInternalPort(overrideHits)
        try {
            val discoveryUri = URI.create("http://127.0.0.1:${discoveryPort.boundPort}")
            val overrideUri = URI.create("http://127.0.0.1:${overridePort.boundPort}")
            val discovery = fakeDiscovery("crm-service", discoveryUri)
            val overrideProps = WowProperties().apply {
                peer.discovery = "fake-dns"
                peers["crm"] = PeerTargetProperties().apply { url = overrideUri }
            }
            val endpoints = PeerEndpoints.of(
                properties = overrideProps,
                discoveries = PeerDiscoveries.load(javaClass.classLoader, listOf(discovery)),
                settings = ProviderSettingsSource(MockEnvironment()),
                localContexts = emptySet(),
                serviceOf = { null },
            )
            val engine = engineWith(endpoints, service = "crm-service")
            val headers = ForwardedHeaders(mapOf(CoSecIdentity.HEADER to cosecIdentityHeader("alice", "west")))
            withContext(headers) {
                engine.datasets[datasetType]!!.list(ListQuery(MatchAllFilter), aliceCaller("west")).toList()
            }.size.assert().isEqualTo(1)
            overrideHits.get().assert().isEqualTo(1)
            discoveryHits.get().assert().isEqualTo(0)
        } finally {
            discoveryPort.stop()
            overridePort.stop()
        }
    }

    @Test
    fun `static wow peer services resolves source service while unresolved or unsafe service fails closed`() =
        runTest {
            val hits = AtomicInteger(0)
            val crmPort = startCrmInternalPort(hits)
            try {
                val crmUri = URI.create("http://127.0.0.1:${crmPort.boundPort}")
                val staticProps = WowProperties().apply {
                    peer.discovery = "static"
                    peer.services["crm-service"] = crmUri
                }
                val staticEndpoints = PeerEndpoints.of(
                    properties = staticProps,
                    discoveries = PeerDiscoveries.load(javaClass.classLoader),
                    settings = ProviderSettingsSource(MockEnvironment()),
                    localContexts = emptySet(),
                    serviceOf = { null },
                )
                val headers = ForwardedHeaders(mapOf(CoSecIdentity.HEADER to cosecIdentityHeader("alice", "west")))
                val alice = aliceCaller("west")
                withContext(headers) {
                    engineWith(staticEndpoints, service = "crm-service")
                        .datasets[datasetType]!!.list(ListQuery(MatchAllFilter), alice).toList()
                }.size.assert().isEqualTo(1)
                hits.get().assert().isEqualTo(1)

                val emptyEndpoints = PeerEndpoints.of(
                    properties = WowProperties().apply { peer.discovery = "static" },
                    discoveries = PeerDiscoveries.load(javaClass.classLoader),
                    settings = ProviderSettingsSource(MockEnvironment()),
                    localContexts = emptySet(),
                    serviceOf = { null },
                )
                listOf("unknown-service", "bad.evil.svc", null).forEach { badService ->
                    val error = assertThrows<RuntimeException> {
                        withContext(headers) {
                            engineWith(emptyEndpoints, service = badService)
                                .datasets[datasetType]!!.list(ListQuery(MatchAllFilter), alice).toList()
                        }
                    }
                    (error as QueryError).errorCode.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                }
            } finally {
                crmPort.stop()
            }
        }

    private fun fakeDiscovery(targetService: String, uri: URI): PeerDiscovery = object : PeerDiscovery {
        override val type: String = "fake-dns"
        override fun open(config: PeerDiscoveryConfig): PeerTargets = object : PeerTargets {
            override suspend fun targetsOf(service: String, context: String): List<URI> =
                if (service == targetService) listOf(uri) else emptyList()
        }
    }

    private fun aliceCaller(region: String): QueryCaller = QueryCaller.of(
        Caller.of(
            subject = "alice",
            tenantId = "t1",
            roles = setOf("analyst"),
            attributes = mapOf("region" to listOf(region)),
        ),
    )

    private fun engineWith(endpoints: PeerEndpoints, service: String?): QueryEngine =
        QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(customerDataset(service))), CapturingBindings())
            .datasetAccessSourceResolver(
                RemoteDatasetAccessSourceResolver(
                    AccessResolveClient(
                        service = "analytics-catalog-service",
                        endpoints = endpoints,
                        identityHeaders = UserCredential.FORWARDED::headers,
                    ),
                ),
            )
            .build()

    private fun customerDataset(service: String?): QueryDataset = QueryDataset.of(datasetType) {
        tenant("tenant_id")
        identity("customer_id")
        lineage(QueryDatasetLineage.NONE)
        storage(WowJson.mapper.createObjectNode().put("table", "customer_summary"))
        accessSource(
            QueryDatasetAccessSource(
                alias = "c",
                aggregate = customerType,
                role = DatasetAccessSourceRole.PRIMARY,
                mode = DatasetJoinAccessMode.RESTRICT,
                accessColumnPrefix = "__access_c_",
                rawAccessColumn = "__access_c__raw",
                ownership = Ownership.TENANT,
                service = service,
            ),
        )
        field("tenant_id") { types(QueryValueType.STRING) }
        field("customer_id") { types(QueryValueType.STRING) }
    }

    private fun flattenAnd(filter: FilterExpression): List<FilterExpression> = when (filter) {
        is AndFilter -> filter.operands.flatMap(::flattenAnd)
        else -> listOf(filter)
    }
}
