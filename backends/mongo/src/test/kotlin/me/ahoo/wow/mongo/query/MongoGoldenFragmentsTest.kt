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

package me.ahoo.wow.mongo.query

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.annotation.MaskStrategy
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.SchemaDialect.Role
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.File

/**
 * Holds MongoDB's query schema adapter and index planner ([MongoQuerySchemaAdapter], [QueryIndexPlan],
 * [MongoQueryIndexes]) to every golden dialect fragment under
 * `compiler/manifest-tools/src/test/resources/dialect/golden` without a database (#10368).
 */
class MongoGoldenFragmentsTest {
    private val goldenDir: File = File(
        requireNotNull(System.getProperty("wow-test.manifest-tools.dialect-golden")) {
            "wow-test.manifest-tools.dialect-golden is not set"
        },
    )

    private val goldens: Map<String, Map<String, Any?>> by lazy {
        val files = goldenDir.listFiles { file -> file.isFile && file.extension == "json" }
            ?.sortedBy { it.name }
            .orEmpty()
        files.size.assert().describedAs("golden fragments in $goldenDir").isGreaterThanOrEqualTo(21)
        files.associate { file -> file.nameWithoutExtension to readDefs(file) }
    }

    @TestFactory
    fun `MongoDB reads every golden fragment with the same fields as Query and plans its declared indexes`(): List<DynamicTest> =
        goldens.entries.map { (name, defs) ->
            DynamicTest.dynamicTest(name) {
                val expectedRefusal = EXPECTED_REFUSALS[name]
                val outcome = runCatching { readSchemas(defs) }
                if (expectedRefusal != null) {
                    val error = outcome.exceptionOrNull()
                    requireNotNull(error) { "$name was expected to be refused with '$expectedRefusal' but succeeded" }
                    error.message.orEmpty().assert().contains(expectedRefusal)
                } else {
                    val (mongoSchema, querySchema, planned) = outcome.getOrThrow()
                    val mongoPaths = mongoSchema.definition.values.keys.map { it.toString() }.sorted()
                    val queryPaths = querySchema.definition.values.keys.map { it.toString() }.sorted()
                    mongoPaths.assert().describedAs("$name field paths vs Query").isEqualTo(queryPaths)
                    if (name == "CsSearched") {
                        planned.map { it.keys }.assert().containsExactly(
                            listOf("tenant_id", "state.code", "last_event_time", "_id"),
                        )
                    }
                }
            }
        }

    @Test
    fun `every expected refusal names an existing golden fragment`() {
        EXPECTED_REFUSALS.keys.assert().isSubsetOf(goldens.keys)
    }

    @Test
    fun `every non-document dialect keyword is classified as mongo-read or mongo-unread, and dropping proves it`() {
        val allKeywords = SchemaDialect.KEYWORDS.keys - SchemaDialect.keywords(Role.DOCUMENT).toSet()
        (READ_KEYWORDS + UNREAD_KEYWORDS).assert().containsExactlyInAnyOrderElementsOf(allKeywords)
        (READ_KEYWORDS intersect UNREAD_KEYWORDS).assert().isEmpty()

        val accepted = goldens.filterKeys { it !in EXPECTED_REFUSALS }
        val baseline = accepted.mapValues { (_, defs) -> fingerprintOf(defs) }

        val readNoEffect = mutableListOf<String>()
        val unreadHadEffect = mutableListOf<String>()
        for (keyword in allKeywords) {
            val changed = accepted.any { (name, defs) ->
                val stripped = stripKeyword(defs, keyword)
                stripped != defs && runCatching { fingerprintOf(stripped) }.getOrElse { "ERR:${it.message}" } !=
                    baseline.getValue(name)
            }
            if (keyword in READ_KEYWORDS && !changed) readNoEffect += keyword
            if (keyword in UNREAD_KEYWORDS && changed) unreadHadEffect += keyword
        }
        readNoEffect.assert().describedAs("READ_KEYWORDS whose removal changed nothing").isEmpty()
        unreadHadEffect.assert().describedAs("UNREAD_KEYWORDS whose removal changed output").isEmpty()
    }

    private data class MongoRead(
        val mongoSchema: QueryModelSchema,
        val querySchema: QueryModelSchema,
        val planned: List<MongoQueryIndex>,
    )

    private fun readSchemas(defs: Map<String, Any?>): MongoRead {
        val (type, manifest) = manifestOf(defs)
        val source = ManifestQuerySchemaSource(manifest, STRATEGIES)
        val context = QuerySchemaContext(type, QueryModel.SNAPSHOT)
        val mongoSchema = runBlocking {
            DefaultQueryModelSchemaProvider(context, listOf(source), MongoQueryTestSchemas.adapter()).schema()
        }
        val logicalAdapter = object : QueryStorageAdapter {
            override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts =
                QueryStorageFacts(emptyMap())
        }
        val querySchema = runBlocking {
            DefaultQueryModelSchemaProvider(context, listOf(source), logicalAdapter).schema()
        }
        val planned = MongoQueryIndexes.plan(
            type.context,
            type.name,
            QueryIndexPlan.of(mongoSchema, mongoSchema.definition.indexes),
        )
        return MongoRead(mongoSchema, querySchema, planned)
    }

