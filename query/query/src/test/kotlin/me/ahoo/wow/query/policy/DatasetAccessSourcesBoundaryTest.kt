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
import me.ahoo.wow.api.access.AccessOperator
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
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.filter.QueryContext
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Boundary tests for [AccessQueryPolicy] on wide-table dataset sources: remote TENANT owner checks,
 * same-node [ReadAuthorizer] enforcement (governed, default-rule, and bound aggregates), and target forwarding.
 */
@OptIn(InternalWowApi::class, WowSpi::class)
class DatasetAccessSourcesBoundaryTest {
    private data class OrderState(val id: String)
    private data class CustomerState(val id: String)

    private val orderType = AggregateType("shop", "order")
    private val customerType = AggregateType("crm", "customer")
    private val countryType = AggregateType("ref", "country")
    private val datasetType = DatasetName.of("shop", "order_customer")
    private val regionAttr: AccessAttribute.Single<OrderState, String> =
        AccessAttribute.single("region", String::class.java)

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

    private val ownDepartment: AccessPolicies = AccessPolicies.of(
        manifest = manifest,
        contexts = setOf("shop"),
        policies = listOf(
            accessPolicy<OrderState> {
                read(regionAttr eq callerClaim("dept"))
                write(denyAll())
            },
        ),
        aggregatesOf = { listOf(orderType) },
    )

    private val boundRestriction: FilterExpression =
        DatasetAccess.restriction(EqualFilter(DatasetAccess.fieldOf(regionAttr), "east"))

    private val asked = mutableListOf<Pair<Caller, ReadAction>>()

    private fun refusing(refused: AggregateType, code: String = FrameworkCodes.AUTH_FORBIDDEN) =
        ReadAuthorizer { caller, read ->
            asked += caller to read
            if (read.ref == QueryModelRef.Snapshot(refused)) {
                Authorization.Denied.of("Not for ${caller.subject}.", code)
            } else {
                Authorization.Allowed
            }
        }

