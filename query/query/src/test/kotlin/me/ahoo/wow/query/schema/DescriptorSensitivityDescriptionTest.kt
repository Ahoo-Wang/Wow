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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.descriptor.SensitivityDescriptor
import me.ahoo.wow.query.resolve.AggregationResolution
import me.ahoo.wow.query.resolve.QueryResolver
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant

class DescriptorSensitivityDescriptionTest {
    @Test
    fun `dynamic map values publish sensitivity like static fields including inherited map protection`() = runTest {
        val sensitiveValue = QueryValueSchema(
            QueryValueKind.SCALAR,
            valueTypes = setOf(QueryValueType.STRING),
            nullable = false,
            maskRule = MaskRule(SensitivityLevel.DISPLAY, QueryMask.Keep.of(prefix = 1, suffix = 2)),
        )
        val confidentialValue = QueryValueSchema(
            QueryValueKind.SCALAR,
            valueTypes = setOf(QueryValueType.STRING),
            nullable = false,
            maskRule = MaskRule(SensitivityLevel.CONFIDENTIAL),
        )
        val mapSchema = boundSchemaFixture(
            objectFixture(
                "state" to objectFixture(
                    "attrs" to mapFixture(sensitiveValue),
                    "secrets" to mapFixture(confidentialValue),
                    "plain" to mapFixture(scalarFixture()),
                ),
            ),
        )

        val off = mapSchema.withSensitivity(QuerySensitivityPolicy.of(displayComparable = true))
            .describe(QueryBudget.HTTP_DEFAULT, 100)
        val offByPattern = off.dynamic.associateBy { it.pattern }
        offByPattern.getValue("state.attrs.{key}").sensitivity.assert()
            .isEqualTo(SensitivityDescriptor(SensitivityLevel.DISPLAY, true, false, false, "keep"))
        offByPattern.getValue("state.secrets.{key}").sensitivity.assert()
            .isEqualTo(SensitivityDescriptor(SensitivityLevel.CONFIDENTIAL, false, false, false, "full"))
        offByPattern.getValue("state.plain.{key}").sensitivity.assert().isNull()

        val on = mapSchema.withSensitivity(
            QuerySensitivityPolicy.of(displayComparable = true, displayAggregationFilterable = true),
        ).describe(QueryBudget.HTTP_DEFAULT, 100)
        val onByPattern = on.dynamic.associateBy { it.pattern }
        onByPattern.getValue("state.attrs.{key}").sensitivity.assert()
            .isEqualTo(SensitivityDescriptor(SensitivityLevel.DISPLAY, true, true, false, "keep"))
        onByPattern.getValue("state.secrets.{key}").sensitivity!!.aggregationFilterable.assert().isFalse()
        on.version.assert().isNotEqualTo(off.version)
    }

    @Test
    fun `manifest x-wow-sensitive on a map propagates sensitivity to dynamic pattern entries`() = runTest {
        val manifest = ManifestFixtures.stateManifest(
            mapOf(
                "secrets" to mapOf(
                    "type" to "object",
                    "x-wow-sensitive" to mapOf("level" to "display"),
                    "x-wow-mask" to mapOf("keepPrefix" to 1, "keepSuffix" to 2),
                    "additionalProperties" to mapOf("type" to "string"),
                ),
            ),
        )
        val manifestSchema = ManifestFixtures.schemaOf(
            ManifestQuerySchemaSource(manifest),
            QuerySensitivityPolicy.of(displayComparable = true, displayAggregationFilterable = true),
        )
        manifestSchema.describe(QueryBudget.HTTP_DEFAULT, 100)
            .dynamic.single { it.pattern == "state.secrets.{key}" }
            .sensitivity.assert().isEqualTo(
                SensitivityDescriptor(
                    SensitivityLevel.DISPLAY,
                    comparable = true,
                    aggregationFilterable = true,
                    aggregatable = false,
                    mask = "keep",
                ),
            )
    }

    @Test
    fun `displayAggregationFilterable distinguishes DISPLAY descriptor while keeping CONFIDENTIAL false`() {
        val protected = boundSchemaFixture(
            objectFixture(
                "state" to objectFixture(
                    "phone" to QueryValueSchema(
                        QueryValueKind.SCALAR,
                        valueTypes = setOf(QueryValueType.STRING),
                        maskRule = MaskRule(SensitivityLevel.DISPLAY),
                    ),
                    "secret" to QueryValueSchema(
                        QueryValueKind.SCALAR,
                        valueTypes = setOf(QueryValueType.STRING),
                        maskRule = MaskRule(SensitivityLevel.CONFIDENTIAL),
                    ),
                ),
            ),
        )

        val off = protected.withSensitivity(QuerySensitivityPolicy.of(displayComparable = true))
            .describe(QueryBudget.HTTP_DEFAULT, 100)
        val on = protected.withSensitivity(
            QuerySensitivityPolicy.of(displayComparable = true, displayAggregationFilterable = true),
        ).describe(QueryBudget.HTTP_DEFAULT, 100)

        off.fields.single { it.path == "state.phone" }.sensitivity.assert().isEqualTo(
            SensitivityDescriptor(
                SensitivityLevel.DISPLAY,
                comparable = true,
                aggregationFilterable = false,
                aggregatable = false,
                mask = "full",
            ),
        )
        on.fields.single { it.path == "state.phone" }.sensitivity.assert().isEqualTo(
            SensitivityDescriptor(
                SensitivityLevel.DISPLAY,
                comparable = true,
                aggregationFilterable = true,
                aggregatable = false,
                mask = "full",
            ),
        )
        on.fields.single { it.path == "state.secret" }.sensitivity.assert().isEqualTo(
            SensitivityDescriptor(
                SensitivityLevel.CONFIDENTIAL,
                comparable = false,
                aggregationFilterable = false,
                aggregatable = false,
                mask = "full",
            ),
        )
        on.version.assert().isNotEqualTo(off.version)
    }

    @Test
    fun `admission refuses a doubly nested element field in the outer element scope matching exact descriptor scope`() {
        val nested = boundSchemaFixture(
            objectFixture(
                "state" to objectFixture(
                    "orders" to arrayFixture(
                        objectFixture(
                            "lines" to arrayFixture(
                                objectFixture("sku" to scalarFixture()),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val descriptor = nested.describe(QueryBudget.HTTP_DEFAULT, 100)
        descriptor.fields.single { it.path == "state.orders.lines.sku" }.scope.assert().isEqualTo("state.orders.lines")

        val error = assertThrows<QuerySchemaValidationException> {
            AggregationResolution(QueryResolver(nested, Instant.EPOCH), Instant.EPOCH).aggregate(
                AggregationQuery(
                    elements = listOf(AggregationElement(QueryField("state.orders"))),
                    groupBy = listOf(AggregationGroup.Terms(QueryField("lines.sku"), "sku")),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
            )
        }
        error.violations.first().code.assert().isEqualTo(QueryErrorCodes.ELEMENT_SCOPE_REQUIRED)

        AggregationResolution(QueryResolver(nested, Instant.EPOCH), Instant.EPOCH).aggregate(
            AggregationQuery(
                elements = listOf(
                    AggregationElement(QueryField("state.orders")),
                    AggregationElement(QueryField("lines")),
                ),
                groupBy = listOf(AggregationGroup.Terms(QueryField("sku"), "sku")),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        )
    }

    private fun QueryModelSchema.withSensitivity(sensitivity: QuerySensitivityPolicy) = QueryModelSchema(
        model,
        capabilities,
        LogicalQuerySchema(definition.root, sensitivity),
        bindings,
    )
}
