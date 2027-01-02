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

@file:OptIn(ExperimentalWowApi::class, WowSpi::class)

package me.ahoo.wow.analytics.catalog.server

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.AccessValue
import me.ahoo.wow.api.access.AccessValueType
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasetBuilder
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.ColumnAction
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.io.IOException

/** What a caller may know of a dataset for its rows' actions: what a query of the dataset would let it know. */
class CatalogDatasetReadsTest {
    /** Reaches its whole tenant: the default visibility shows it a dataset without an owner column. */
    private val caller = Caller.of(tenantId = "t1", subject = "mary", tenantLevel = true)
    private val name = DatasetName.of("shop", "invoices")
    private val dataset = published {
        tenant("tenant_id")
        field("tenant_id") {}
        field("owner") {}
        field("member") {}
        field("total") {}
    }

    /** What is said of [dataset] when nothing keeps a value of it from the caller. */
    private val whole = DatasetRead.Readable(table = VIEW)
    private val asked = mutableListOf<String>()

    /** A dataset as the node serves a publication of the catalog: its protection declared, its rows those of [VIEW]. */
    private fun published(block: QueryDatasetBuilder.() -> Unit): QueryDataset = QueryDataset.of(name) {
        storage(WowJson.mapper.createObjectNode().put("table", VIEW))
        lineage(QueryDatasetLineage.DECLARED)
        block()
    }

    private fun reads(
        served: QueryDataset? = dataset,
        visibility: DatasetVisibility = DatasetVisibility.DEFAULT,
        authorization: (ReadAction) -> Authorization = { Authorization.Allowed },
        decision: () -> DatasetPolicyDecision = { DatasetPolicyDecision.ALLOW },
    ): DatasetReads = CatalogDatasetReads(
        QueryDatasets(listOfNotNull(served)),
        { shown, viewer -> visibility.visible(shown, viewer).also { asked += "visibility" } },
        ReadAuthorizer { _, read ->
            asked += "authorizer"
            authorization(read)
        },
        DatasetPolicyResolver { _, _, _ ->
            asked += "policy"
            decision()
        },
    )

    private fun DatasetReads.read(id: String = "shop.invoices", by: Caller = caller): DatasetRead =
        runBlocking { of(id, by) }

    private fun policy(decision: DatasetPolicyDecision): DatasetRead = reads(decision = { decision }).read()

    @Test
    fun `a dataset nothing keeps from the caller is read whole`() {
        reads().read().assert().isEqualTo(whole)
        asked.assert().containsExactly("visibility", "authorizer", "policy")
    }

    @Test
    fun `a dataset the node does not serve, and an id that names none, are refused before anyone is asked`() {
        reads(served = null).read().assert().isEqualTo(DatasetRead.Refused)
        listOf("invoices", "", ".", "shop.", ".invoices", "shop.in voices", "shop.other").forEach { id ->
            reads().read(id).assert().describedAs(id).isEqualTo(DatasetRead.Refused)
        }
        asked.assert().isEmpty()
    }

    /** What the guards say of a dataset file is said of its own rows, not of the publication it takes the name of. */
    @Test
    fun `a dataset that is no publication of the catalog is refused before anyone is asked, served or not`() {
        fun other(protectedBy: QueryDatasetLineage, stored: ObjectNode) = QueryDataset.of(name) {
            tenant("tenant_id")
            field("tenant_id") {}
            field("member") {}
            storage(stored)
            lineage(protectedBy)
        }

        fun node(): ObjectNode = WowJson.mapper.createObjectNode()
        val files = listOf(
            other(QueryDatasetLineage.SOURCE, node().put("table", "crm.invoices")),
            // Even one that reads the publication's own view.
            other(QueryDatasetLineage.SOURCE, node().put("table", VIEW)),
            other(QueryDatasetLineage.NONE, node().put("table", VIEW)),
        ).flatMap { listOf(it, it.withUnavailable("needs revision")) }
        // Nor is one a publication whose rows are of no view it names, while it is served.
        val viewless = listOf(node(), node().put("table", " "), node().put("table", 1))
            .map { other(QueryDatasetLineage.DECLARED, it) }
        (files + viewless).forEach { served ->
            listOf(caller, service).forEach { by ->
                reads(served).read(by = by).assert().describedAs("$served by $by").isEqualTo(DatasetRead.Refused)
            }
        }
        asked.assert().isEmpty()
    }

    /** As a node that starts holds a dataset whose first publication it cannot read: it knows of no view. */
    private val placeholder = QueryDataset.of(name) {
        tenant("tenant_id")
        owner("owner_id")
        space("space_id")
        listOf("tenant_id", "owner_id", "space_id").forEach { field(it) {} }
        lineage(QueryDatasetLineage.DECLARED)
    }.withUnavailable("needs revision")

