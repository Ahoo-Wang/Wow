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

package me.ahoo.wow.query.dataset

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitiveValue
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.mask.SchemaMasker
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.QueryFieldDeclaration
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaMerger
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Regression tests for `QueryMask.REDACT` on `INTEGER`, `DECIMAL`, `Temporal`, and `STRING` scalars:
 * merges cleanly through `QuerySchemaMerger`, redacts values to `null` in responses, and enforces
 * `PROTECTED_AGGREGATION` and `PROTECTED_COMPARISON`.
 */
class DatasetRedactMaskTest {
    private val payroll = AggregateType("hr", "payroll")

    private fun payrollDataset(): QueryDataset = QueryDataset.parse(
        payroll,
        """
        {
          "title": "Payroll",
          "identity": "id",
          "scope": { "tenant": "tenant_id" },
          "storage": { "table": "payroll" },
          "lineage": "none",
          "fields": {
            "id": { "types": ["string"], "nullable": false },
            "tenant_id": { "types": ["string"], "nullable": false },
            "department": { "types": ["string"], "nullable": false },
            "salary": { "types": ["integer"], "sensitive": { "level": "confidential", "redact": true } },
            "bonus": { "types": ["decimal"], "sensitive": { "level": "confidential", "redact": true } },
            "birth_date": {
              "types": ["string"],
              "semantic": { "type": "temporal-date" },
              "sensitive": { "level": "confidential", "redact": true }
            },
            "hired_at": {
              "types": ["integer"],
              "semantic": { "type": "temporal-epoch", "unit": "milliseconds" },
              "sensitive": { "level": "confidential", "redact": true }
            },
            "ssn": { "types": ["string"], "sensitive": { "level": "confidential", "redact": true } }
          }
        }
        """.trimIndent(),
    )