    private fun fingerprintOf(defs: Map<String, Any?>): String {
        val (mongoSchema, _, planned) = readSchemas(defs)
        val values = mongoSchema.definition.values.entries
            .sortedBy { it.key.toString() }
            .joinToString("\n") { (path, v) ->
                listOf(
                    path,
                    v.kind,
                    v.valueTypes.map { it.toString() }.sorted(),
                    v.title,
                    v.description,
                    v.required,
                    v.nullable,
                    v.semanticType,
                    v.maskRule?.let { "${it.level}:${it.mask}" },
                    v.deprecated,
                    v.text,
                    v.bigInteger,
                    v.enumValues?.map { it.toString() },
                    v.enumDescriptions.entries.sortedBy { it.key.toString() }.map { "${it.key}=${it.value}" },
                    v.declaredNames?.sorted(),
                    v.alternatives.map { it.deprecated },
                ).joinToString("|")
            }
        val bindings = mongoSchema.bindings.entries
            .sortedBy { it.key.toString() }
            .joinToString("\n") { (path, b) ->
                val caps = b.bindings.entries.sortedBy { it.key.name }.joinToString(",") { (cap, fb) ->
                    "${cap.name}:${fb.physicalPath}:${fb.physicalScope?.path}:${fb.indexed}:${fb.storageTypes?.map { it.value }?.sorted()}"
                }
                "$path->${b.projectionPath}:${b.responsePath}:$caps"
            }
        val aliases = mongoSchema.definition.aliases.entries
            .sortedBy { it.key.path }
            .joinToString("\n") { "${it.key.path}=${it.value.path}" }
        val indexes = planned.joinToString("\n") { "${it.collection}:${it.keys}:${it.keyDocument().toJson()}" }
        return listOf(values, bindings, aliases, indexes).joinToString("\n---\n")
    }

    private fun manifestOf(defs: Map<String, Any?>): Pair<AggregateType, Manifest> {
        val isPlan = "shop.plan" in defs
        val aggregate = if (isPlan) "plan" else "order"
        val stateKey = if (isPlan) "shop.plan" else "shop.order"
        val commands = if ("shop.plan.Note" in defs) {
            listOf(CommandManifest("Note", schema = Manifest.schemaRef("shop.plan.Note")))
        } else {
            emptyList()
        }
        val events = if ("shop.plan.Noted" in defs) {
            listOf(EventManifest("Noted", schema = Manifest.schemaRef("shop.plan.Noted")))
        } else {
            emptyList()
        }
        val type = AggregateType("shop", aggregate)
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            name = aggregate,
                            state = StateManifest(Manifest.schemaRef(stateKey)),
                            snapshot = SnapshotManifest(true),
                            commands = commands,
                            events = events,
                        ),
                    ),
                ),
            ),
            defs = defs,
        )
        return type to manifest
    }

    @Suppress("UNCHECKED_CAST")
    private fun readDefs(file: File): Map<String, Any?> =
        WowJson.mapper.readValue(file.readText(), Map::class.java) as Map<String, Any?>

    private fun stripKeyword(node: Map<String, Any?>, keyword: String): Map<String, Any?> =
        node.mapValues { (_, definition) -> stripSchema(definition, keyword) }

    private fun stripSchema(node: Any?, keyword: String): Any? = when (node) {
        is Map<*, *> -> linkedMapOf<String, Any?>().apply {
            for ((k, v) in node) {
                val key = k.toString()
                if (key == keyword) continue
                this[key] = if (key == "properties" && v is Map<*, *>) {
                    v.entries.associate { (prop, schema) -> prop.toString() to stripSchema(schema, keyword) }
                } else {
                    stripSchema(v, keyword)
                }
            }
        }
        is List<*> -> node.map { stripSchema(it, keyword) }
        else -> node
    }

    private companion object {
        const val REDACT = "me.ahoo.wow.manifest.tools.QueryKeywordsTest\$Redact"
        val STRATEGIES = MaskStrategyResolver.of(mapOf(REDACT to MaskStrategy { "[redacted]" }))
        val EXPECTED_REFUSALS: Map<String, String> = emptyMap()

        val READ_KEYWORDS = setOf(
            "\$ref",
            "type",
            "format",
            "const",
            "enum",
            "properties",
            "required",
            "items",
            "additionalProperties",
            "prefixItems",
            "allOf",
            "anyOf",
            "oneOf",
            "title",
            "description",
            "x-wow-enum-descriptions",
            "deprecated",
            "pattern",
            "x-wow-sensitive",
            "x-wow-mask",
            "x-wow-temporal",
            "x-wow-decimal",
            "x-wow-money",
            "x-wow-duration",
            "x-wow-reference",
            "x-wow-alias",
            "x-wow-text",
            "x-wow-index",
        )

        val UNREAD_KEYWORDS = setOf(
            "\$comment",
            "default",
            "examples",
            "readOnly",
            "writeOnly",
            "minLength",
            "maxLength",
            "minimum",
            "maximum",
            "exclusiveMinimum",
            "exclusiveMaximum",
            "multipleOf",
            "minItems",
            "maxItems",
            "uniqueItems",
            "minProperties",
            "maxProperties",
            "propertyNames",
            "x-wow-class",
            "x-wow-given-up",
            "x-wow-json-alias",
            "x-wow-json-reader",
        )
    }
}