    private fun datasetOf(sources: List<QueryDatasetAccessSource>, bound: String? = null): QueryDataset =
        QueryDataset.of(datasetType) {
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

    private suspend fun schemaOf(dataset: QueryDataset): QueryModelSchema {
        val storage = InMemoryDatasetStorage()
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        return catalog.schema(QueryModelRef.Dataset(dataset.name))
    }

    private fun contextOf(schema: QueryModelSchema): QueryContext<ListQuery> =
        QueryContext(
            ListQuery(MatchAllFilter),
            QueryModelRef.Dataset(datasetType),
            schema,
            QueryType.LIST,
            QueryEntry.HTTP
        )

    private fun callerOf(subject: String = "u-1", dept: String = "east"): QueryCaller = QueryCaller.of(
        Caller.of(
            subject = subject,
            tenantId = "t-1",
            scope = Scope(subject),
            attributes = mapOf("dept" to listOf(dept))
        ),
    )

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

    private fun orders(role: DatasetAccessSourceRole, mode: DatasetJoinAccessMode) = QueryDatasetAccessSource.of(
        alias = "o",
        aggregate = orderType,
        role = role,
        mode = mode,
        accessColumnPrefix = "__access_o_",
        rawAccessColumn = "__access_o__raw",
    )

    @Test
    fun `an owner compared on another service's source should match nothing where its aggregate is its tenant's`() =
        runTest {
            val absent = AccessPredicate.Comparison(AccessAttribute.OWNER, AccessOperator.IS_NULL)
            val present = AccessPredicate.Not(absent)
            val owned = AccessPredicate.Comparison(AccessAttribute.OWNER, AccessOperator.EQUAL, listOf("u-1"))
            val spaced = AccessPredicate.Comparison(AccessAttribute.SPACE, AccessOperator.EQUAL, listOf("s-1"))
            val owner = DatasetAccess.fieldOf(AccessAttribute.OWNER)
            val space = EqualFilter(DatasetAccess.fieldOf(AccessAttribute.SPACE), "s-1")

            suspend fun compiled(predicate: AccessPredicate, ownership: Ownership): FilterExpression {
                val resolver = DatasetAccessSourceResolver { _, _, _ -> SourceAccessDecision(true, predicate) }
                val dataset = datasetOf(listOf(primaryOf(customerType, null, ownership)))
                val filter = AccessQueryPolicy(AccessPolicies.NONE, resolver)
                    .evaluate(callerOf(), contextOf(schemaOf(dataset)))
                return DatasetAccess.sourcePredicateOf(filter)!!.second
            }
            listOf(absent, present, owned, AccessPredicate.Not(owned)).forEach { predicate ->
                compiled(predicate, Ownership.TENANT).assert().describedAs("$predicate").isEqualTo(MatchNoneFilter)
            }
            compiled(AccessPredicate.AnyOf(listOf(absent, spaced)), Ownership.TENANT).assert().isEqualTo(space)
            compiled(absent, Ownership.OWNER).assert().isEqualTo(IsNullFilter(owner))
            compiled(present, Ownership.OWNER).assert().isEqualTo(IsNotNullFilter(owner))
            compiled(owned, Ownership.OWNER).assert().isEqualTo(EqualFilter(owner, "u-1"))
        }

    @Test
    fun `this node's read authorizer should decide each source this node hosts, with a policy or without`() = runTest {
        suspend fun evaluated(access: AccessPolicies, authorizer: ReadAuthorizer, source: QueryDatasetAccessSource) =
            AccessQueryPolicy(access, readAuthorizer = authorizer)
                .evaluate(callerOf(), contextOf(schemaOf(datasetOf(listOf(source)))))

        val codes = listOf(FrameworkCodes.AUTH_FORBIDDEN, FrameworkCodes.AUTH_UNAVAILABLE)
        listOf(
            DatasetAccessSourceRole.PRIMARY,
            DatasetAccessSourceRole.INNER,
            DatasetAccessSourceRole.LEFT,
        ).forEach { role ->
            codes.forEach { code ->
                assertThrows<ReadDeniedException>("$role") {
                    evaluated(ownDepartment, refusing(orderType, code), orders(role, DatasetJoinAccessMode.RESTRICT))
                }.errorCode.assert().describedAs("$role").isEqualTo(code)
            }
        }
        val masked = orders(DatasetAccessSourceRole.LEFT, DatasetJoinAccessMode.MASK_COLUMNS)
        DatasetAccess.sourcePredicateOf(evaluated(ownDepartment, refusing(orderType), masked)).assert()
            .isEqualTo("o" to MatchNoneFilter)
        assertThrows<ReadDeniedException> {
            evaluated(ownDepartment, refusing(orderType, FrameworkCodes.AUTH_UNAVAILABLE), masked)
        }.errorCode.assert().isEqualTo(FrameworkCodes.AUTH_UNAVAILABLE)

        DatasetAccess.sourcePredicateOf(evaluated(ownDepartment, refusing(customerType), masked)).assert()
            .isEqualTo("o" to EqualFilter(DatasetAccess.fieldOf(regionAttr), "east"))
        asked.clear()
        evaluated(
            ownDepartment,
            refusing(orderType),
            QueryDatasetAccessSource.of(
                alias = "o",
                aggregate = orderType,
                role = DatasetAccessSourceRole.LEFT,
                mode = DatasetJoinAccessMode.REFERENCE_ONLY,
            ),
        ).assert().isEqualTo(MatchAllFilter)
        asked.assert().isEmpty()

        // Same-node hosted default-rule aggregate (no AccessPolicy): local authorizer still runs and defaultRuleOf applies.
        val unruledCrm = AccessPolicies.of(
            manifest = manifest,
            contexts = setOf("crm"),
            policies = emptyList(),
            aggregatesOf = { emptyList() },
        )
        val localDefaultSource = primaryOf(customerType, AccessRule.OwnerAndSpace, Ownership.OWNER)
        assertThrows<ReadDeniedException> {
            evaluated(unruledCrm, refusing(customerType), localDefaultSource)
        }.errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        DatasetAccess.sourcePredicateOf(evaluated(unruledCrm, refusing(orderType), localDefaultSource)).assert()
            .isEqualTo("p" to EqualFilter(DatasetAccess.fieldOf(AccessAttribute.OWNER), "u-1"))
    }

    @Test
    fun `this node's read authorizer should not be asked of a source another service's rule or answer decides`() =
        runTest {
            val policy = AccessQueryPolicy(
                ownDepartment,
                DatasetAccessSourceResolver { _, _, _ -> SourceAccessDecision(authorized = true) },
                refusing(customerType),
            )
            val ruled = policy.evaluate(
                callerOf(),
                contextOf(schemaOf(datasetOf(listOf(primaryOf(customerType, customerRule))))),
            )
            DatasetAccess.sourcePredicateOf(ruled).assert()
                .isEqualTo("p" to EqualFilter(DatasetAccess.fieldOf(AccessAttribute.OWNER), "u-1"))
            val resolved = policy.evaluate(
                callerOf(),
                contextOf(schemaOf(datasetOf(listOf(primaryOf(customerType, null))))),
            )
            DatasetAccess.sourcePredicateOf(resolved).assert().isEqualTo("p" to MatchAllFilter)
            asked.assert().isEmpty()
        }

    @Test
    fun `this node's read authorizer should decide the aggregate a dataset is bound to, with a policy or without`() =
        runTest {
            val unruled = AccessPolicies.of(
                manifest = manifest,
                contexts = setOf("crm"),
                policies = emptyList(),
                aggregatesOf = { emptyList() },
            )
            mapOf(
                orderType to (ownDepartment to boundRestriction),
                customerType to (unruled to MatchAllFilter),
            ).forEach { (bound, governed) ->
                val (access, restriction) = governed
                val context = contextOf(schemaOf(datasetOf(emptyList(), bound = bound.toString())))
                val closed = AccessQueryPolicy(access, readAuthorizer = refusing(bound))
                asked.clear()
                val vouched = QueryCaller(callerOf().caller, QueryEntry.HTTP, vouched = true)
                assertThrows<ReadDeniedException>("$bound") { closed.evaluate(vouched, context) }
                    .errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                asked.assert().containsExactly(
                    vouched.caller!! to
                        ReadAction(QueryModelRef.Snapshot(bound), QueryType.LIST, QueryEntry.HTTP, vouched = true),
                )
                AccessQueryPolicy(access, readAuthorizer = refusing(countryType)).evaluate(callerOf(), context)
                    .assert().describedAs("$bound").isEqualTo(restriction)

                asked.clear()
                closed.evaluate(QueryCaller.IN_PROCESS, context).assert().describedAs("$bound")
                    .isEqualTo(MatchAllFilter)
                asked.assert().isEmpty()

                // Service callers still go through ReadAuthorizer on datasets, while bypassing row-level AccessPolicy.
                val service = QueryCaller.of(Caller.ofService("bi", "t-1"))
                assertThrows<ReadDeniedException>("$bound service denied") {
                    closed.evaluate(service, context)
                }.errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                asked.assert().containsExactly(
                    service.caller!! to
                        ReadAction(QueryModelRef.Snapshot(bound), QueryType.LIST, QueryEntry.IN_PROCESS),
                )
                AccessQueryPolicy(access, readAuthorizer = refusing(countryType)).evaluate(service, context)
                    .assert().describedAs("$bound service allowed").isEqualTo(MatchAllFilter)
            }
        }

    @Test
    fun `service caller dataset queries invoke read authorizer for hosted sources and respect mask or deny`() =
        runTest {
            val service = QueryCaller.of(Caller.ofService("bi", "t-1"))
            val masked = orders(DatasetAccessSourceRole.LEFT, DatasetJoinAccessMode.MASK_COLUMNS)
            val restricted = orders(DatasetAccessSourceRole.INNER, DatasetJoinAccessMode.RESTRICT)

            DatasetAccess.sourcePredicateOf(
                AccessQueryPolicy(ownDepartment, readAuthorizer = refusing(orderType))
                    .evaluate(service, contextOf(schemaOf(datasetOf(listOf(masked))))),
            ).assert().isEqualTo("o" to MatchNoneFilter)

            assertThrows<ReadDeniedException> {
                AccessQueryPolicy(ownDepartment, readAuthorizer = refusing(orderType, FrameworkCodes.AUTH_UNAVAILABLE))
                    .evaluate(service, contextOf(schemaOf(datasetOf(listOf(masked)))))
            }.errorCode.assert().isEqualTo(FrameworkCodes.AUTH_UNAVAILABLE)

            assertThrows<ReadDeniedException> {
                AccessQueryPolicy(ownDepartment, readAuthorizer = refusing(orderType))
                    .evaluate(service, contextOf(schemaOf(datasetOf(listOf(restricted)))))
            }.errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)

            DatasetAccess.sourcePredicateOf(
                AccessQueryPolicy(ownDepartment, readAuthorizer = refusing(countryType))
                    .evaluate(service, contextOf(schemaOf(datasetOf(listOf(restricted))))),
            ).assert().isEqualTo("o" to MatchAllFilter)
        }

