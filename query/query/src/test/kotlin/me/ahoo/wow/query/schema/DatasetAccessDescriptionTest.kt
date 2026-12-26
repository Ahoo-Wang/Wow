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

package me.ahoo.wow.query.schema

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DatasetQueryModelProfile
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.descriptor.DatasetAccessDescriptor
import org.junit.jupiter.api.Test

/** What the descriptor of a dataset says of who sees which of its rows and columns. */
class DatasetAccessDescriptionTest {
    @Test
    fun `a dataset with governed access sources is described as scoped while reference-only stays unscoped`() {
        val primary = QueryDatasetAccessSource.of(
            alias = "o",
            aggregate = AggregateType("shop", "order"),
            role = DatasetAccessSourceRole.PRIMARY,
            mode = DatasetJoinAccessMode.RESTRICT,
            accessColumnPrefix = "__access_o_",
            rawAccessColumn = "__access_o__raw",
        )
        val masked = QueryDatasetAccessSource.of(
            alias = "c",
            aggregate = AggregateType("crm", "customer"),
            role = DatasetAccessSourceRole.LEFT,
            mode = DatasetJoinAccessMode.MASK_COLUMNS,
            accessColumnPrefix = "__access_c_",
            rawAccessColumn = "__access_c__raw",
        )
        val refOnly = QueryDatasetAccessSource.of(
            alias = "r",
            aggregate = AggregateType("ref", "country"),
            role = DatasetAccessSourceRole.LEFT,
            mode = DatasetJoinAccessMode.REFERENCE_ONLY,
        )

        describeDataset(listOf(primary)).access.assert().isEqualTo(DatasetAccessDescriptor(scoped = true))
        describeDataset(listOf(masked), withSensitive = true).access.assert()
            .isEqualTo(DatasetAccessDescriptor(scoped = true, maskedColumns = listOf("secret")))
        describeDataset(listOf(refOnly)).access.assert().isNull()
    }

    private fun describeDataset(
        sources: List<QueryDatasetAccessSource>,
        withSensitive: Boolean = false,
    ) = QueryDataset.of(DatasetName.of("bi", "orders")) {
        tenant("tenant_id")
        identity("id")
        sources.forEach(::accessSource)
        field("tenant_id") { types(QueryValueType.STRING) }
        field("id") { types(QueryValueType.STRING) }
        if (withSensitive) {
            field("secret") { types(QueryValueType.STRING) }
        }
    }.let { ds ->
        val plainRoot = objectFixture(
            *buildList {
                add("tenant_id" to scalarFixture())
                add("id" to scalarFixture())
                if (withSensitive) add("secret" to scalarFixture())
            }.toTypedArray(),
        )
        val root = if (!withSensitive) {
            plainRoot
        } else {
            objectFixture(
                "tenant_id" to scalarFixture(),
                "id" to scalarFixture(),
                "secret" to QueryValueSchema(
                    QueryValueKind.SCALAR,
                    valueTypes = setOf(QueryValueType.STRING),
                    nullable = false,
                    maskRule = MaskRule(SensitivityLevel.DISPLAY),
                ),
            )
        }
        val base = boundSchemaFixture(plainRoot, model = QueryModel.DATASET)
        QueryModelSchema(
            base.model,
            base.capabilities,
            LogicalQuerySchema(root),
            base.bindings,
            profile = DatasetQueryModelProfile(ds),
        ).describe(QueryBudget.HTTP_DEFAULT, 100)
    }
}