    @Test
    fun `what stands for a publication never read here is unavailable to whoever may read it, not unknown`() {
        val unavailable = DatasetRead.Unavailable("needs revision")
        placeholder.storage.size().assert().isEqualTo(0)
        listOf(caller, service, Caller.of(tenantId = "t1", subject = "mary")).forEach { by ->
            reads(placeholder).read(by = by).assert().describedAs(by.toString()).isEqualTo(unavailable)
        }
        // Every guard is asked before that is said.
        reads(placeholder, visibility = { _, _ -> false }).read().assert().isEqualTo(DatasetRead.Refused)
        reads(placeholder, authorization = { Authorization.Denied.of("No.") })
            .read().assert().isEqualTo(DatasetRead.Refused)
        reads(placeholder, decision = { DatasetPolicyDecision.deny() }).read().assert().isEqualTo(DatasetRead.Refused)
    }

    /** What a policy says of the publication's own columns, none of which its placeholder declares. */
    @Test
    fun `what stands for a publication never read here is unavailable, whatever the policy leaves an authorized caller`() {
        val restricting = listOf(
            DatasetPolicyDecision.of(columnActions = mapOf("member" to ColumnAction.MASK)),
            DatasetPolicyDecision.of(columnActions = mapOf("member" to ColumnAction.DENY)),
            DatasetPolicyDecision.of(rowFilter = regional),
            DatasetPolicyDecision.of(rowFilter = regional, columnActions = mapOf("member" to ColumnAction.MASK)),
        )
        restricting.forEach { decision ->
            reads(placeholder, decision = { decision }).read()
                .assert().describedAs(decision.toString()).isEqualTo(DatasetRead.Unavailable("needs revision"))
        }
        // Whether it authorizes the caller is still asked, and a policy that fails is still no answer.
        reads(placeholder, decision = { DatasetPolicyDecision.deny() }).read().assert().isEqualTo(DatasetRead.Refused)
        assertThrownBy<IOException> { reads(placeholder, decision = { throw IOException("down") }).read() }
        // Of a dataset that is served, the same filter lets no row be read.
        policy(DatasetPolicyDecision.of(rowFilter = regional)).assert().isEqualTo(DatasetRead.Refused)
    }

    /** A caller of t1, with a claim and a role, and the same one in the place `(shared)` of t2 the service reserves. */
    private val origin = callerIn("t1", Scope.NONE)
    private val shared = callerIn("t2", Scope(ownerId = "(shared)"))

    private fun callerIn(tenantId: String, scope: Scope, crossScope: Boolean = false) = Caller.of(
        tenantId = tenantId,
        scope = scope,
        subject = "mary",
        crossScope = crossScope,
        attributes = mapOf("region" to listOf("north")),
        roles = listOf("auditor"),
    )

    private fun source(
        rule: AccessRule?,
        ownership: Ownership = Ownership.OWNER,
        role: DatasetAccessSourceRole = DatasetAccessSourceRole.PRIMARY,
        alias: String = "i",
    ) = QueryDatasetAccessSource.of(
        alias = alias,
        aggregate = AggregateType("shop", "invoice"),
        role = role,
        accessColumnPrefix = "__access_${alias}_",
        rawAccessColumn = "__access_${alias}__raw",
        accessRule = rule,
        ownership = ownership,
    )

    /** A publication whose rows [sources] govern, and no column of whose own names their owner. */
    private fun governed(vararg sources: QueryDatasetAccessSource): QueryDataset = published {
        tenant("tenant_id")
        field("tenant_id") {}
        field("member") {}
        sources.forEach { accessSource(it) }
    }

    private fun QueryDataset.readInT2(acting: Caller = shared, by: Caller = origin): DatasetRead =
        runBlocking { reads(this@readInT2).of("shop.invoices", acting, by) }

    /** The owner's own attribute compared with the caller's, as `ownerAndSpace()` compares it. */
    private val ownerRule = AccessRule.Comparison.of(
        AccessAttribute.OWNER.name,
        AccessValueType.STRING,
        AccessOperator.EQUAL,
        AccessValue.CallerOwner,
    )
    private val auditorRule = AccessRule.HasRole.of("auditor")
    private val regionRule = AccessRule.Comparison.of(
        "region",
        AccessValueType.STRING,
        AccessOperator.EQUAL,
        AccessValue.CallerClaim.of("region"),
    )

