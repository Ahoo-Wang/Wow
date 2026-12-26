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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.DatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.query.schema.QueryFieldDeclaration
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaSource
import me.ahoo.wow.query.schema.QuerySchemaSourcePriority
import me.ahoo.wow.query.schema.QuerySensitivityPolicy
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * Verifies static sensitivity and dynamic Layer 3 policy composition:
 * - Dynamic [ColumnAction.MASK] is unconditionally non-comparable even when `display-comparable` is enabled, while
 *   preserving declared and bean static mask shapes.
 * - Registering a [DatasetPolicyResolver] preserves static [SensitivityLevel.CONFIDENTIAL] masks across top-level,
 *   nested, and bean-declared columns (and preserves descriptor `ETag` under `ALLOW`), turning them to `null` only
 *   under explicit [ColumnAction.REDACT] and omitting them under [ColumnAction.DENY].
 */
class DatasetPolicyStaticMaskTest {
    private val name = AggregateType("crm", "customers")
    private val ann = QueryCaller.of(Caller.of(subject = "ann", tenantId = "t1", tenantLevel = true))

    private val dataset = QueryDataset.of(name) {
        tenant("tenant_id")
        identity("id")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("customers"))
        listOf("tenant_id", "id", "phone", "ssn", "bean_phone", "bean_ssn").forEach {
            field(it) { types(QueryValueType.STRING) }
        }
        field("profile") {
            property("ssn") { types(QueryValueType.STRING) }
        }
        sensitive("phone", SensitivityLevel.DISPLAY, QueryMask.Keep.of(suffix = 4))
        sensitive("ssn", SensitivityLevel.CONFIDENTIAL, QueryMask.FULL)
    }

    private val beanMasks = QuerySchemaDeclaration(
        mapOf(
            QueryField("bean_phone") to QueryFieldDeclaration(
                valueTypes = DeclarationValue.Set(setOf(QueryValueType.STRING)),
                maskRule = DeclarationValue.Set(MaskRule(SensitivityLevel.DISPLAY, QueryMask.Keep.of(suffix = 4))),
            ),
            QueryField("bean_ssn") to QueryFieldDeclaration(
                valueTypes = DeclarationValue.Set(setOf(QueryValueType.STRING)),
                maskRule = DeclarationValue.Set(MaskRule(SensitivityLevel.CONFIDENTIAL, QueryMask.FULL)),
            ),
            QueryField("profile") to QueryFieldDeclaration(
                properties = DeclarationValue.Set(
                    mapOf(
                        "ssn" to QueryFieldDeclaration(
                            valueTypes = DeclarationValue.Set(setOf(QueryValueType.STRING)),
                            maskRule = DeclarationValue.Set(MaskRule(SensitivityLevel.CONFIDENTIAL, QueryMask.FULL)),
                        ),
                    ),
                ),
            ),
            QueryField("contact") to QueryFieldDeclaration(
                alternatives = DeclarationValue.Set(
                    listOf(
                        QueryFieldDeclaration(
                            valueTypes = DeclarationValue.Set(setOf(QueryValueType.STRING)),
                            maskRule = DeclarationValue.Set(
                                MaskRule(SensitivityLevel.DISPLAY, QueryMask.Keep.of(suffix = 4)),
                            ),
                        ),
                        QueryFieldDeclaration(valueTypes = DeclarationValue.Set(setOf(QueryValueType.INTEGER))),
                    ),
                ),
            ),
        ),
    )

    private fun beanSource(declaration: QuerySchemaDeclaration): QuerySchemaSource = object : QuerySchemaSource {
        override val priority: Int = QuerySchemaSourcePriority.BEAN
        override suspend fun load(context: QuerySchemaContext): List<QuerySchemaDeclaration> =
            if (context.aggregateType == name && context.model == QueryModel.DATASET) {
                listOf(declaration)
            } else {
                emptyList()
            }
    }

    private fun gateway(
        resolver: DatasetPolicyResolver? = null,
        displayComparable: Boolean = false,
    ): DatasetQueryGateway {
        val storage = InMemoryDatasetStorage().apply {
            val row1 = """{"tenant_id":"t1","id":"c1","phone":"13800138000","ssn":"123-45-6789",""" +
                """"bean_phone":"13900139000","bean_ssn":"987-65-4321","profile":{"ssn":"555-66-7777"},""" +
                """"contact":"13700137000"}"""
            val row2 = """{"tenant_id":"t1","id":"c2","phone":"13800138000","ssn":"123-45-6789",""" +
                """"bean_phone":"13900139000","bean_ssn":"987-65-4321","profile":{"ssn":"555-66-7777"},""" +
                """"contact":42}"""
            put("customers", listOf(row1, row2).map { WowJson.mapper.readTree(it) as ObjectNode })
        }
        return QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset)), storage)
            .schemaSources(listOf(beanSource(beanMasks)))
            .sensitivity(QuerySensitivityPolicy(displayComparable = displayComparable))
            .apply { resolver?.let { datasetPolicyResolvers(listOf(it)) } }
            .build().datasets[name]!!
    }

    @Test
    fun `dynamic MASK refuses comparisons on DISPLAY columns even under display-comparable while keeping mask shape`():
        Unit = runTest {
        val gw = gateway(
            resolver = DatasetPolicyResolver { _, _, _ ->
                DatasetPolicyDecision.of(
                    columnActions = mapOf(
                        "phone" to ColumnAction.MASK,
                        "bean_phone" to ColumnAction.MASK,
                        "contact" to ColumnAction.MASK,
                    ),
                )
            },
            displayComparable = true,
        )
        listOf("phone", "bean_phone", "contact").forEach { col ->
            val field = QueryField(col)
            assertThrows<ReadDeniedException>("startsWith $col") {
                gw.list(ListQuery(StartsWithFilter(field, "13")), ann).toList()
            }
            assertThrows<ReadDeniedException>("equal $col") {
                gw.list(ListQuery(EqualFilter(field, "13800138000")), ann).toList()
            }
            assertThrows<ReadDeniedException>("sort $col") {
                gw.list(ListQuery(MatchAllFilter, sort = listOf(Sort(field, Sort.Direction.ASC))), ann).toList()
            }
        }
        val rows = gw.list(ListQuery(MatchAllFilter), ann).toList().associateBy { it["id"].asString() }
        rows.getValue("c1")["phone"].asString().assert().isEqualTo("*******8000")
        rows.getValue("c1")["bean_phone"].asString().assert().isEqualTo("*******9000")
        // Union with a statically masked string alternative keeps its static shape on strings and nulls non-strings.
        rows.getValue("c1")["contact"].asString().assert().isEqualTo("*******7000")
        rows.getValue("c2")["contact"].isNull.assert().isTrue()
    }

    private fun confidentialGateway(action: ColumnAction): DatasetQueryGateway = gateway(
        resolver = DatasetPolicyResolver { _, _, _ ->
            DatasetPolicyDecision.of(
                columnActions = mapOf(
                    "ssn" to action,
                    "profile.ssn" to action,
                    "bean_ssn" to action,
                ),
            )
        },
    )

    @Test
    fun `CONFIDENTIAL columns keep their static mask under ALLOW and MASK and preserve descriptor ETag under ALLOW`() =
        runTest {
            val noResolver = gateway(resolver = null)
            val allowResolver = gateway(resolver = DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.ALLOW })
            val explicitAllow = confidentialGateway(ColumnAction.ALLOW)
            val dynamicMask = confidentialGateway(ColumnAction.MASK)

            // No resolver, resolver ALLOW, action ALLOW, and action MASK all return the exact declared mask.
            listOf(noResolver, allowResolver, explicitAllow, dynamicMask).forEach { gw ->
                val row = gw.list(ListQuery(EqualFilter(QueryField("id"), "c1")), ann).toList().single()
                row["ssn"].asString().assert().isEqualTo("***********")
                row["profile"]["ssn"].asString().assert().isEqualTo("***********")
                row["bean_ssn"].asString().assert().isEqualTo("***********")
            }

            // Explicit REDACT nulls all three; explicit DENY omits all three.
            val redacted = confidentialGateway(ColumnAction.REDACT)
                .list(ListQuery(EqualFilter(QueryField("id"), "c1")), ann).toList().single()
            redacted["ssn"].isNull.assert().isTrue()
            redacted["profile"]["ssn"].isNull.assert().isTrue()
            redacted["bean_ssn"].isNull.assert().isTrue()

            val denied = confidentialGateway(ColumnAction.DENY)
                .list(ListQuery(EqualFilter(QueryField("id"), "c1")), ann).toList().single()
            denied.has("ssn").assert().isFalse()
            denied["profile"].has("ssn").assert().isFalse()
            denied.has("bean_ssn").assert().isFalse()

            // Descriptor and ETag are identical across no resolver, resolver ALLOW, and action ALLOW.
            val baseDesc = noResolver.describe(QueryEntry.HTTP, ann)
            allowResolver.describe(QueryEntry.HTTP, ann).assert().isEqualTo(baseDesc)
            explicitAllow.describe(QueryEntry.HTTP, ann).assert().isEqualTo(baseDesc)
            // MASK preserves static mask shape in descriptor; REDACT clears mask to null.
            dynamicMask.describe(QueryEntry.HTTP, ann).fields.single { it.path == "ssn" }
                .sensitivity!!.mask.assert().isEqualTo("full")
            confidentialGateway(ColumnAction.REDACT).describe(QueryEntry.HTTP, ann).fields.single { it.path == "ssn" }
                .sensitivity!!.mask.assert().isNull()
            // Custom denyCode is propagated on dataset-level denial.
            val customDenied = gateway(
                resolver = DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.deny("POLICY_CUSTOM") },
            )
            assertThrows<ReadDeniedException> {
                customDenied.list(ListQuery(MatchAllFilter), ann).toList()
            }.errorCode.assert().isEqualTo("POLICY_CUSTOM")
        }
}
