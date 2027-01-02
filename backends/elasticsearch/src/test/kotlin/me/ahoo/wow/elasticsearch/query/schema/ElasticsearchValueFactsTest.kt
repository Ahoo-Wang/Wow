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

package me.ahoo.wow.elasticsearch.query.schema

import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.array
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.bind
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.logical
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.objectValue
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.scalar
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.descriptor.ConstraintDescriptor
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.IntegerWidth
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/** Unit tests for Elasticsearch numeric rounding (32-bit vs wide integers/decimals) and `skipsOverlong` facts. */
class ElasticsearchValueFactsTest {
    @Test
    fun `int32 fields declare double on sum and avg while int64 and decimals declare double on sum, avg, min and max`() {
        val logical = logical(
            "count32" to QueryValueSchema(
                QueryValueKind.SCALAR,
                valueTypes = setOf(QueryValueType.INTEGER),
                integerWidth = IntegerWidth.INT32,
            ),
            "mappedInt32" to QueryValueSchema(
                QueryValueKind.SCALAR,
                valueTypes = setOf(QueryValueType.INTEGER),
                integerWidth = IntegerWidth.INT64,
            ),
            "count64" to QueryValueSchema(
                QueryValueKind.SCALAR,
                valueTypes = setOf(QueryValueType.INTEGER),
                integerWidth = IntegerWidth.INT64,
            ),
            "amount" to scalar(QueryValueType.DECIMAL),
            "name" to scalar(QueryValueType.STRING),
            "status" to QueryValueSchema(
                QueryValueKind.SCALAR,
                valueTypes = setOf(QueryValueType.STRING),
                enumValues = listOf("NEW", "PAID").map { WowJson.mapper.valueToTree(it) },
            ),
            "uncapped" to scalar(QueryValueType.STRING),
        )
        val mapping = TypeMapping.of { m ->
            m.properties("count32") { p -> p.long_ { it } }
                .properties("mappedInt32") { p -> p.integer { it } }
                .properties("count64") { p -> p.long_ { it } }
                .properties("amount") { p -> p.double_ { it } }
                .properties("name") { p -> p.keyword { it.ignoreAbove(UNCAPPED_IGNORE_ABOVE) } }
                .properties("status") { p -> p.keyword { it.ignoreAbove(UNCAPPED_IGNORE_ABOVE) } }
                .properties("uncapped") { p -> p.keyword { it } }
        }
        val schema = bind(logical, mapping)

        val expectedInt32Double = mapOf(
            AggregationFunction.SUM to NumericArithmetic.DOUBLE,
            AggregationFunction.AVG to NumericArithmetic.DOUBLE,
        )
        schema.field(QueryField("count32"))?.rounding.assert().isEqualTo(expectedInt32Double)
        schema.field(QueryField("mappedInt32"))?.rounding.assert().isEqualTo(expectedInt32Double)
        val expectedDouble = mapOf(
            AggregationFunction.SUM to NumericArithmetic.DOUBLE,
            AggregationFunction.AVG to NumericArithmetic.DOUBLE,
            AggregationFunction.MIN to NumericArithmetic.DOUBLE,
            AggregationFunction.MAX to NumericArithmetic.DOUBLE,
        )
        schema.field(QueryField("count64"))?.rounding.assert().isEqualTo(expectedDouble)
        schema.field(QueryField("amount"))?.rounding.assert().isEqualTo(expectedDouble)

        schema.field(QueryField("name"))?.skipsOverlong.assert().isTrue()
        schema.field(QueryField("status"))?.skipsOverlong.assert().isFalse()
        schema.field(QueryField("uncapped"))?.skipsOverlong.assert().isFalse()
        schema.storage.omitsComputedOverflow.assert().isTrue()
    }

    @Test
    fun `flattened maps and named flattened descendants inherit ignore_above for overlong-keyword-skipped`() {
        val shortEnum = QueryValueSchema(
            QueryValueKind.SCALAR,
            valueTypes = setOf(QueryValueType.STRING),
            enumValues = listOf("RED", "BLUE").map { WowJson.mapper.valueToTree(it) },
        )
        val overlongEnum = QueryValueSchema(
            QueryValueKind.SCALAR,
            valueTypes = setOf(QueryValueType.STRING),
            enumValues = listOf("SHORT", "X".repeat(UNCAPPED_IGNORE_ABOVE + 1))
                .map { WowJson.mapper.valueToTree(it) },
        )
        val logical = logical(
            "labels" to objectValue(additional = scalar(QueryValueType.STRING)),
            "uncappedLabels" to objectValue(additional = scalar(QueryValueType.STRING)),
            "enumTags" to objectValue(additional = array(shortEnum)),
            "overlongEnumTags" to objectValue(additional = array(overlongEnum)),
            "meta" to objectValue(properties = mapOf("tag" to scalar(QueryValueType.STRING))),
            "uncappedMeta" to objectValue(properties = mapOf("tag" to scalar(QueryValueType.STRING))),
        )
        val mapping = TypeMapping.of { m ->
            m.properties("labels") { p -> p.flattened { it.ignoreAbove(UNCAPPED_IGNORE_ABOVE) } }
                .properties("uncappedLabels") { p -> p.flattened { it } }
                .properties("enumTags") { p -> p.flattened { it.ignoreAbove(UNCAPPED_IGNORE_ABOVE) } }
                .properties("overlongEnumTags") { p -> p.flattened { it.ignoreAbove(UNCAPPED_IGNORE_ABOVE) } }
                .properties("meta") { p -> p.flattened { it.ignoreAbove(UNCAPPED_IGNORE_ABOVE) } }
                .properties("uncappedMeta") { p -> p.flattened { it } }
        }
        val schema = bind(logical, mapping)
        val type = AggregateType("test", "order")
        val descriptor = runBlocking {
            DefaultQueryGateway(
                QueryModelRef.Snapshot(type),
                InMemoryQueryStorage().binding(type).backend,
                FixedQueryModelSchemaProvider(schema),
            ).describe(QueryEntry.IN_PROCESS, QueryCaller.IN_PROCESS)
        }
        val skipped = descriptor.constraints
            .single { it.type == ConstraintDescriptor.OVERLONG_KEYWORD_SKIPPED }
            .fields

        skipped.assert().containsExactly("labels.{key}", "meta.tag", "overlongEnumTags.{key}")
        schema.field(QueryField("meta.tag"))?.skipsOverlong.assert().isTrue()
        schema.field(QueryField("uncappedMeta.tag"))?.skipsOverlong.assert().isFalse()
    }
}
