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

package me.ahoo.wow.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetBuilder
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelProfile
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.boundSchemaFixture
import me.ahoo.wow.query.schema.objectFixture
import me.ahoo.wow.query.schema.scalarFixture
import org.junit.jupiter.api.Test

/** What ends the order of a list and an offset page, stated once for every backend: the model's unique key. */
class TieBreakersTest {
    private fun schema(model: QueryModel, profile: QueryModelProfile?, vararg fields: String): QueryModelSchema =
        boundSchemaFixture(
            objectFixture(*fields.map { it to scalarFixture() }.toTypedArray()),
            model = model,
            profile = profile,
        )

    private fun dataset(block: QueryDatasetBuilder.() -> Unit): QueryModelSchema {
        val dataset = QueryDataset.of(AggregateType("shop", "sales")) {
            block()
            listOf("tenant", "id", "city").forEach { field(it) { types(QueryValueType.STRING) } }
        }
        return schema(QueryModel.DATASET, dataset.profile, "tenant", "id", "city")
    }

    private val sales = dataset {
        tenant("tenant")
        identity("id")
    }

    private fun by(vararg fields: Pair<String, Sort.Direction>) =
        fields.map { (path, direction) -> Sort(QueryField(path), direction) }

    private fun QueryModelSchema.list(sort: List<Sort>, filter: FilterExpression = MatchAllFilter) =
        QueryAdmission.Trusted.list(ListQuery(filter, sort = sort), this)

    /** The tie-breakers as `path DIRECTION`, each at the path this fixture's store sorts by it, under `native`. */
    private fun AdmittedQuery<*>.ties() = tieBreakers.map { "${it.field.path} ${it.direction}" }

    @Test
    fun `a dataset's order ends with the tenant and the identity, in the direction of the last field`() {
        sales.list(emptyList()).ties().assert().containsExactly("native.tenant ASC", "native.id ASC")
        sales.list(by("city" to Sort.Direction.DESC)).ties().assert()
            .containsExactly("native.tenant DESC", "native.id DESC")
        sales.list(by("id" to Sort.Direction.DESC, "city" to Sort.Direction.ASC)).ties().assert()
            .containsExactly("native.tenant ASC")
        sales.list(by("tenant" to Sort.Direction.DESC)).ties().assert().containsExactly("native.id DESC")
        sales.list(by("tenant" to Sort.Direction.DESC, "id" to Sort.Direction.ASC)).ties().assert().isEmpty()
    }

    @Test
    fun `a pinned tenant orders nothing, so the identity alone ends the order`() {
        sales.list(by("city" to Sort.Direction.DESC), TenantIdFilter("t1")).ties().assert()
            .containsExactly("native.id DESC")
        QueryAdmission.Trusted.paged(PagedQuery(TenantIdFilter("t1")), sales).ties().assert()
            .containsExactly("native.id ASC")
    }

    @Test
    fun `the tie-breakers are no part of the caller's sort, so the longest sort is admitted and ends with the key`() {
        val fields = (1..Sort.MAX_FIELDS).map { "f$it" }
        val dataset = QueryDataset.of(AggregateType("shop", "wide")) {
            tenant("tenant")
            identity("id")
            (fields + listOf("tenant", "id")).forEach {
                field(it) { types(QueryValueType.STRING) }
            }
        }
        val wide = schema(QueryModel.DATASET, dataset.profile, "tenant", "id", *fields.toTypedArray())
        val sort = by(*fields.map { it to Sort.Direction.ASC }.toTypedArray())
        val admitted = wide.list(sort)
        admitted.query.sort.assert().isEqualTo(sort)
        admitted.ties().assert().containsExactly("native.tenant ASC", "native.id ASC")
    }

    @Test
    fun `each model's key is its own, none without an identity`() {
        schema(QueryModel.SNAPSHOT, QueryModelProfile.of(QueryModel.SNAPSHOT), "tenantId", "aggregateId")
            .list(emptyList()).ties().assert().containsExactly("native.tenantId ASC", "native.aggregateId ASC")
        schema(QueryModel.EVENTS, QueryModelProfile.of(QueryModel.EVENTS), "tenantId", "aggregateId", "version")
            .list(emptyList()).ties().assert()
            .containsExactly("native.tenantId ASC", "native.aggregateId ASC", "native.version ASC")
        dataset {
            tenantless()
            identity("id")
        }.list(emptyList()).ties().assert().containsExactly("native.id ASC")
        dataset { tenant("tenant") }.list(emptyList()).ties().assert().isEmpty()
        schema(QueryModel("custom"), null, "id", "tenantId").let { custom ->
            custom.list(emptyList()).ties().assert().isEmpty()
            custom.list(emptyList(), TenantIdFilter("t1")).ties().assert().isEmpty()
        }
    }

    @Test
    fun `a key field the store cannot sort by ends no order, of a list or of a metric's ties`() {
        val unsortable = boundSchemaFixture(
            objectFixture("tenantId" to scalarFixture(), "aggregateId" to scalarFixture()),
            fieldCapabilities = setOf(QueryCapability.PRESENCE),
        )
        unsortable.list(emptyList()).ties().assert().isEmpty()
        unsortable.list(emptyList()).aggregationTieKey.assert().isEmpty()
    }

    @Test
    fun `a single record's order ends with the key, a cursor's sort holds it already, and no other query has one`() {
        QueryAdmission.Trusted.single(SingleQuery(MatchAllFilter), sales).ties().assert()
            .containsExactly("native.tenant ASC", "native.id ASC")
        val cursor = QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter), sales)
        cursor.query.sort.map { it.field.path }.assert().containsExactly("tenant", "id")
        cursor.ties().assert().isEmpty()
        QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), sales).ties().assert().isEmpty()
        val count = AggregationQuery(metrics = listOf(AggregationMetric.Count("n")))
        QueryAdmission.Trusted.aggregate(count, sales).ties().assert().isEmpty()
    }

    @Test
    fun `a dataset's metric ties are ordered by the identity, then the tenant`() {
        val any = AggregationQuery(metrics = listOf(AggregationMetric.Any(QueryField("city"), "any")))
        QueryAdmission.Trusted.aggregate(any, sales).aggregationTieKey.map { it.path }.assert()
            .containsExactly("native.id", "native.tenant")
    }
}
