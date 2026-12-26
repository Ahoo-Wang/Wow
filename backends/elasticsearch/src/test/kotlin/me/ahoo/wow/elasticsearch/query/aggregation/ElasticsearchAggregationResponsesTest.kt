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

package me.ahoo.wow.elasticsearch.query.aggregation

import co.elastic.clients.elasticsearch._types.aggregations.Aggregate
import co.elastic.clients.elasticsearch._types.aggregations.DoubleTermsAggregate
import co.elastic.clients.elasticsearch._types.aggregations.DoubleTermsBucket
import co.elastic.clients.elasticsearch._types.aggregations.LongTermsAggregate
import co.elastic.clients.elasticsearch._types.aggregations.LongTermsBucket
import co.elastic.clients.elasticsearch._types.aggregations.TopHitsAggregate
import co.elastic.clients.elasticsearch._types.aggregations.UnmappedTermsAggregate
import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.elasticsearch.core.search.HitsMetadata
import co.elastic.clients.json.JsonData
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** Unit coverage for Elasticsearch ANY metric decoding across date, integer, boolean and double fields (#8015). */
internal class ElasticsearchAggregationResponsesTest {
    @Test
    fun `root ANY decodes a date doc value as epoch milliseconds`() {
        val hit = Hit.of<JsonData> { h ->
            h.index("orders")
                .id("a")
                .fields("createdAt", JsonData.of(listOf("1700000000123")))
        }
        val topHits = Aggregate.of { agg ->
            agg.topHits(TopHitsAggregate.of { top -> top.hits(HitsMetadata.of { meta -> meta.hits(listOf(hit)) }) })
        }
        val metric = ElasticsearchAggregationMetric.Any(
            alias = "anyDate",
            field = "createdAt",
            tieKey = listOf("aggregateId", "tenantId"),
            epochMillis = true,
        )
        metric.value(1L, mapOf("anyDate" to topHits)).assert().isEqualTo(1_700_000_000_123L)
    }

    @Test
    fun `element-scoped ANY decodes long and boolean lterms buckets`() {
        val longAgg = longTerms(LongTermsBucket.of { it.key(42L).docCount(1L) })
        ElasticsearchAggregationMetric.Any("anyLong", "lines.qty")
            .value(1L, mapOf("anyLong" to longAgg)).assert().isEqualTo(42L)

        val boolAgg = longTerms(LongTermsBucket.of { it.key(1L).keyAsString("true").docCount(1L) })
        ElasticsearchAggregationMetric.Any("anyBool", "lines.active")
            .value(1L, mapOf("anyBool" to boolAgg)).assert().isEqualTo(true)
    }

    @Test
    fun `element-scoped ANY decodes double and unmapped terms buckets`() {
        val doubleAgg = Aggregate.of { agg ->
            agg.dterms(
                DoubleTermsAggregate.of { terms ->
                    terms.docCountErrorUpperBound(0L)
                        .sumOtherDocCount(0L)
                        .buckets { b -> b.array(listOf(DoubleTermsBucket.of { it.key(19.95).docCount(1L) })) }
                },
            )
        }
        ElasticsearchAggregationMetric.Any("anyDouble", "lines.price")
            .value(1L, mapOf("anyDouble" to doubleAgg)).assert().isEqualTo(19.95)

        val unmappedAgg = Aggregate.of { agg ->
            agg.umterms(
                UnmappedTermsAggregate.of {
                    it.docCountErrorUpperBound(0L).sumOtherDocCount(0L).buckets { b -> b.array(emptyList()) }
                },
            )
        }
        ElasticsearchAggregationMetric.Any("anyMissing", "lines.missing")
            .value(1L, mapOf("anyMissing" to unmappedAgg)).assert().isNull()
    }

    @Test
    fun `nativeValue canonicalizes negative zero doubles to positive zero`() {
        val value = co.elastic.clients.elasticsearch._types.FieldValue.of(-0.0).nativeValue() as Double
        java.lang.Double.doubleToRawLongBits(value).assert().isEqualTo(0L)
        val nonZero = co.elastic.clients.elasticsearch._types.FieldValue.of(-3.5).nativeValue() as Double
        nonZero.assert().isEqualTo(-3.5)
    }

    private fun longTerms(bucket: LongTermsBucket): Aggregate = Aggregate.of { agg ->
        agg.lterms(
            LongTermsAggregate.of { terms ->
                terms.docCountErrorUpperBound(0L)
                    .sumOtherDocCount(0L)
                    .buckets { b -> b.array(listOf(bucket)) }
            },
        )
    }
}