    @Test
    fun `a reserved target of another tenant opens no dataset whose policy another service decides`() {
        governed(source(rule = null)).readInT2().assert().isEqualTo(DatasetRead.Refused)
        // Nor one of which one primary source alone holds the caller to the owner.
        governed(source(AccessRule.OwnerAndSpace), source(rule = null, alias = "j")).readInT2()
            .assert().isEqualTo(DatasetRead.Refused)
        asked.assert().isEmpty()
    }

    @Test
    fun `a reserved target of another tenant opens no dataset whose rows belong to their tenant`() {
        listOf(AccessRule.OwnerAndSpace, ownerRule, AccessRule.Allow).forEach { rule ->
            governed(source(rule, Ownership.TENANT)).readInT2()
                .assert().describedAs(rule.toString()).isEqualTo(DatasetRead.Refused)
        }
        asked.assert().isEmpty()
    }

    @Test
    fun `a reserved target of another tenant opens no dataset whose rule does not hold the caller to its owner`() {
        listOf(
            AccessRule.Allow,
            auditorRule,
            regionRule,
            AccessRule.AnyOf.of(listOf(AccessRule.OwnerAndSpace, auditorRule)),
            AccessRule.AnyOf.of(emptyList()),
            AccessRule.AllOf.of(listOf(auditorRule, regionRule)),
            AccessRule.Not.of(ownerRule),
            // Another owner than the target's.
            AccessRule.Comparison.of(
                AccessAttribute.OWNER.name,
                AccessValueType.STRING,
                AccessOperator.EQUAL,
                AccessValue.Literal.of("(team)"),
            ),
        ).forEach { rule ->
            governed(source(rule)).readInT2()
                .assert().describedAs(rule.toString()).isEqualTo(DatasetRead.Refused)
        }
        asked.assert().isEmpty()
    }

    @Test
    fun `a reserved target of another tenant opens a dataset whose rule holds the caller to the owner it names`() {
        listOf(
            AccessRule.OwnerAndSpace,
            ownerRule,
            AccessRule.AllOf.of(listOf(auditorRule, AccessRule.AllOf.of(listOf(ownerRule)))),
            AccessRule.AnyOf.of(listOf(ownerRule, AccessRule.AllOf.of(listOf(regionRule, AccessRule.OwnerAndSpace)))),
        ).forEach { rule ->
            governed(source(rule)).readInT2().assert().describedAs(rule.toString()).isEqualTo(whole)
        }
        // A joined source says nothing of whose the rows are.
        val joined = source(rule = null, role = DatasetAccessSourceRole.INNER, alias = "j")
        governed(source(AccessRule.OwnerAndSpace), joined).readInT2().assert().isEqualTo(whole)
        // Without a governed primary source its own owner column does, and one that has none is not seen.
        published {
            tenant("tenant_id")
            owner("owner")
            field("tenant_id") {}
            field("owner") {}
        }.readInT2().assert().isEqualTo(whole)
        dataset.readInT2().assert().isEqualTo(DatasetRead.Refused)
        // A target that names no owner holds it to none.
        governed(source(AccessRule.OwnerAndSpace)).readInT2(callerIn("t2", Scope.NONE))
            .assert().isEqualTo(DatasetRead.Refused)
    }

    @Test
    fun `in its own tenant, and to a caller that may act across scopes, a dataset is open whatever holds its rows`() {
        val delegated = governed(source(rule = null))
        delegated.readInT2(acting = callerIn("t1", Scope(ownerId = "(shared)"))).assert().isEqualTo(whole)
        delegated.readInT2(by = callerIn("t1", Scope.NONE, crossScope = true)).assert().isEqualTo(whole)
        // One that acts nowhere else is asked of alone.
        reads(delegated).read(by = origin).assert().isEqualTo(whole)
    }

    @Test
    fun `a dataset the caller does not see is refused, by the default rule or by the application's`() {
        // The default rule holds this caller to the rows it owns, and the dataset's scope names no owner.
        reads().read(by = Caller.of(tenantId = "t1", subject = "mary")).assert().isEqualTo(DatasetRead.Refused)
        reads(visibility = { _, viewer -> viewer.caller != caller || viewer.entry != QueryEntry.HTTP })
            .read().assert().isEqualTo(DatasetRead.Refused)
        asked.assert().containsExactly("visibility", "visibility")
    }

    @Test
    fun `a caller a read authorizer refuses the dataset's descriptor is refused`() {
        val actions = mutableListOf<ReadAction>()
        reads(
            authorization = { read ->
                actions += read
                Authorization.Denied.of("mary reads no dataset.")
            },
        ).read().assert().isEqualTo(DatasetRead.Refused)
        actions.assert().containsExactly(
            ReadAction.of(QueryModelRef.Dataset(name), QueryType.DESCRIBE, QueryEntry.HTTP),
        )
        asked.assert().containsExactly("visibility", "authorizer")
    }

