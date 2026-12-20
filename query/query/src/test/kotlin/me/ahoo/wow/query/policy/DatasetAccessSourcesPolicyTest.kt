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

package me.ahoo.wow.query.policy

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.filter.QueryContext
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.resolve.QueryResolver
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant

@OptIn(InternalWowApi::class, WowSpi::class)
class DatasetAccessSourcesPolicyTest {
    private data class OrderState(val id: String)
    private data class CustomerState(val id: String)

    private val orderType = AggregateType("shop", "order")
    private val customerType = AggregateType("crm", "customer")
    private val countryType = AggregateType("ref", "country")
    private val datasetType = AggregateType("shop", "order_customer")
    private val regionAttr: AccessAttribute.Single<OrderState, String> =
        AccessAttribute.single("region", String::class.java)

    private val orderRule: AccessRule = accessPolicy<OrderState> {
        read(regionAttr eq callerClaim("dept"))
        write(denyAll())
    }.readRule!!

    private val customerRule: AccessRule = accessPolicy<CustomerState> {
        read(AccessAttribute.OWNER eq callerSubject())
        write(denyAll())
    }.readRule!!

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "shop",
                aggregates = listOf(
                    AggregateManifest(
                        name = "order",
                        state = StateManifest(Manifest.schemaRef("Order")),
                        ownership = Ownership.OWNER,
                        access = listOf(AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING)),
                    ),
                ),
            ),
            ContextManifest(
                name = "crm",
                aggregates = listOf(
                    AggregateManifest(
                        name = "customer",
                        state = StateManifest(Manifest.schemaRef("Customer")),
                        ownership = Ownership.OWNER,
                    ),
                ),
            ),
        ),
    )

    private val primarySource = QueryDatasetAccessSource.of(
        alias = "o",
        aggregate = orderType,
        role = DatasetAccessSourceRole.PRIMARY,
        mode = DatasetJoinAccessMode.RESTRICT,
        accessColumnPrefix = "__access_o_",
        rawAccessColumn = "__access_o__raw",
        dependentColumns = setOf("order_id", "amount"),
        accessRule = orderRule,
        ownership = Ownership.OWNER,
    )

    private val leftMaskSource = QueryDatasetAccessSource.of(
        alias = "c",
        aggregate = customerType,
        role = DatasetAccessSourceRole.LEFT,
        mode = DatasetJoinAccessMode.MASK_COLUMNS,
        accessColumnPrefix = "__access_c_",
        rawAccessColumn = "__access_c__raw",
        dependentColumns = setOf("customer_name"),
        accessRule = customerRule,
        ownership = Ownership.OWNER,
    )

    private val refOnlySource = QueryDatasetAccessSource.of(
        alias = "r",
        aggregate = countryType,
        role = DatasetAccessSourceRole.LEFT,
        mode = DatasetJoinAccessMode.REFERENCE_ONLY,
    )

    private fun datasetOf(sources: List<QueryDatasetAccessSource>): QueryDataset = QueryDataset.of(datasetType) {
        tenant("tenant_id")
        owner("owner_id")
        identity("order_id")
        storage(InMemoryDatasetStorage.binding(datasetType.name))
        field("tenant_id") { types(QueryValueType.STRING) }
        field("owner_id") { types(QueryValueType.STRING) }
        field("order_id") { types(QueryValueType.STRING) }
        field("amount") { types(QueryValueType.DECIMAL) }
        field("customer_name") {
            types(QueryValueType.STRING)
            nullable(true)
        }
        sources.forEach(::accessSource)
    }

    private suspend fun schemaOf(
        dataset: QueryDataset,
        datasetAccessSupport: SupportMode? = SupportMode.NATIVE,
    ): QueryModelSchema {
        val storage = InMemoryDatasetStorage()
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val compiled = catalog.schema(dataset.name, QueryModel.DATASET)
        // null: the schema as the in-memory storage compiles it.
        if (datasetAccessSupport == null || compiled.storage.datasetAccess == datasetAccessSupport) return compiled
        return QueryModelSchema(
            model = compiled.model,
            capabilities = compiled.capabilities,
            definition = compiled.definition,
            bindings = compiled.bindings,
            fullProjectionAvailable = compiled.fullProjectionAvailable,
            approximateMetrics = compiled.approximateMetrics,
            storage = StorageSupport.of(
                aggregation = compiled.storage.aggregation,
                datasetAccess = datasetAccessSupport,
            ),
            provisional = compiled.provisional,
            profile = compiled.profile,
        )
    }

    @Test
    fun `the in-memory storage reads no governed source, so its policy fails closed instead of every query failing`() =
        runTest {
            val queryCaller = callerOf()
            val policy = AccessQueryPolicy(AccessPolicies.NONE)
            // The in-memory evaluation reads no per-alias restriction or masked column (#9819).
            val governed = datasetOf(listOf(primarySource.copyRule(AccessRule.Allow), leftMaskSource.copyRule(null)))
            val compiled = schemaOf(governed, datasetAccessSupport = null)
            compiled.storage.datasetAccess.assert().isEqualTo(SupportMode.NONE)
            policy.evaluate(queryCaller, contextOf(compiled)).assert().isEqualTo(MatchNoneFilter)
            // A dataset whose sources are references only keeps the storage's dataset access.
            schemaOf(datasetOf(listOf(refOnlySource)), datasetAccessSupport = null).storage.datasetAccess
                .assert().isEqualTo(SupportMode.NATIVE)
        }

    private fun contextOf(schema: QueryModelSchema): QueryContext<ListQuery> =
        QueryContext(ListQuery(MatchAllFilter), datasetType, schema, QueryType.LIST, QueryEntry.HTTP)

    private fun callerOf(subject: String = "u-1", dept: String = "east"): QueryCaller = QueryCaller.of(
        Caller.of(subject = subject, tenantId = "t-1", attributes = mapOf("dept" to listOf(dept))),
    )

    @Test
    fun `QueryDatasetAccessSource should enforce invariants and value semantics`() {
        val copy = QueryDatasetAccessSource.of(
            alias = "o",
            aggregate = orderType,
            role = DatasetAccessSourceRole.PRIMARY,
            mode = DatasetJoinAccessMode.RESTRICT,
            accessColumnPrefix = "__access_o_",
            rawAccessColumn = "__access_o__raw",
            dependentColumns = setOf("order_id", "amount"),
            accessRule = orderRule,
            ownership = Ownership.OWNER,
        )
        primarySource.assert().isEqualTo(copy)
        primarySource.hashCode().assert().isEqualTo(copy.hashCode())
        primarySource.toString().assert().contains("alias=o")

        assertThrows<IllegalArgumentException> {
            QueryDatasetAccessSource.of(
                " ",
                orderType,
                accessColumnPrefix = "__access_o_",
                rawAccessColumn = "__access_o__raw",
            )
        }
        assertThrows<IllegalArgumentException> {
            QueryDatasetAccessSource.of(
                "c",
                customerType,
                DatasetAccessSourceRole.INNER,
                DatasetJoinAccessMode.MASK_COLUMNS,
                accessColumnPrefix = "__access_c_",
                rawAccessColumn = "__access_c__raw",
            )
        }
        assertThrows<IllegalArgumentException> {
            QueryDatasetAccessSource.of(
                "o",
                orderType,
                DatasetAccessSourceRole.PRIMARY,
                DatasetJoinAccessMode.MASK_COLUMNS,
                accessColumnPrefix = "__access_o_",
                rawAccessColumn = "__access_o__raw",
            )
        }
        assertThrows<IllegalArgumentException> {
            QueryDatasetAccessSource.of("o", orderType, accessColumnPrefix = null, rawAccessColumn = null)
        }
        refOnlySource.accessColumnPrefix.assert().isNull()
        refOnlySource.rawAccessColumn.assert().isNull()
    }

    @Test
    fun `QueryDataset should reject reserved hidden access field prefixes and mark accessSources governed`() {
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(datasetType) {
                tenant("tenant_id")
                field("__access_o_region") { types(QueryValueType.STRING) }
            }
        }
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(datasetType) {
                tenant("tenant_id")
                field("@access.o") { types(QueryValueType.STRING) }
            }
        }
        val ds = datasetOf(listOf(primarySource, leftMaskSource))
        DatasetVisibility.DEFAULT.visible(ds, callerOf()).assert().isTrue()
        DatasetAccess.aliasOf(DatasetAccess.fieldForAlias("o")).assert().isEqualTo("o")
        DatasetAccess.aliasOf(QueryField("order_id")).assert().isNull()
        DatasetAccess.sourcePredicateOf(DatasetAccess.sourceRestriction("o", MatchNoneFilter))
            .assert().isEqualTo("o" to MatchNoneFilter)
        DatasetAccess.sourcePredicateOf(MatchAllFilter).assert().isNull()
    }

    @Test
    fun `AccessPolicies governedAggregates should export declarative IR and delegated mode`() {
        val declarative = accessPolicy<OrderState> {
            read(regionAttr eq callerClaim("dept"))
            write(denyAll())
        }
        val delegated = accessPolicy<CustomerState> {
            read { _ -> AccessPredicate.Allowed }
            write(denyAll())
        }
        val policies = AccessPolicies.of(
            manifest = manifest,
            contexts = setOf("shop", "crm"),
            policies = listOf(declarative, delegated),
            aggregatesOf = { type ->
                when (type) {
                    OrderState::class.java -> listOf(orderType)
                    CustomerState::class.java -> listOf(customerType)
                    else -> emptyList()
                }
            },
        )
        val governed = policies.governedAggregates()
        governed.governs(orderType).assert().isTrue()
        governed.governs(customerType).assert().isTrue()
        governed.governs(countryType).assert().isFalse()

        val orderMeta = governed.policyOf(orderType)!!
        orderMeta.mode.assert().isEqualTo("declarative")
        orderMeta.digest.isNotBlank().assert().isTrue()
        orderMeta.ruleJson.isNotBlank().assert().isTrue()

        val customerMeta = governed.policyOf(customerType)!!
        customerMeta.mode.assert().isEqualTo("delegated")
        customerMeta.digest.assert().isEqualTo("")
        customerMeta.ruleJson.assert().isEqualTo("")
        governed.policyOf(countryType).assert().isNull()
    }

    @Test
    fun `AccessQueryPolicy should evaluate local policy, declarative IR, custom resolver, and skip REFERENCE_ONLY`() =
        runTest {
            val localOrderPolicy = accessPolicy<OrderState> {
                read(regionAttr eq callerClaim("dept"))
                write(denyAll())
            }
            val policies = AccessPolicies.of(
                manifest = manifest,
                contexts = setOf("shop"),
                policies = listOf(localOrderPolicy),
                aggregatesOf = { listOf(orderType) },
            )
            val delegatedSource = QueryDatasetAccessSource.of(
                alias = "d",
                aggregate = AggregateType("fin", "invoice"),
                role = DatasetAccessSourceRole.INNER,
                mode = DatasetJoinAccessMode.RESTRICT,
                accessColumnPrefix = "__access_d_",
                rawAccessColumn = "__access_d__raw",
            )
            val ds = datasetOf(listOf(primarySource, leftMaskSource, refOnlySource, delegatedSource))
            val schema = schemaOf(ds)
            val queryCaller = callerOf()
            val context = contextOf(schema)

            val policy = AccessQueryPolicy(
                access = policies,
                sourceResolver = DatasetAccessSourceResolver { _, source, _ ->
                    source.alias.assert().isEqualTo("d")
                    SourceAccessDecision(authorized = true, predicate = AccessPredicate.Allowed)
                },
            )
            val filter = policy.evaluate(queryCaller, context)
            val restrictions = (filter as AndFilter).operands.mapNotNull(DatasetAccess::sourcePredicateOf).toMap()
            restrictions.keys.assert().containsExactlyInAnyOrder("o", "c", "d")
            restrictions["o"].assert().isEqualTo(EqualFilter(DatasetAccess.fieldOf(regionAttr), "east"))
            restrictions["c"].assert().isEqualTo(EqualFilter(DatasetAccess.fieldOf(AccessAttribute.OWNER), "u-1"))
            restrictions["d"].assert().isEqualTo(MatchAllFilter)

            val scopeFilter = ScopeQueryPolicy(
                ownerships = QueryOwnership.OWNERS,
                restrictions = OwnerRestrictions.BY_OWNERSHIP,
                access = policies,
            ).evaluate(queryCaller, context)
            scopeFilter.assert().isEqualTo(TenantIdFilter("t-1"))

            val resolver = QueryResolver(schema, Instant.now(), listOf(scopeFilter, filter))
            resolver.list(ListQuery(MatchAllFilter))
            resolver.trustedFilter.assert().isNotNull()
        }

    @Test
    fun `AccessQueryPolicy should fail closed, throw 403 on PRIMARY or RESTRICT denial, and mask LEFT MASK_COLUMNS`() =
        runTest {
            val queryCaller = callerOf()
            val policy = AccessQueryPolicy(AccessPolicies.NONE)

            val dsLeftMask = datasetOf(listOf(primarySource.copyRule(AccessRule.Allow), leftMaskSource.copyRule(null)))
            val leftMaskResult = policy.evaluate(queryCaller, contextOf(schemaOf(dsLeftMask)))
            val restrictions = (leftMaskResult as AndFilter).operands
                .mapNotNull(DatasetAccess::sourcePredicateOf).toMap()
            restrictions["o"].assert().isEqualTo(MatchAllFilter)
            restrictions["c"].assert().isEqualTo(MatchNoneFilter)

            val dsPrimaryDenied = datasetOf(listOf(primarySource.copyRule(null)))
            assertThrows<ReadDeniedException> {
                policy.evaluate(queryCaller, contextOf(schemaOf(dsPrimaryDenied)))
            }

            val dsLeftRestrict = datasetOf(
                listOf(
                    primarySource.copyRule(AccessRule.Allow),
                    QueryDatasetAccessSource.of(
                        alias = "c",
                        aggregate = customerType,
                        role = DatasetAccessSourceRole.LEFT,
                        mode = DatasetJoinAccessMode.RESTRICT,
                        allowUnmatched = true,
                        accessColumnPrefix = "__access_c_",
                        rawAccessColumn = "__access_c__raw",
                    ),
                ),
            )
            assertThrows<ReadDeniedException> {
                policy.evaluate(queryCaller, contextOf(schemaOf(dsLeftRestrict)))
            }

            policy.evaluate(queryCaller, contextOf(schemaOf(dsLeftMask, datasetAccessSupport = SupportMode.NONE)))
                .assert().isEqualTo(MatchNoneFilter)

            policy.evaluate(queryCaller, contextOf(schemaOf(datasetOf(listOf(refOnlySource)))))
                .assert().isEqualTo(MatchAllFilter)

            // Single active source returns a single ElementMatchFilter directly (not wrapped in AndFilter).
            val single = policy.evaluate(queryCaller, contextOf(schemaOf(datasetOf(listOf(primarySource)))))
            DatasetAccess.sourcePredicateOf(single).assert()
                .isEqualTo("o" to EqualFilter(DatasetAccess.fieldOf(regionAttr), "east"))
        }

    private fun QueryDatasetAccessSource.copyRule(rule: AccessRule?): QueryDatasetAccessSource =
        QueryDatasetAccessSource.of(
            alias = alias,
            aggregate = aggregate,
            role = role,
            mode = mode,
            allowUnmatched = allowUnmatched,
            accessColumnPrefix = accessColumnPrefix,
            rawAccessColumn = rawAccessColumn,
            dependentColumns = dependentColumns,
            accessRule = rule,
            ownership = ownership,
        )
}