    private fun payrollGateway(): QueryGateway {
        val storage = InMemoryDatasetStorage()
        storage.put(
            "payroll",
            listOf(
                WowJson.mapper.createObjectNode()
                    .put("id", "e-1")
                    .put("tenant_id", "acme")
                    .put("department", "eng")
                    .put("salary", 250000L)
                    .put("bonus", 12500.50)
                    .put("birth_date", "1990-05-12T00:00:00Z")
                    .put("hired_at", 1_700_000_000_000L)
                    .put("ssn", "123-45-6789"),
            ),
        )
        val engine = QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(payrollDataset())), storage)
            .build()
        return engine.datasets[payroll]!!
    }

    @Test
    fun `CONFIDENTIAL REDACT on INTEGER, DECIMAL, Temporal and STRING redacts to null and blocks comparison`() =
        runTest {
            val gateway = payrollGateway()
            val row = gateway.list(ListQuery(MatchAllFilter, limit = 10), QueryCaller.IN_PROCESS).toList().single()
            row["department"].asString().assert().isEqualTo("eng")
            listOf("salary", "bonus", "birth_date", "hired_at", "ssn").forEach { field ->
                row.has(field).assert().describedAs(field).isTrue()
                row[field].isNull.assert().describedAs("$field should be redacted to null").isTrue()
            }

            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gateway.list(ListQuery(GreaterThanFilter(QueryField("salary"), 100000L)), QueryCaller.IN_PROCESS)
                    .toList()
            }
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gateway.list(ListQuery(GreaterThanFilter(QueryField("bonus"), 1000.0)), QueryCaller.IN_PROCESS)
                    .toList()
            }
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gateway.list(
                    ListQuery(EqualFilter(QueryField("birth_date"), "1990-05-12T00:00:00Z")),
                    QueryCaller.IN_PROCESS,
                ).toList()
            }
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gateway.list(
                    ListQuery(GreaterThanFilter(QueryField("hired_at"), 1_600_000_000_000L)),
                    QueryCaller.IN_PROCESS,
                ).toList()
            }
        }

    @Test
    fun `CONFIDENTIAL REDACT numeric and temporal fields reject aggregation metrics and grouping`() = runTest {
        val gateway = payrollGateway()
        rejected(QueryErrorCodes.PROTECTED_AGGREGATION) {
            gateway.aggregate(
                AggregationQuery(
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("salary")),
                            "total_salary",
                        ),
                    ),
                ),
                QueryCaller.IN_PROCESS,
            ).toList()
        }
        rejected(QueryErrorCodes.PROTECTED_AGGREGATION) {
            gateway.aggregate(
                AggregationQuery(
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.AVG,
                            AggregationExpression.Field(QueryField("bonus")),
                            "avg_bonus",
                        ),
                    ),
                ),
                QueryCaller.IN_PROCESS,
            ).toList()
        }
        rejected(QueryErrorCodes.PROTECTED_AGGREGATION) {
            gateway.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("hired_at"), "hired")),
                    metrics = listOf(AggregationMetric.Count("c")),
                ),
                QueryCaller.IN_PROCESS,
            ).toList()
        }
    }

    private fun compDataset(): QueryDataset = QueryDataset.parse(
        AggregateType("hr", "comp"),
        """
        {
          "title": "Compensation",
          "identity": "id",
          "scope": { "tenant": "tenant_id" },
          "storage": { "table": "comp" },
          "lineage": "none",
          "fields": {
            "id": { "types": ["string"], "nullable": false },
            "tenant_id": { "types": ["string"], "nullable": false },
            "salary": { "types": ["integer"], "sensitive": { "level": "confidential", "redact": true } },
            "history": {
              "kind": "array",
              "items": { "types": ["integer"] },
              "sensitive": { "level": "confidential", "redact": true }
            },
            "note": { "types": ["string"], "sensitive": { "level": "display", "redact": true } }
          }
        }
        """.trimIndent(),
    )

    @Test
    fun `CONFIDENTIAL REDACT arrays fold to empty array, DISPLAY REDACT reveals on demand, and wrong runtime shape fails closed`() =
        runTest {
            val storage = InMemoryDatasetStorage()
            storage.put(
                "comp",
                listOf(
                    WowJson.mapper.createObjectNode().apply {
                        put("id", "e-1")
                        put("tenant_id", "acme")
                        put("salary", 120000L)
                        putArray("history").add(100000L).add(110000L)
                        put("note", "top performer")
                    },
                ),
            )
            val engine = QueryEngine.Builder(Manifest())
                .datasets(QueryDatasets(listOf(compDataset())), storage)
                .build()
            val gateway = engine.datasets[AggregateType("hr", "comp")]!!

            val row = gateway.list(ListQuery(MatchAllFilter, limit = 10), QueryCaller.IN_PROCESS).toList().single()
            row["salary"].isNull.assert().isTrue()
            row["history"].isArray.assert().isTrue()
            row["history"].isEmpty.assert().isTrue()
            row["note"].isNull.assert().isTrue()

            val revealed = gateway.list(
                ListQuery(MatchAllFilter, limit = 10),
                QueryCaller(entry = QueryEntry.IN_PROCESS, revealsDisplay = true),
            ).toList().single()
            revealed["note"].asString().assert().isEqualTo("top performer")
            revealed["salary"].isNull.assert().isTrue()
            revealed["history"].isEmpty.assert().isTrue()

            storage.put(
                "comp",
                listOf(
                    WowJson.mapper.createObjectNode()
                        .put("id", "e-bad")
                        .put("tenant_id", "acme")
                        .put("salary", "not-an-integer")
                        .put("note", "ok"),
                ),
            )
            assertThrows<QueryExecutionException> {
                gateway.list(ListQuery(MatchAllFilter, limit = 10), QueryCaller.IN_PROCESS).toList()
            }
        }

    @Test
    fun `QuerySchemaMerger accepts CONFIDENTIAL REDACT on union and temporal scalars`() {
        val redact = MaskRule(SensitivityLevel.CONFIDENTIAL, QueryMask.REDACT)
        redact.compiled.mask(SensitiveValue("secret", SensitivityLevel.CONFIDENTIAL)).assert().isEqualTo("")

        val merged = QuerySchemaMerger().merge(
            QuerySchemaDeclaration(
                mapOf(
                    QueryField("amount") to QueryFieldDeclaration(
                        kind = DeclarationValue.Set(QueryValueKind.UNION),
                        alternatives = DeclarationValue.Set(
                            listOf(
                                QueryFieldDeclaration(
                                    kind = DeclarationValue.Set(QueryValueKind.SCALAR),
                                    valueTypes = DeclarationValue.Set(setOf(QueryValueType.INTEGER)),
                                ),
                                QueryFieldDeclaration(
                                    kind = DeclarationValue.Set(QueryValueKind.NULL),
                                    nullable = DeclarationValue.Set(true),
                                ),
                            ),
                        ),
                        maskRule = DeclarationValue.Set(redact),
                    ),
                    QueryField("born") to QueryFieldDeclaration(
                        kind = DeclarationValue.Set(QueryValueKind.SCALAR),
                        valueTypes = DeclarationValue.Set(setOf(QueryValueType.STRING)),
                        semanticType = DeclarationValue.Set(Temporal.Date),
                        maskRule = DeclarationValue.Set(redact),
                    ),
                ),
            ),
            emptyList(),
        ).root
        merged.properties["amount"]!!.maskRule.assert().isEqualTo(redact)
        merged.properties["born"]!!.maskRule.assert().isEqualTo(redact)
    }

    @Test
    fun `SchemaMasker folds maps of CONFIDENTIAL REDACT integers to an empty object`() {
        val redact = MaskRule(SensitivityLevel.CONFIDENTIAL, QueryMask.REDACT)
        val mapSchema = QuerySchemaMerger().merge(
            QuerySchemaDeclaration(
                mapOf(
                    QueryField("state.salaries") to QueryFieldDeclaration(
                        kind = DeclarationValue.Set(QueryValueKind.OBJECT),
                        additionalProperties = DeclarationValue.Set(
                            QueryFieldDeclaration(
                                kind = DeclarationValue.Set(QueryValueKind.SCALAR),
                                valueTypes = DeclarationValue.Set(setOf(QueryValueType.INTEGER)),
                                maskRule = DeclarationValue.Set(redact),
                            ),
                        ),
                    ),
                ),
            ),
            emptyList(),
        )
        val entryPath = QueryPathTemplate(
            listOf(
                QueryPathSegment.Property("state"),
                QueryPathSegment.Property("salaries"),
                QueryPathSegment.Key(0),
            ),
        )
        val model = QueryModelSchema(
            QueryModel.SNAPSHOT,
            emptySet(),
            mapSchema,
            mapOf(entryPath to QueryValueBindings(responsePath = entryPath)),
        )
        val record = WowJson.mapper.createObjectNode().apply {
            putObject("state").putObject("salaries").put("alice", 100000L).put("bob", 200000L)
        }
        SchemaMasker.create(model)!!.mask(record)
        record["state"]["salaries"].isObject.assert().isTrue()
        record["state"]["salaries"].isEmpty.assert().isTrue()
    }

    @Test
    fun `QuerySchemaMerger rejects DISPLAY REDACT on INTEGER, CONFIDENTIAL FULL on INTEGER, and CONFIDENTIAL REDACT on BOOLEAN`() {
        val redact = MaskRule(SensitivityLevel.CONFIDENTIAL, QueryMask.REDACT)
        fun mergeScalar(type: QueryValueType, rule: MaskRule) = QuerySchemaMerger().merge(
            QuerySchemaDeclaration(
                mapOf(
                    QueryField("f") to QueryFieldDeclaration(
                        kind = DeclarationValue.Set(QueryValueKind.SCALAR),
                        valueTypes = DeclarationValue.Set(setOf(type)),
                        maskRule = DeclarationValue.Set(rule),
                    ),
                ),
            ),
            emptyList(),
        )
        assertThrows<QuerySchemaConflictException> {
            mergeScalar(QueryValueType.INTEGER, MaskRule(SensitivityLevel.DISPLAY, QueryMask.REDACT))
        }
        assertThrows<QuerySchemaConflictException> {
            mergeScalar(QueryValueType.INTEGER, MaskRule(SensitivityLevel.CONFIDENTIAL, QueryMask.FULL))
        }
        assertThrows<QuerySchemaConflictException> {
            mergeScalar(QueryValueType.BOOLEAN, redact)
        }
        assertThrows<QuerySchemaConflictException> {
            QuerySchemaMerger().merge(
                QuerySchemaDeclaration(
                    mapOf(
                        QueryField("obj") to QueryFieldDeclaration(
                            kind = DeclarationValue.Set(QueryValueKind.OBJECT),
                            properties = DeclarationValue.Set(emptyMap()),
                            maskRule = DeclarationValue.Set(redact),
                        ),
                    ),
                ),
                emptyList(),
            )
        }
    }

    @Test
    fun `protected aliases propagate CONFIDENTIAL REDACT integer masks`() {
        val redact = MaskRule(SensitivityLevel.CONFIDENTIAL, QueryMask.REDACT)
        val intField = QueryFieldDeclaration(
            kind = DeclarationValue.Set(QueryValueKind.SCALAR),
            valueTypes = DeclarationValue.Set(setOf(QueryValueType.INTEGER)),
        )
        val schema = QuerySchemaMerger().merge(
            QuerySchemaDeclaration(
                mapOf(
                    QueryField("state.salary") to intField.copy(maskRule = DeclarationValue.Set(redact)),
                    QueryField("state.salaryAlias") to intField,
                ),
            ),
            emptyList(),
        )
        val physical =
            QueryPathTemplate(listOf(QueryPathSegment.Property("state"), QueryPathSegment.Property("salary")))
        val aliasPath = QueryPathTemplate(
            listOf(QueryPathSegment.Property("state"), QueryPathSegment.Property("salaryAlias")),
        )
        val binding = mapOf(
            me.ahoo.wow.query.schema.QueryCapability.EXACT_MATCH to
                me.ahoo.wow.query.schema.QueryFieldBindingTemplate(physical, null),
        )
        val model = QueryModelSchema(
            QueryModel.SNAPSHOT,
            emptySet(),
            schema,
            mapOf(
                physical to QueryValueBindings(bindings = binding, responsePath = physical),
                aliasPath to QueryValueBindings(bindings = binding, responsePath = aliasPath),
            ),
        )
        val record = WowJson.mapper.createObjectNode().apply {
            putObject("state").put("salary", 250000L).put("salaryAlias", 250000L)
        }
        SchemaMasker.create(model)!!.mask(record)
        record["state"]["salary"].isNull.assert().isTrue()
        record["state"]["salaryAlias"].isNull.assert().isTrue()
    }

    @Test
    fun `protected aliases reject non-redactable BOOLEAN domain over CONFIDENTIAL REDACT integer`() {
        val redact = MaskRule(SensitivityLevel.CONFIDENTIAL, QueryMask.REDACT)
        val badSchema = QuerySchemaMerger().merge(
            QuerySchemaDeclaration(
                mapOf(
                    QueryField("state.salary") to QueryFieldDeclaration(
                        kind = DeclarationValue.Set(QueryValueKind.SCALAR),
                        valueTypes = DeclarationValue.Set(setOf(QueryValueType.INTEGER)),
                        maskRule = DeclarationValue.Set(redact),
                    ),
                    QueryField("state.flagAlias") to QueryFieldDeclaration(
                        kind = DeclarationValue.Set(QueryValueKind.SCALAR),
                        valueTypes = DeclarationValue.Set(setOf(QueryValueType.BOOLEAN)),
                    ),
                ),
            ),
            emptyList(),
        )
        val physical =
            QueryPathTemplate(listOf(QueryPathSegment.Property("state"), QueryPathSegment.Property("salary")))
        val badAlias =
            QueryPathTemplate(listOf(QueryPathSegment.Property("state"), QueryPathSegment.Property("flagAlias")))
        val binding = mapOf(
            me.ahoo.wow.query.schema.QueryCapability.EXACT_MATCH to
                me.ahoo.wow.query.schema.QueryFieldBindingTemplate(physical, null),
        )
        assertThrows<QuerySchemaConflictException> {
            QueryModelSchema(
                QueryModel.SNAPSHOT,
                emptySet(),
                badSchema,
                mapOf(
                    physical to QueryValueBindings(bindings = binding),
                    badAlias to QueryValueBindings(bindings = binding),
                ),
            )
        }
    }

    @Test
    fun `QueryMask ofKeyword, dataset parser validation, and DatasetLineages strictness handle REDACT`() {
        QueryMask.ofKeyword(mapOf("redact" to true)).assert().isEqualTo(QueryMask.REDACT)
        assertThrows<IllegalArgumentException> { QueryMask.ofKeyword(mapOf("redact" to false)) }
        assertThrows<IllegalArgumentException> { QueryMask.ofKeyword(mapOf("redact" to true, "keepPrefix" to 1)) }
        assertThrows<IllegalArgumentException> { QueryMask.ofKeyword(mapOf("redact" to true, "keepSuffix" to 1)) }
        assertThrows<IllegalArgumentException> { QueryMask.ofKeyword(mapOf("redact" to true, "strategy" to "x")) }

        // Dataset parser rejects redact=false and redact combined with keepPrefix/keepSuffix.
        fun parseWith(sensitive: String) = QueryDataset.parse(
            payroll,
            """
            {
              "identity": "id",
              "scope": { "tenant": "tenant_id" },
              "storage": { "table": "t" },
              "lineage": "none",
              "fields": {
                "id": { "types": ["string"], "nullable": false },
                "tenant_id": { "types": ["string"], "nullable": false },
                "s": { "types": ["string"], "sensitive": $sensitive }
              }
            }
            """.trimIndent(),
        )
        assertThrows<IllegalArgumentException> { parseWith("""{ "level": "confidential", "redact": false }""") }
        assertThrows<IllegalArgumentException> { parseWith("""{ "level": "confidential", "redact": "yes" }""") }
        assertThrows<IllegalArgumentException> {
            parseWith("""{ "level": "confidential", "redact": true, "keepPrefix": 1 }""")
        }
        assertThrows<IllegalArgumentException> {
            parseWith("""{ "level": "confidential", "redact": true, "keepSuffix": 2 }""")
        }

        // Lineage strictness: REDACT is strictly tighter than FULL and Keep.
        val redactRule = MaskRule(SensitivityLevel.CONFIDENTIAL, QueryMask.REDACT)
        val fullRule = MaskRule(SensitivityLevel.CONFIDENTIAL, QueryMask.FULL)
        val keepRule = MaskRule(SensitivityLevel.CONFIDENTIAL, QueryMask.Keep.of(prefix = 1, suffix = 2))
        DatasetLineages.looser(redactRule, redactRule).assert().isFalse()
        DatasetLineages.looser(redactRule, fullRule).assert().isFalse()
        DatasetLineages.looser(redactRule, keepRule).assert().isFalse()
        DatasetLineages.looser(fullRule, redactRule).assert().isTrue()
        DatasetLineages.looser(keepRule, redactRule).assert().isTrue()

        // Resolving a dataset that declares FULL over a REDACT source fails with "redacted" in the error message.
        val looserDataset = parseWith("""{ "level": "confidential" }""").let {
            QueryDataset(
                name = it.name,
                scope = it.scope,
                declaration = it.declaration,
                identity = it.identity,
                storage = it.storage,
                lineage = QueryDatasetLineage.SOURCE,
            )
        }
        val lineages = DatasetLineages(
            sources = QueryDatasetSources {
                QueryDatasetSource(
                    description = "source table",
                    columns = mapOf(
                        "s" to QueryDatasetSource.Masked("s", SensitivityLevel.CONFIDENTIAL, QueryMask.REDACT),
                    ),
                    tenant = "tenant_id",
                )
            },
            strategies = MaskStrategyResolver.NONE,
            governs = { false },
            hosts = { false },
        )
        val error = assertThrows<IllegalArgumentException> { lineages.resolve(looserDataset) }
        error.message!!.assert().contains("redacted")
    }

    @Test
    fun `dataset file and publication codecs agree on mask rules and refuse nested sensitive blocks`() {
        fun parseField(fieldJson: String) = QueryDataset.parse(
            payroll,
            """
            {
              "identity":"id","scope":{"tenant":"tenant_id"},"storage":{"table":"t"},"lineage":"none",
              "fields":{
                "id":{"types":["string"],"nullable":false},
                "tenant_id":{"types":["string"],"nullable":false},
                "s":$fieldJson
              }
            }
            """.trimIndent(),
        )
        listOf(
            """{"kind":"array","items":{"types":["string"],"sensitive":{"level":"confidential"}}}""",
            """{"kind":"object","properties":{"a":{"types":["string"],"sensitive":{"level":"confidential"}}}}""",
            """{"kind":"object","values":{"types":["string"],"sensitive":{"level":"confidential"}}}""",
        ).forEach { nested -> assertThrows<IllegalArgumentException> { parseField(nested) } }

        val keepJson = """{"types":["string"],"sensitive":{"level":"display","keepPrefix":1,"keepSuffix":2}}"""
        val fileKeep = parseField(keepJson).declaration.fields.getValue(QueryField("s")).maskRule
        val fileRedact = parseField("""{"types":["string"],"sensitive":{"level":"confidential","redact":true}}""")
            .declaration.fields.getValue(QueryField("s")).maskRule
        fun pubRule(sensitivity: CatalogDatasetPublications.Sensitivity) = CatalogDatasetPublications.toQueryDataset(
            CatalogDatasetPublications.Descriptor(
                name = "hr.payroll",
                context = "hr",
                dataset = "payroll",
                scope = CatalogDatasetPublications.Scope(tenant = "tenant_id"),
                storage = CatalogDatasetPublications.Storage("clickhouse", "t"),
                schema = CatalogDatasetPublications.Schema(
                    mapOf(
                        "tenant_id" to CatalogDatasetPublications.Field(types = listOf("string")),
                        "s" to CatalogDatasetPublications.Field(types = listOf("string"), sensitive = sensitivity),
                    ),
                ),
            ),
        ).declaration.fields.getValue(QueryField("s")).maskRule
        pubRule(CatalogDatasetPublications.Sensitivity("display", keepPrefix = 1, keepSuffix = 2))
            .assert().isEqualTo(fileKeep)
        pubRule(CatalogDatasetPublications.Sensitivity("confidential", redact = true))
            .assert().isEqualTo(fileRedact)
    }

    private suspend fun rejected(code: String, block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        (error as QueryError).violations.first().code.assert().isEqualTo(code)
    }
}