    @Test
    fun `a policy that lets the caller read no row refuses the dataset`() {
        listOf(
            DatasetPolicyDecision.deny(),
            DatasetPolicyDecision.of(rowFilter = AccessPredicate.Denied),
            DatasetPolicyDecision.of(rowFilter = AccessPredicate.Unknown),
            // Answers in groups alone: one row's id is what it hides.
            DatasetPolicyDecision.of(minGroupCount = 2),
        ).forEach { policy(it).assert().describedAs(it.toString()).isEqualTo(DatasetRead.Refused) }
        policy(DatasetPolicyDecision.of(minGroupCount = 1)).assert().isEqualTo(whole)
    }

    /** A comparison with a claim the caller holds: some row may be its. */
    private val own = AccessPredicate.Comparison.of(AccessAttribute.OWNER, AccessOperator.EQUAL, listOf("mary"))

    /** A comparison with a claim the caller holds, of an attribute that is no field of [dataset]. */
    private val regional = AccessPredicate.Comparison.of(
        AccessAttribute.single<Any, String>("region", String::class.java),
        AccessOperator.EQUAL,
        listOf("north"),
    )

    private fun filtered(rowFilter: AccessPredicate): DatasetRead = policy(
        DatasetPolicyDecision.of(rowFilter = rowFilter)
    )

    @Test
    fun `a row filter put together to hold for no row refuses the dataset`() {
        listOf(
            AccessPredicate.AllOf.of(listOf(own, AccessPredicate.Unknown)),
            AccessPredicate.AllOf.of(listOf(own, AccessPredicate.Denied)),
            AccessPredicate.AnyOf.of(emptyList()),
            AccessPredicate.AnyOf.of(listOf(AccessPredicate.Denied, AccessPredicate.Unknown)),
            AccessPredicate.Not.of(AccessPredicate.Allowed),
            AccessPredicate.Not.of(AccessPredicate.AllOf.of(emptyList())),
            // A claim the caller does not hold grants nothing, however it is negated.
            AccessPredicate.Not.of(AccessPredicate.Unknown),
            AccessPredicate.Not.of(AccessPredicate.AnyOf.of(listOf(AccessPredicate.Allowed, own))),
            AccessPredicate.Not.of(AccessPredicate.AnyOf.of(listOf(own, AccessPredicate.Unknown))),
            AccessPredicate.Not.of(AccessPredicate.Not.of(AccessPredicate.Denied)),
        ).forEach { filtered(it).assert().describedAs(it.toString()).isEqualTo(DatasetRead.Refused) }
    }

    @Test
    fun `a row filter that may hold for some row lets the dataset be read`() {
        listOf(
            own,
            AccessPredicate.Not.of(own),
            AccessPredicate.AllOf.of(emptyList()),
            AccessPredicate.AnyOf.of(listOf(own, AccessPredicate.Unknown)),
            AccessPredicate.Not.of(AccessPredicate.Denied),
            AccessPredicate.Not.of(AccessPredicate.AnyOf.of(emptyList())),
            AccessPredicate.Not.of(AccessPredicate.AllOf.of(listOf(AccessPredicate.Denied, own))),
        ).forEach { filtered(it).assert().describedAs(it.toString()).isEqualTo(whole) }
    }

    /** As its queries read such a comparison: it matches no row, and neither does its negation. */
    @Test
    fun `a row filter that compares what is no field of the dataset holds for no row by that, however it is negated`() {
        listOf(
            regional,
            AccessPredicate.Not.of(regional),
            AccessPredicate.AllOf.of(listOf(own, regional)),
            AccessPredicate.AllOf.of(listOf(own, AccessPredicate.Not.of(regional))),
            AccessPredicate.AnyOf.of(listOf(regional, AccessPredicate.Denied)),
            AccessPredicate.Not.of(AccessPredicate.AnyOf.of(listOf(own, regional))),
        ).forEach { filtered(it).assert().describedAs(it.toString()).isEqualTo(DatasetRead.Refused) }
        listOf(
            AccessPredicate.AnyOf.of(listOf(own, regional)),
            AccessPredicate.Not.of(AccessPredicate.AllOf.of(listOf(own, regional))),
        ).forEach { filtered(it).assert().describedAs(it.toString()).isEqualTo(whole) }
        // Of a dataset that has the field, some row may be its.
        val withRegion = published {
            tenant("tenant_id")
            field("tenant_id") {}
            field("region") {}
        }
        reads(served = withRegion, decision = { DatasetPolicyDecision.of(rowFilter = regional) })
            .read().assert().isEqualTo(whole)
    }

