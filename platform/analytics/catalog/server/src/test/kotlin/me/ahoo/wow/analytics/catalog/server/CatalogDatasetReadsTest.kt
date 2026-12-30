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
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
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
        listOf(
            other(QueryDatasetLineage.SOURCE, node().put("table", "crm.invoices")),
            // Even one that reads the publication's own view.
            other(QueryDatasetLineage.SOURCE, node().put("table", VIEW)),
            other(QueryDatasetLineage.NONE, node().put("table", VIEW)),
            // Nor is one a publication whose rows are of no view it names.
            other(QueryDatasetLineage.DECLARED, node()),
            other(QueryDatasetLineage.DECLARED, node().put("table", " ")),
            other(QueryDatasetLineage.DECLARED, node().put("table", 1)),
        ).flatMap { listOf(it, it.withUnavailable("needs revision")) }.forEach { served ->
            listOf(caller, service).forEach { by ->
                reads(served).read(by = by).assert().describedAs("$served by $by").isEqualTo(DatasetRead.Refused)
            }
        }
        asked.assert().isEmpty()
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
    private val own = AccessPredicate.Comparison(AccessAttribute.OWNER, AccessOperator.EQUAL, listOf("mary"))

    /** A comparison with a claim the caller holds, of an attribute that is no field of [dataset]. */
    private val regional = AccessPredicate.Comparison(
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
            AccessPredicate.AllOf(listOf(own, AccessPredicate.Unknown)),
            AccessPredicate.AllOf(listOf(own, AccessPredicate.Denied)),
            AccessPredicate.AnyOf(emptyList()),
            AccessPredicate.AnyOf(listOf(AccessPredicate.Denied, AccessPredicate.Unknown)),
            AccessPredicate.Not(AccessPredicate.Allowed),
            AccessPredicate.Not(AccessPredicate.AllOf(emptyList())),
            // A claim the caller does not hold grants nothing, however it is negated.
            AccessPredicate.Not(AccessPredicate.Unknown),
            AccessPredicate.Not(AccessPredicate.AnyOf(listOf(AccessPredicate.Allowed, own))),
            AccessPredicate.Not(AccessPredicate.AnyOf(listOf(own, AccessPredicate.Unknown))),
            AccessPredicate.Not(AccessPredicate.Not(AccessPredicate.Denied)),
        ).forEach { filtered(it).assert().describedAs(it.toString()).isEqualTo(DatasetRead.Refused) }
    }

    @Test
    fun `a row filter that may hold for some row lets the dataset be read`() {
        listOf(
            own,
            AccessPredicate.Not(own),
            AccessPredicate.AllOf(emptyList()),
            AccessPredicate.AnyOf(listOf(own, AccessPredicate.Unknown)),
            AccessPredicate.Not(AccessPredicate.Denied),
            AccessPredicate.Not(AccessPredicate.AnyOf(emptyList())),
            AccessPredicate.Not(AccessPredicate.AllOf(listOf(AccessPredicate.Denied, own))),
        ).forEach { filtered(it).assert().describedAs(it.toString()).isEqualTo(whole) }
    }

    /** As its queries read such a comparison: it matches no row, and neither does its negation. */
    @Test
    fun `a row filter that compares what is no field of the dataset holds for no row by that, however it is negated`() {
        listOf(
            regional,
            AccessPredicate.Not(regional),
            AccessPredicate.AllOf(listOf(own, regional)),
            AccessPredicate.AllOf(listOf(own, AccessPredicate.Not(regional))),
            AccessPredicate.AnyOf(listOf(regional, AccessPredicate.Denied)),
            AccessPredicate.Not(AccessPredicate.AnyOf(listOf(own, regional))),
        ).forEach { filtered(it).assert().describedAs(it.toString()).isEqualTo(DatasetRead.Refused) }
        listOf(
            AccessPredicate.AnyOf(listOf(own, regional)),
            AccessPredicate.Not(AccessPredicate.AllOf(listOf(own, regional))),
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
        together(own, AccessPredicate.Not(own)).assert().isEqualTo(whole)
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
