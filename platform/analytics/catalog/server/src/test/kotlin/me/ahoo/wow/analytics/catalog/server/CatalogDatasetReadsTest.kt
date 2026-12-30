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
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.ColumnAction
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import java.io.IOException

/** What a caller may know of a dataset for its rows' actions: what a query of the dataset would let it know. */
class CatalogDatasetReadsTest {
    /** Reaches its whole tenant: the default visibility shows it a dataset without an owner column. */
    private val caller = Caller.of(tenantId = "t1", subject = "mary", tenantLevel = true)
    private val name = DatasetName.of("shop", "invoices")
    private val dataset = QueryDataset.of(name) {
        tenant("tenant_id")
        field("tenant_id") {}
        field("member") {}
        field("total") {}
    }
    private val asked = mutableListOf<String>()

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
        reads().read().assert().isEqualTo(DatasetRead.Readable())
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

    @Test
    fun `a dataset the caller does not see is refused, by the default rule or by the application's`() {
        // The default rule holds this caller to the rows it owns, and the dataset has no owner column.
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
        policy(DatasetPolicyDecision.of(minGroupCount = 1)).assert().isEqualTo(DatasetRead.Readable())
    }

    @Test
    fun `a column whose value the policy hides in any way is denied, and one it names in vain refuses the dataset`() {
        val hidden = listOf(ColumnAction.MASK, ColumnAction.REDACT, ColumnAction.DENY)
        hidden.forEach { action ->
            policy(DatasetPolicyDecision.of(columnActions = mapOf("member" to action, "total" to ColumnAction.ALLOW)))
                .assert().describedAs(action.name).isEqualTo(DatasetRead.Readable(setOf("member")))
            policy(DatasetPolicyDecision.of(columnActions = mapOf("member_id" to action)))
                .assert().describedAs(action.name).isEqualTo(DatasetRead.Refused)
        }
        // A column that is allowed hides nothing, there or not.
        policy(DatasetPolicyDecision.of(columnActions = mapOf("member_id" to ColumnAction.ALLOW)))
            .assert().isEqualTo(DatasetRead.Readable())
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
}
