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
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryTargetException
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.filter.QueryContext
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.resolve.QueryResolver
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.tenant.TenantPolicy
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
    private val datasetType = DatasetName.of("shop", "order_customer")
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

    private fun datasetOf(
        sources: List<QueryDatasetAccessSource>,
        bound: String? = null,
    ): QueryDataset = QueryDataset.of(datasetType) {
        bound?.let { access(it, "order_id") }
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
        datasetSourcesSupport: SupportMode? = datasetAccessSupport,
    ): QueryModelSchema {
        val storage = InMemoryDatasetStorage()
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val compiled = catalog.schema(QueryModelRef.Dataset(dataset.name))
        // null: the schema as the in-memory storage compiles it.
        if (datasetAccessSupport == null || datasetSourcesSupport == null) return compiled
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
                datasetSources = datasetSourcesSupport,
            ),
            provisional = compiled.provisional,
            profile = compiled.profile,
        )
    }

    @Test
    fun `the in-memory storage reads governed sources, so its policy restricts each source`() = runTest {
        val queryCaller = callerOf()
        val policy = AccessQueryPolicy(AccessPolicies.NONE)
        // The in-memory evaluation reads each source's restriction and masks its columns (#9819).
        val governed = datasetOf(listOf(primarySource.copyRule(AccessRule.Allow), leftMaskSource.copyRule(null)))
        val compiled = schemaOf(governed, datasetAccessSupport = null)
        compiled.storage.datasetSources.assert().isEqualTo(SupportMode.NATIVE)
        val restrictions = (policy.evaluate(queryCaller, contextOf(compiled)) as AndFilter).operands
            .mapNotNull(DatasetAccess::sourcePredicateOf).toMap()
        restrictions.assert().isEqualTo(mapOf("o" to MatchAllFilter, "c" to MatchNoneFilter))
        schemaOf(datasetOf(listOf(refOnlySource)), datasetAccessSupport = null).storage.datasetAccess
            .assert().isEqualTo(SupportMode.NATIVE)
    }

    private fun policiesOf(vararg policies: AccessPolicy<*>) = AccessPolicies.of(
        manifest = manifest,
        contexts = setOf("shop"),
        policies = policies.toList(),
        aggregatesOf = { listOf(orderType) },
    )

    /** The policy of the aggregate the rows are bound to: the caller's own department's orders. */
    private val ownDepartment = policiesOf(
        accessPolicy<OrderState> {
            read(regionAttr eq callerClaim("dept"))
            write(denyAll())
        },
    )

    private val boundRestriction = DatasetAccess.restriction(EqualFilter(DatasetAccess.fieldOf(regionAttr), "east"))

    @Test
    fun `a dataset bound to an aggregate with governed sources is read under both restrictions`() = runTest {
        val policy = AccessQueryPolicy(ownDepartment)
        val customerSource = primaryOf(customerType, customerRule)
        val customers = DatasetAccess.sourceRestriction(
            "p",
            EqualFilter(DatasetAccess.fieldOf(AccessAttribute.OWNER), "u-1")
        )

        // Every source a reference only: the aggregate's policy is still read.
        val references = schemaOf(datasetOf(listOf(refOnlySource), bound = "shop.order"))
        policy.evaluate(callerOf(), contextOf(references)).assert().isEqualTo(boundRestriction)
        // A governed source: both.
        val governed = schemaOf(datasetOf(listOf(customerSource), bound = "shop.order"))
        policy.evaluate(callerOf(), contextOf(governed)).assert()
            .isEqualTo(AndFilter(listOf(customers, boundRestriction)))
        // Without a policy of the aggregate, or with one that grants every aggregate, the sources' alone.
        AccessQueryPolicy(AccessPolicies.NONE).evaluate(callerOf(), contextOf(governed)).assert().isEqualTo(customers)
        val open = policiesOf(
            accessPolicy<OrderState> {
                read(allowAll())
                write(denyAll())
            },
        )
        AccessQueryPolicy(open).evaluate(callerOf(), contextOf(governed)).assert().isEqualTo(customers)
        // A source whose decision refuses the caller refuses it still.
        val refused = schemaOf(datasetOf(listOf(primaryOf(customerType, null)), bound = "shop.order"))
        assertThrows<ReadDeniedException> { policy.evaluate(callerOf(), contextOf(refused)) }
    }

    @Test
    fun `a storage that reads one of the two restrictions alone reads no row under both`() = runTest {
        val policy = AccessQueryPolicy(ownDepartment)
        val dataset = datasetOf(listOf(primaryOf(customerType, customerRule)), bound = "shop.order")
        listOf(
            SupportMode.NATIVE to SupportMode.NONE,
            SupportMode.NONE to SupportMode.NATIVE
        ).forEach { (access, sources) ->
            policy.evaluate(callerOf(), contextOf(schemaOf(dataset, access, sources))).assert()
                .describedAs("access=$access, sources=$sources").isEqualTo(MatchNoneFilter)
        }
        // A storage that reads the sources alone still serves a dataset whose aggregate no policy restricts.
        AccessQueryPolicy(AccessPolicies.NONE)
            .evaluate(callerOf(), contextOf(schemaOf(dataset, SupportMode.NONE, SupportMode.NATIVE))).assert()
            .isNotEqualTo(MatchNoneFilter)
        // And one whose sources are references only reads no governed source.
        val references = datasetOf(listOf(refOnlySource), bound = "shop.order")
        policy.evaluate(callerOf(), contextOf(schemaOf(references, SupportMode.NATIVE, SupportMode.NONE))).assert()
            .isEqualTo(boundRestriction)
        policy.evaluate(callerOf(), contextOf(schemaOf(references, SupportMode.NONE, SupportMode.NATIVE))).assert()
            .isEqualTo(MatchNoneFilter)
    }

    /** The default rule of the aggregate the rows are bound to, its owner, is another source's policy's only for its own rows. */
    @Test
    fun `a governed primary source decides the owner of its own aggregate alone`() = runTest {
        val scope = ScopeQueryPolicy(
            ownerships = QueryOwnership.OWNERS,
            restrictions = OwnerRestrictions.BY_OWNERSHIP,
            access = AccessPolicies.NONE,
        )
        val owner = QueryCaller.of(Caller.of(subject = "u-1", tenantId = "t-1", scope = Scope("u-1", null)))
        val ofAnother = schemaOf(datasetOf(listOf(primaryOf(customerType, customerRule)), bound = "shop.order"))
        scope.evaluate(owner, contextOf(ofAnother)).assert()
            .isEqualTo(AndFilter(listOf(TenantIdFilter("t-1"), OwnerIdFilter("u-1"))))
        val ofItsOwn = schemaOf(datasetOf(listOf(primarySource), bound = "shop.order"))
        scope.evaluate(owner, contextOf(ofItsOwn)).assert().isEqualTo(TenantIdFilter("t-1"))
        // Hosted here without a policy, the aggregate is read by the default rule whatever a source's rule grants.
        val hosted = ScopeQueryPolicy(
            ownerships = QueryOwnership.OWNERS,
            restrictions = OwnerRestrictions.BY_OWNERSHIP,
            access = AccessPolicies.of(
                manifest = manifest,
                contexts = setOf("crm"),
                policies = emptyList(),
                aggregatesOf = { emptyList() },
            ),
        )
        val ofCustomers = schemaOf(datasetOf(listOf(primaryOf(customerType, AccessRule.Allow)), bound = "crm.customer"))
        hosted.evaluate(owner, contextOf(ofCustomers)).assert()
            .isEqualTo(AndFilter(listOf(TenantIdFilter("t-1"), OwnerIdFilter("u-1"))))
    }

    /** Dataset shapes, each by its governed sources, the aggregate its rows are bound to and this node's policies. */
    private data class Shape(
        val name: String,
        val sources: List<QueryDatasetAccessSource>,
        val policies: AccessPolicies = AccessPolicies.NONE,
        val bound: String? = null,
        /** What the refusal says of why the dataset is not opened; null when it is. */
        val refusal: String? = null,
        /** Whether an unrestricted secondary/other source is still denied by [AccessQueryPolicy] under the reserved target. */
        val sourceDenied: Boolean = false,
    )

    private val ownerRule = accessPolicy<CustomerState> {
        read(ownerAndSpace())
        write(denyAll())
    }.readRule!!

    private val ownerInOneBranch = accessPolicy<CustomerState> {
        read(anyOf(ownerAndSpace(), callerHasRole("auditor"), AccessAttribute.SPACE eq callerClaim("space")))
        write(denyAll())
    }.readRule!!

    private val ownersOrders = policiesOf(
        accessPolicy<OrderState> {
            read(ownerAndSpace())
            write(denyAll())
        },
    )

    private val team = TargetScope.of("t-2", Scope("(team)"))

    /**
     * A governed primary source decides the owner in place of the default rule, so a reserved target of another tenant
     * opens the dataset only when that source's predicate requires the target's owner: what a query of it then reads.
     */
    @Test
    fun `a reserved target of another tenant opens a dataset by what its primary source's policy requires`() = runTest {
        val unheld = "the access policy of crm.customer does not hold the caller to that owner"
        val grantsAll = primaryOf(customerType, AccessRule.Allow)
        val tenants = primaryOf(customerType, ownerRule, Ownership.TENANT)
        listOf(
            Shape("no source", emptyList()),
            Shape("references only", listOf(refOnlySource)),
            Shape("a joined source", listOf(leftMaskSource)),
            Shape("a rule that requires the owner", listOf(primaryOf(customerType, ownerRule))),
            Shape("this node's policy that requires the owner", listOf(primarySource), ownersOrders),
            // The rows are another aggregate's, whose default rule holds the owner; an unrestricted RESTRICT source is still denied.
            Shape("bound to another aggregate", listOf(grantsAll), bound = "shop.order", sourceDenied = true),
            Shape("the owner in one branch", listOf(primaryOf(customerType, ownerInOneBranch)), refusal = unheld),
            Shape("a rule that grants every row", listOf(grantsAll), refusal = unheld),
            Shape("a source that records no owner", listOf(tenants), refusal = "a crm.customer belongs to its tenant"),
            Shape(
                "a rule that compares a claim",
                listOf(primarySource),
                refusal = "policy of shop.order does not hold"
            ),
            Shape(
                "this node's policy that compares a claim",
                listOf(primarySource),
                ownDepartment,
                refusal = "policy of shop.order does not hold",
            ),
            Shape(
                "bound to the source's aggregate",
                listOf(primarySource),
                bound = "shop.order",
                refusal = "policy of shop.order does not hold",
            ),
            Shape(
                "a policy decided elsewhere",
                listOf(primaryOf(customerType, null)),
                refusal = "the access policy of crm.customer, its primary source, is decided by the service that has it",
            ),
            Shape(
                "one of two sources requires the owner",
                listOf(primaryOf(customerType, ownerRule), primarySource),
                refusal = "does not hold the caller to that owner",
            ),
        ).forEach { shape -> checkOpened(shape) }
    }

    /** Whether [team] opens the dataset of [shape], asked as its query is admitted and as it runs. */
    private suspend fun checkOpened(shape: Shape) {
        val dataset = datasetOf(shape.sources, shape.bound)
        val tenants = TenantPolicy.CALLERS.withReserved(listOf(team))
        val restrictions = shape.policies.ownerRestrictions(mapOf(datasetType to dataset)::get)
        val targets = QueryTargets(tenants, QueryOwnership.OWNERS, restrictions, crossTenant = false)
        val scope = ScopeQueryPolicy(
            tenants,
            ownerships = QueryOwnership.OWNERS,
            restrictions = restrictions,
            access = shape.policies,
        )
        val context = contextOf(schemaOf(dataset))
        val caller = callerOf().caller!!
        // A caller that may act across scopes opens it whatever the source's policy requires, as before.
        val operator = Caller.of("t-1", subject = "root", crossScope = true)
        targets.of(
            QueryModelRef.Dataset(datasetType),
            operator,
            team
        ).tenantId.assert().describedAs(shape.name).isEqualTo("t-2")
        if (shape.refusal == null) {
            val acting = targets.of(QueryModelRef.Dataset(datasetType), caller, team)
            acting.tenantId.assert().describedAs(shape.name).isEqualTo("t-2")
            // What the query then reads is held to the target's owner, by the default rule or by the source's policy.
            val scopeFilter = scope.evaluate(acting, context)
            if (shape.sourceDenied) {
                WowJson.mapper.writeValueAsString(scopeFilter).assert().describedAs(shape.name).contains("(team)")
                assertThrows<ReadDeniedException>(shape.name) {
                    AccessQueryPolicy(shape.policies).evaluate(acting, context)
                }.errorCode.assert().describedAs(shape.name).isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                return
            }
            val read = listOf(
                scopeFilter,
                AccessQueryPolicy(shape.policies).evaluate(acting, context),
            )
            read.joinToString(transform = WowJson.mapper::writeValueAsString).assert().describedAs(shape.name)
                .contains("(team)")
            return
        }
        val refused =
            assertThrows<QueryTargetException>(
                shape.name
            ) { targets.of(QueryModelRef.Dataset(datasetType), caller, team) }
        refused.errorCode.assert().describedAs(shape.name).isEqualTo(QueryErrors.FORBIDDEN)
        refused.message.assert().describedAs(shape.name).contains(shape.refusal)
        // A caller built otherwise is refused as the query runs.
        val acting = Caller.of("t-2", Scope("(team)"), "u-1", attributes = mapOf("dept" to listOf("east")))
        val built = QueryCaller(acting, QueryEntry.HTTP, targetScope = team, originTenantId = "t-1")
        assertThrows<QueryTargetException>(shape.name) { scope.evaluate(built, context) }
    }

    private fun primaryOf(
        aggregate: AggregateType,
        rule: AccessRule?,
        ownership: Ownership = Ownership.OWNER,
    ) = QueryDatasetAccessSource.of(
        alias = "p",
        aggregate = aggregate,
        role = DatasetAccessSourceRole.PRIMARY,
        mode = DatasetJoinAccessMode.RESTRICT,
        accessColumnPrefix = "__access_p_",
        rawAccessColumn = "__access_p__raw",
        accessRule = rule,
        ownership = ownership,
    )

    private fun contextOf(schema: QueryModelSchema): QueryContext<ListQuery> =
        QueryContext(
            ListQuery(MatchAllFilter),
            QueryModelRef.Dataset(datasetType),
            schema,
            QueryType.LIST,
            QueryEntry.HTTP
        )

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

    @Test
    fun `a source whose policy nobody could decide should refuse the query where a denial masks its columns (#10683)`() =
        runTest {
            val maskable = datasetOf(listOf(primarySource.copyRule(AccessRule.Allow), leftMaskSource.copyRule(null)))
            suspend fun evaluated(decision: SourceAccessDecision) =
                AccessQueryPolicy(AccessPolicies.NONE, DatasetAccessSourceResolver { _, _, _ -> decision })
                    .evaluate(callerOf(), contextOf(schemaOf(maskable)))

            val denied = SourceAccessDecision(false, AccessPredicate.Denied, FrameworkCodes.AUTH_FORBIDDEN)
            (evaluated(denied) as AndFilter).operands.mapNotNull(DatasetAccess::sourcePredicateOf).toMap()["c"]
                .assert().isEqualTo(MatchNoneFilter)
            // Undecided by its word, or by a code that says nobody decided though its word does not.
            assertThrows<ReadDeniedException> { evaluated(denied.copy(undecided = true)) }
                .errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            assertThrows<ReadDeniedException> { evaluated(denied.copy(denyCode = FrameworkCodes.PEER_UNAVAILABLE)) }
                .errorCode.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
            assertThrows<IllegalArgumentException> { SourceAccessDecision(authorized = true, undecided = true) }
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