    @Test
    fun `a masked source nobody could decide on refuses the query, and is emptied only by a decision`() = runTest {
        val masked = orders(DatasetAccessSourceRole.LEFT, DatasetJoinAccessMode.MASK_COLUMNS)
        val context = contextOf(schemaOf(datasetOf(listOf(masked))))
        listOf(callerOf(), QueryCaller.of(Caller.ofService("bi", "t-1"))).forEach { caller ->
            listOf(
                FrameworkCodes.AUTH_UNAVAILABLE,
                FrameworkCodes.PEER_UNAVAILABLE,
                FrameworkCodes.REQUEST_RATE_LIMITED,
                "wow.auth.of-a-newer-node",
            ).forEach { code ->
                assertThrows<ReadDeniedException>(code) {
                    AccessQueryPolicy(ownDepartment, readAuthorizer = refusing(orderType, code))
                        .evaluate(caller, context)
                }.errorCode.assert().isEqualTo(code)
            }
            listOf(
                FrameworkCodes.AUTH_FORBIDDEN,
                FrameworkCodes.AUTH_UNAUTHENTICATED,
                "shop.clerks-only",
            ).forEach { code ->
                DatasetAccess.sourcePredicateOf(
                    AccessQueryPolicy(ownDepartment, readAuthorizer = refusing(orderType, code))
                        .evaluate(caller, context),
                ).assert().describedAs(code).isEqualTo("o" to MatchNoneFilter)
            }
        }
    }

