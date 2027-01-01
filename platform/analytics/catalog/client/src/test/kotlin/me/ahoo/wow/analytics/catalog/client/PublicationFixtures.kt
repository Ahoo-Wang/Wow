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

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.QueryFieldDeclarationBuilder
import me.ahoo.wow.query.schema.QuerySemanticType
import me.ahoo.wow.spi.json.WowJson

/** The dataset of [publication], throwing what withheld it. */
internal fun toQueryDataset(publication: Publication): QueryDataset =
    when (val decoded = PublicationCodec.decode(publication)) {
        is DecodedPublication.Servable -> decoded.dataset
        is DecodedPublication.Withheld -> throw decoded.cause
    }

/** What a node makes of the publication [json], read as it reads one. */
internal fun decodeJson(json: String): DecodedPublication =
    PublicationCodec.decode(WowJson.mapper.readValue(json, Publication::class.java))

/** A publication of a tenantless dataset with [fields] and [metrics]. */
internal fun publicationOf(
    fields: Map<String, PublicationField>,
    metrics: List<PublicationMetric> = emptyList(),
): Publication = Publication(
    name = "shop.sample",
    context = "shop",
    dataset = "sample",
    schema = PublicationSchema(fields),
    scope = PublicationScope(tenantless = true),
    metrics = metrics,
)

/** The semantic type a publication's field of [semantic] gets. */
internal fun toQuerySemanticType(semantic: PublicationSemantic?): QuerySemanticType? {
    val dataset = toQueryDataset(publicationOf(mapOf("value" to PublicationField(semantic = semantic))))
    val declared = dataset.declaration.fields.getValue(QueryField("value")).semanticType
    return (declared as? DeclarationValue.Set)?.value
}

/** The semantic type [block] declares, to compare with [toQuerySemanticType]. */
internal fun semanticTypeOf(block: QueryFieldDeclarationBuilder.() -> Unit): QuerySemanticType? =
    (QueryFieldDeclarationBuilder().apply(block).build().semanticType as? DeclarationValue.Set)?.value

/** The aggregation a publication's KPI [this] gets, or null when it is left out or withholds the publication. */
internal fun PublicationMetric.toAggregationMetric(): AggregationMetric? {
    val fields = listOf("amount", "status", "buyer_id").associateWith { PublicationField() }
    val decoded = PublicationCodec.decode(publicationOf(fields, listOf(this)))
    return (decoded as? DecodedPublication.Servable)?.dataset?.metrics?.singleOrNull()?.metric
}

/** The publication of [version] of the dataset `shop.[name]`, a tenant's, titled by both. */
internal fun shopPublication(
    name: String = "orders",
    version: Int = 1,
    status: String = STATUS_PUBLISHED,
): Publication = Publication(
    name = "shop.$name",
    context = "shop",
    dataset = name,
    title = "$name v$version",
    schema = PublicationSchema(mapOf("tenant_id" to PublicationField(), "amount" to PublicationField())),
    scope = PublicationScope(tenant = "tenant_id"),
    storage = PublicationStorage(backend = "clickhouse", table = "wow_datasets.ds_shop_v$version"),
    catalogVersion = version,
    status = status,
    updatedAt = version * 1_000L,
)