    @Test
    fun `two policies that together let the caller read no row refuse the dataset`() {
        fun answering(rowFilter: AccessPredicate) =
            DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.of(rowFilter = rowFilter) }

        fun together(vararg filters: AccessPredicate): DatasetRead = CatalogDatasetReads(
            QueryDatasets(listOf(dataset)),
            DatasetVisibility.DEFAULT,
            ReadAuthorizer.ALLOW_ALL,
            DatasetPolicyResolver.allOf(filters.map(::answering)),
        ).read()

        together(own, AccessPredicate.Unknown).assert().isEqualTo(DatasetRead.Refused)
        together(AccessPredicate.Unknown, own).assert().isEqualTo(DatasetRead.Refused)
        together(own, AccessPredicate.Allowed).assert().isEqualTo(whole)
        together(own, AccessPredicate.Not.of(own)).assert().isEqualTo(whole)
    }

    private val service = Caller.of(tenantId = "t1", subject = "svc", service = true)

    @Test
    fun `a service reads the dataset without its policy asked, as its queries do`() {
        reads(decision = { DatasetPolicyDecision.deny() }).read(by = service).assert().isEqualTo(whole)
        reads(decision = { throw IOException("down") }).read(by = service).assert().isEqualTo(whole)
        reads(decision = { DatasetPolicyDecision.of(columnActions = mapOf("member" to ColumnAction.DENY)) })
            .read(by = service).assert().isEqualTo(whole)
        asked.distinct().assert().containsExactly("visibility", "authorizer")
    }

    @Test
    fun `a service is refused by every other guard of the dataset, and told why it is not served now`() {
        reads(served = null).read(by = service).assert().isEqualTo(DatasetRead.Refused)
        reads(visibility = { _, _ -> false }).read(by = service).assert().isEqualTo(DatasetRead.Refused)
        reads(authorization = { Authorization.Denied.of("No.") })
            .read(by = service).assert().isEqualTo(DatasetRead.Refused)
        // A dataset without a tenant column is the default tenant's, and a service of another learns nothing of it.
        val shared = published {
            tenantless()
            field("total") {}
        }
        reads(served = shared).read(by = service).assert().isEqualTo(DatasetRead.Refused)
        reads(served = dataset.withUnavailable("needs revision"))
            .read(by = service).assert().isEqualTo(DatasetRead.Unavailable("needs revision"))
    }

    @Test
    fun `a column whose value the policy hides in any way is denied, and one it names in vain refuses the dataset`() {
        val hidden = listOf(ColumnAction.MASK, ColumnAction.REDACT, ColumnAction.DENY)
        hidden.forEach { action ->
            policy(DatasetPolicyDecision.of(columnActions = mapOf("member" to action, "total" to ColumnAction.ALLOW)))
                .assert().describedAs(action.name).isEqualTo(DatasetRead.Readable(setOf("member"), VIEW))
            policy(DatasetPolicyDecision.of(columnActions = mapOf("member_id" to action)))
                .assert().describedAs(action.name).isEqualTo(DatasetRead.Refused)
        }
        // A column that is allowed hides nothing, there or not.
        policy(DatasetPolicyDecision.of(columnActions = mapOf("member_id" to ColumnAction.ALLOW)))
            .assert().isEqualTo(whole)
    }

    @Test
    fun `only a caller that may read the dataset is told why its queries are refused now`() {
        val suspended = dataset.withUnavailable("needs revision")
        reads(served = suspended).read().assert().isEqualTo(DatasetRead.Unavailable("needs revision"))
        reads(served = suspended, visibility = { _, _ -> false }).read().assert().isEqualTo(DatasetRead.Refused)
        reads(served = suspended, authorization = { Authorization.Denied.of("No.") })
            .read().assert().isEqualTo(DatasetRead.Refused)
        reads(served = suspended, decision = { DatasetPolicyDecision.deny() })
            .read().assert().isEqualTo(DatasetRead.Refused)
    }

    @Test
    fun `a guard that fails is thrown, never taken for an answer`() {
        assertThrownBy<IOException> { reads(authorization = { throw IOException("down") }).read() }
        assertThrownBy<IOException> { reads(decision = { throw IOException("down") }).read() }
    }

    private companion object {
        /** The view a publication of the dataset reads. */
        const val VIEW = "wow_datasets.ds_shop_invoices_v1"
    }
}