    @Test
    fun `a masked source another service's answer decides is emptied by a decision alone, whatever it says of it`() =
        runTest {
            val masked = customerSource(DatasetAccessSourceRole.LEFT, DatasetJoinAccessMode.MASK_COLUMNS, rule = null)
            val context = contextOf(schemaOf(datasetOf(listOf(masked))))
            suspend fun answered(code: String): FilterExpression {
                val denied = SourceAccessDecision(
                    authorized = false,
                    predicate = AccessPredicate.Denied,
                    denyCode = code,
                    undecided = false,
                )
                return AccessQueryPolicy(AccessPolicies.NONE, DatasetAccessSourceResolver { _, _, _ -> denied })
                    .evaluate(callerOf(), context)
            }
            listOf(
                FrameworkCodes.PEER_UNAVAILABLE,
                FrameworkCodes.REQUEST_RATE_LIMITED,
                "wow.auth.of-a-newer-node",
            ).forEach { code ->
                assertThrows<ReadDeniedException>(code) { answered(code) }.errorCode.assert().isEqualTo(code)
            }
            listOf(FrameworkCodes.AUTH_FORBIDDEN, "crm.clerks-only").forEach { code ->
                DatasetAccess.sourcePredicateOf(answered(code)).assert().describedAs(code)
                    .isEqualTo("c" to MatchNoneFilter)
            }
        }

    private fun customerSource(
        role: DatasetAccessSourceRole,
        mode: DatasetJoinAccessMode,
        rule: AccessRule?,
    ) = QueryDatasetAccessSource.of(
        alias = "c",
        aggregate = customerType,
        role = role,
        mode = mode,
        accessColumnPrefix = "__access_c_",
        rawAccessColumn = "__access_c__raw",
        accessRule = rule,
        ownership = Ownership.OWNER,
    )

    @Test
    fun `local and carried-rule sources enforce cross-tenant reserved-target owner restrictions`() = runTest {
        val reservedTarget = TargetScope.of("t-2", Scope("(team)"))
        val queryCaller = QueryCaller(
            caller = Caller.of(
                tenantId = "t-2",
                scope = Scope("(team)"),
                subject = "u-1",
                attributes = mapOf("dept" to listOf("east")),
            ),
            entry = QueryEntry.HTTP,
            targetScope = reservedTarget,
            originTenantId = "t-1",
        )
        suspend fun eval(access: AccessPolicies, source: QueryDatasetAccessSource) =
            AccessQueryPolicy(access).evaluate(queryCaller, contextOf(schemaOf(datasetOf(listOf(source)))))

        val unrestricted = listOf(
            accessPolicy<CustomerState> {
                read(allowAll())
                write(denyAll())
            }.readRule!!,
            accessPolicy<CustomerState> {
                read(AccessAttribute.SPACE eq callerClaim("dept"))
                write(denyAll())
            }.readRule!!,
        )
        for (rule in unrestricted) {
            val left = customerSource(DatasetAccessSourceRole.LEFT, DatasetJoinAccessMode.MASK_COLUMNS, rule)
            DatasetAccess.sourcePredicateOf(eval(AccessPolicies.NONE, left)).assert().isEqualTo("c" to MatchNoneFilter)
            val inner = customerSource(DatasetAccessSourceRole.INNER, DatasetJoinAccessMode.RESTRICT, rule)
            assertThrows<ReadDeniedException> { eval(AccessPolicies.NONE, inner) }
                .errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }

        val localLeft = orders(DatasetAccessSourceRole.LEFT, DatasetJoinAccessMode.MASK_COLUMNS)
        DatasetAccess.sourcePredicateOf(eval(ownDepartment, localLeft)).assert().isEqualTo("o" to MatchNoneFilter)
        assertThrows<ReadDeniedException> {
            eval(ownDepartment, orders(DatasetAccessSourceRole.INNER, DatasetJoinAccessMode.RESTRICT))
        }.errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)

        val ownerRule = accessPolicy<CustomerState> {
            read(ownerAndSpace())
            write(denyAll())
        }.readRule!!
        val opened = customerSource(DatasetAccessSourceRole.INNER, DatasetJoinAccessMode.RESTRICT, ownerRule)
        DatasetAccess.sourcePredicateOf(eval(AccessPolicies.NONE, opened)).assert()
            .isEqualTo("c" to EqualFilter(DatasetAccess.fieldOf(AccessAttribute.OWNER), "(team)"))
    }

    @Test
    fun `hosted source declaring access attributes without policy fails closed under deferred missingAtRead`() =
        runTest {
            val deferred = AccessPolicies.of(
                manifest = manifest,
                contexts = setOf("shop"),
                policies = emptyList(),
                aggregatesOf = { emptyList() },
                missingAtRead = "register policy",
            )
            val source = orders(DatasetAccessSourceRole.PRIMARY, DatasetJoinAccessMode.RESTRICT)
            assertThrows<IllegalStateException> {
                AccessQueryPolicy(deferred).evaluate(callerOf(), contextOf(schemaOf(datasetOf(listOf(source)))))
            }
        }

    @Test
    fun `a resolver should be told the query's target and its caller's own tenant, or the caller alone`() = runTest {
        val target = TargetScope.of("t-2", Scope("bob"))
        val operator = Caller.of("t-1", subject = "root", crossScope = true)
        val reading = QueryTargets.DEFAULT.of(QueryModelRef.Dataset(datasetType), operator, target)
        val context = contextOf(schemaOf(datasetOf(listOf(primaryOf(customerType, null)))))
        val acting = operator.copyWith(tenantId = "t-2", scope = Scope("bob"))

        val seen = mutableListOf<List<Any?>>()
        val targeted = object : DatasetAccessSourceResolver {
            override suspend fun resolve(
                caller: Caller,
                source: QueryDatasetAccessSource,
                operation: QueryType,
            ): SourceAccessDecision = error("The query's target is asked for too.")

            override suspend fun resolve(
                caller: Caller,
                source: QueryDatasetAccessSource,
                operation: QueryType,
                targetScope: TargetScope?,
                originTenantId: String?,
            ): SourceAccessDecision {
                seen += listOf(caller, targetScope, originTenantId)
                return SourceAccessDecision(authorized = true)
            }
        }
        AccessQueryPolicy(AccessPolicies.NONE, targeted).evaluate(reading, context)
        seen.single().assert().containsExactly(acting, target, "t-1")

        val callers = mutableListOf<Caller>()
        val plain = DatasetAccessSourceResolver { caller, _, _ ->
            callers += caller
            SourceAccessDecision(authorized = true)
        }
        AccessQueryPolicy(AccessPolicies.NONE, plain).evaluate(reading, context)
        callers.single().assert().isEqualTo(acting)
    }
}
