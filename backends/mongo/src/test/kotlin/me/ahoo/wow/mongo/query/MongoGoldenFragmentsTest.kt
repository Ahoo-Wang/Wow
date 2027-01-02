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
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.File

/**
 * Holds MongoDB's query schema adapter and index planner ([MongoQuerySchemaAdapter], [QueryIndexPlan],
 * [MongoQueryIndexes]) to every golden dialect fragment under
 * `compiler/manifest-tools/src/test/resources/dialect/golden` without a database (#10368):
 * - asserts MongoDB's actual physical bindings (capabilities, physical paths, storage types, indexed flags) and
 *   planned index keys rather than repeating logical-schema tautologies;
 * - classifies every non-document [SchemaDialect.KEYWORDS] entry strictly by whether dropping it at subschema
 *   positions changes MongoDB's bindings or planned indexes.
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
        files.size.assert().describedAs("golden fragments in $goldenDir").isGreaterThanOrEqualTo(22)
        files.associate { file -> file.nameWithoutExtension to readDefs(file) }
    }

    @Test
    fun `every golden fragment has explicit Mongo binding checks and expected refusals match existing goldens`() {
        EXPECTED_STATE_BINDINGS.keys.assert().containsExactlyInAnyOrderElementsOf(goldens.keys)
        EXPECTED_REFUSALS.keys.assert().isSubsetOf(goldens.keys)
    }

    @TestFactory
    fun `MongoDB binds every golden fragment with exact storage capabilities and plans declared indexes`(): List<DynamicTest> =
        goldens.entries.map { (name, defs) ->
            DynamicTest.dynamicTest(name) {
                val expectedRefusal = EXPECTED_REFUSALS[name]
                val outcome = runCatching { readMongo(defs) }
                if (expectedRefusal != null) {
                    val error = outcome.exceptionOrNull()
                    requireNotNull(error) { "$name was expected to be refused with '$expectedRefusal' but succeeded" }
                    error.message.orEmpty().assert().contains(expectedRefusal)
                } else {
                    val (mongoSchema, planned) = outcome.getOrThrow()
                    val actualBindings = stateBindingSummaries(mongoSchema)
                    actualBindings.assert().describedAs("$name Mongo state.* bindings")
                        .isEqualTo(EXPECTED_STATE_BINDINGS.getValue(name).toSortedMap())
                    if (name == "CsSearched") {
                        planned.map { it.keys }.assert().containsExactly(
                            listOf("tenant_id", "state.code", "last_event_time", "_id"),
                        )
                    } else {
                        planned.assert().isEmpty()
                    }
                }
            }
        }

    @Test
    fun `every non-document dialect keyword is classified by whether dropping it changes Mongo bindings or indexes`() {
        val allKeywords = SchemaDialect.KEYWORDS.keys - SchemaDialect.keywords(Role.DOCUMENT).toSet()
        (READ_KEYWORDS + UNREAD_KEYWORDS).assert().containsExactlyInAnyOrderElementsOf(allKeywords)
        (READ_KEYWORDS intersect UNREAD_KEYWORDS).assert().isEmpty()

        val accepted = goldens.filterKeys { it !in EXPECTED_REFUSALS }
        val baseline = accepted.mapValues { (_, defs) -> mongoFingerprintOf(defs) }

        val readNoEffect = mutableListOf<String>()
        val unreadHadEffect = mutableListOf<String>()
        val unexpectedErrors = mutableListOf<String>()
        for (keyword in allKeywords) {
            var changed = false
            for ((name, defs) in accepted) {
                val stripped = stripKeyword(defs, keyword)
                if (stripped == defs) continue
                val expectedError = EXPECTED_STRIP_REFUSALS[name to keyword]
                val attempt = runCatching { mongoFingerprintOf(stripped) }
                if (expectedError != null) {
                    val error = attempt.exceptionOrNull()
                    requireNotNull(error) { "Stripping $keyword from $name should have failed with '$expectedError'" }
                    error.message.orEmpty().assert().contains(expectedError)
                } else {
                    val error = attempt.exceptionOrNull()
                    if (error != null) {
                        unexpectedErrors += "($name, $keyword): ${error.message}"
                    } else if (attempt.getOrThrow() != baseline.getValue(name)) {
                        changed = true
                    }
                }
            }
            if (keyword in READ_KEYWORDS && !changed) readNoEffect += keyword
            if (keyword in UNREAD_KEYWORDS && changed) unreadHadEffect += keyword
        }
        unexpectedErrors.assert().describedAs("unexpected strip failures").isEmpty()
        readNoEffect.assert().describedAs("READ_KEYWORDS whose removal changed no Mongo binding/index").isEmpty()
        unreadHadEffect.assert().describedAs("UNREAD_KEYWORDS whose removal changed Mongo binding/index").isEmpty()

        // Sensitivity policy is enforced by :query rather than MongoDB's physical storage bindings.
        val csMaskedNoMask = stripKeyword(goldens.getValue("CsMasked"), "x-wow-mask")
        val csMaskedPlain = stripKeyword(csMaskedNoMask, "x-wow-sensitive")
        mongoFingerprintOf(csMaskedNoMask).assert().isEqualTo(mongoFingerprintOf(csMaskedPlain))
    }

    private data class MongoRead(
        val mongoSchema: QueryModelSchema,
        val planned: List<MongoQueryIndex>,
    )

    private fun readMongo(defs: Map<String, Any?>): MongoRead {
        val (type, manifest) = manifestOf(defs)
        val source = ManifestQuerySchemaSource(manifest, STRATEGIES)
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        val mongoSchema = runBlocking {
            DefaultQueryModelSchemaProvider(context, listOf(source), MongoQueryTestSchemas.adapter()).schema()
        }
        val planned = MongoQueryIndexes.plan(
            type.context,
            type.name,
            QueryIndexPlan.of(mongoSchema, mongoSchema.definition.indexes),
        )
        return MongoRead(mongoSchema, planned)
    }

    private fun renderPath(path: QueryPathTemplate): String = path.segments.joinToString(".") { segment ->
        when (segment) {
            is QueryPathSegment.Property -> segment.name
            is QueryPathSegment.Key -> "*"
            else -> segment.toString()
        }
    }

    private fun stateBindingSummaries(schema: QueryModelSchema): Map<String, String> =
        schema.bindings.entries
            .mapNotNull { (path, b) ->
                val rendered = renderPath(path)
                if (!rendered.startsWith("state.")) return@mapNotNull null
                val caps = b.bindings.entries
                    .sortedBy { it.key.name }
                    .joinToString(",") { (cap, fb) ->
                        val types = fb.storageTypes?.map { it.value }?.sorted()?.joinToString("+").orEmpty()
                        val idx = if (fb.indexed == true) ":idx" else ""
                        "${cap.name}($types$idx)"
                    }
                rendered to "${b.projectionPath?.let(::renderPath)}:$caps"
            }
            .toMap()
            .toSortedMap()

    /** Captures ONLY MongoDB's storage bindings and planned Mongo indexes (never logical-only metadata). */
    private fun mongoFingerprintOf(defs: Map<String, Any?>): String {
        val (mongoSchema, planned) = readMongo(defs)
        val bindings = mongoSchema.bindings.entries
            .sortedBy { it.key.toString() }
            .joinToString("\n") { (path, b) ->
                val caps = b.bindings.entries.sortedBy { it.key.name }.joinToString(",") { (cap, fb) ->
                    "${cap.name}:${fb.physicalPath}:${fb.physicalScope?.path}:${fb.indexed}:${fb.storageTypes?.map { it.value }?.sorted()}"
                }
                "$path->${b.projectionPath}:${b.responsePath}:$caps"
            }
        val indexes = planned.joinToString("\n") { "${it.collection}:${it.keys}:${it.keyDocument().toJson()}" }
        return "$bindings\n===\n$indexes"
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
                this[key] = when (CHILD_SHAPES[key]) {
                    "one" -> stripSchema(v, keyword)
                    "list" -> (v as? List<*>)?.map { stripSchema(it, keyword) } ?: v
                    "named" -> (v as? Map<*, *>)?.entries?.associate { (p, s) -> p.toString() to stripSchema(s, keyword) } ?: v
                    else -> v
                }
            }
        }
        is List<*> -> node.map { stripSchema(it, keyword) }
        else -> node
    }

    private companion object {
        const val REDACT = "me.ahoo.wow.manifest.tools.QueryKeywordsTest\$Redact"
        val STRATEGIES = MaskStrategyResolver.of(mapOf(REDACT to MaskStrategy { "[redacted]" }))
        val CHILD_SHAPES: Map<String, String> = SchemaDialect.childShapes()
        val EXPECTED_REFUSALS: Map<String, String> = emptyMap()

        val EXPECTED_STRIP_REFUSALS: Map<Pair<String, String>, String> = mapOf(
            ("CsMasked" to "type") to "no known type",
            ("CsSearched" to "type") to "requires a string",
            ("OrderState" to "type") to "no known type",
            ("OrderState" to "items") to "semantic type requires a scalar field",
            ("CsSearched" to "properties") to "which the query model does not know",
            ("CsMasked" to "x-wow-sensitive") to "x-wow-mask",
            ("OrderState" to "x-wow-sensitive") to "x-wow-mask",
        )

        /** Keywords whose removal measurably changes MongoDB's storage bindings or planned Mongo indexes. */
        val READ_KEYWORDS = setOf(
            "\$ref",
            "type",
            "format",
            "const",
            "properties",
            "items",
            "additionalProperties",
            "prefixItems",
            "allOf",
            "anyOf",
            "oneOf",
            "x-wow-class",
            "x-wow-temporal",
            "x-wow-index",
        )

        /**
         * Keywords that affect neither MongoDB's physical storage bindings nor its planned indexes on these states
         * (sensitivity/masking policy is enforced by `:query`, numeric scale/currency rides on `format: decimal`, and
         * `x-wow-text` adds no binding without a MongoDB text index).
         */
        val UNREAD_KEYWORDS = setOf(
            "enum",
            "required",
            "title",
            "description",
            "x-wow-enum-descriptions",
            "\$comment",
            "default",
            "examples",
            "deprecated",
            "readOnly",
            "writeOnly",
            "minLength",
            "maxLength",
            "pattern",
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
            "x-wow-sensitive",
            "x-wow-mask",
            "x-wow-decimal",
            "x-wow-money",
            "x-wow-duration",
            "x-wow-reference",
            "x-wow-alias",
            "x-wow-text",
            "x-wow-given-up",
            "x-wow-json-alias",
            "x-wow-json-reader",
            "x-wow-type-id",
        )

        private const val STR =
            "AGGREGATE_TERMS(),CURSOR_SORT(),EXACT_MATCH(),LITERAL_MATCH(),PRESENCE(),RANGE(),SORT()"
        private const val STR_IDX =
            "AGGREGATE_TERMS(),CURSOR_SORT(:idx),EXACT_MATCH(),LITERAL_MATCH(),PRESENCE(),RANGE(),SORT(:idx)"
        private const val NUM =
            "AGGREGATE_NUMERIC(),AGGREGATE_TERMS(),CURSOR_SORT(),EXACT_MATCH(),PRESENCE(),RANGE(),SORT()"
        private const val DEC =
            "AGGREGATE_NUMERIC(decimal),AGGREGATE_TERMS(decimal),CURSOR_SORT(decimal)," +
                "EXACT_MATCH(decimal),PRESENCE(decimal),RANGE(decimal),SORT(decimal)"
        private const val EPOCH =
            "AGGREGATE_NUMERIC(),AGGREGATE_TEMPORAL(),AGGREGATE_TERMS(),CURSOR_SORT(),EXACT_MATCH(),PRESENCE(),RANGE(),SORT()"
        private const val ITEM_STR =
            "AGGREGATE_TERMS(),EXACT_MATCH(),LITERAL_MATCH(),PRESENCE(),RANGE(),SORT()"
        private const val ITEM_NUM =
            "AGGREGATE_NUMERIC(),AGGREGATE_TERMS(),EXACT_MATCH(),PRESENCE(),RANGE(),SORT()"
        private const val ITEM_DEC =
            "AGGREGATE_NUMERIC(decimal),AGGREGATE_TERMS(decimal),EXACT_MATCH(decimal)," +
                "PRESENCE(decimal),RANGE(decimal),SORT(decimal)"
        private const val ARR_NUM =
            "AGGREGATE_TERMS(),EXACT_MATCH(),PRESENCE(),RANGE(),SORT()"
        private const val PRESENCE = "PRESENCE()"
        private const val ELEM_SCOPE = "ELEMENT_SCOPE(),PRESENCE()"

        private fun bindingsOf(vararg entries: Pair<String, String>): Map<String, String> =
            entries.associate { (path, caps) -> path to "$path:$caps" }

        val EXPECTED_STATE_BINDINGS: Map<String, Map<String, String>> = mapOf(
            "CsAccess" to bindingsOf("state.id" to STR),
            "CsBean" to bindingsOf("state.a" to STR, "state.b" to NUM),
            "CsBounds" to bindingsOf(
                "state.aboveZero" to NUM,
                "state.attrs" to PRESENCE,
                "state.attrs.*" to STR,
                "state.belowZero" to NUM,
                "state.code" to STR,
                "state.count" to NUM,
                "state.sku" to STR,
                "state.tags" to ITEM_STR,
                "state.tags.Item" to ITEM_STR,
            ),
            "CsComputed" to bindingsOf("state.count" to NUM, "state.doubled" to NUM),
            "CsContainer" to bindingsOf(
                "state.array" to ELEM_SCOPE,
                "state.array.Item" to PRESENCE,
                "state.array.Item.a" to ITEM_STR,
                "state.array.Item.b" to ITEM_NUM,
                "state.beans" to ELEM_SCOPE,
                "state.beans.Item" to PRESENCE,
                "state.beans.Item.a" to ITEM_STR,
                "state.beans.Item.b" to ITEM_NUM,
                "state.counts" to PRESENCE,
                "state.counts.*" to NUM,
                "state.indexed" to ITEM_STR,
                "state.indexed.Item" to ITEM_STR,
                "state.ints" to ARR_NUM,
                "state.ints.Item" to ITEM_NUM,
                "state.names" to ITEM_STR,
                "state.names.Item" to ITEM_STR,
                "state.tags" to ITEM_STR,
                "state.tags.Item" to ITEM_STR,
            ),
            "CsDeclared" to bindingsOf("state.slot" to ARR_NUM),
            "CsEnum" to bindingsOf("state.letter" to STR),
            "CsIgnoral" to bindingsOf("state.a" to STR),
            "CsInclusion" to bindingsOf("state.a" to STR),
            "CsKeyed" to bindingsOf("state.entries" to PRESENCE, "state.entries.*" to NUM),
            "CsMasked" to bindingsOf("state.note" to STR, "state.opensAt" to STR, "state.pin" to STR),
            "CsOpenObject" to bindingsOf("state.*" to PRESENCE, "state.a" to STR),
            "CsReading" to bindingsOf("state.id" to STR),
            "CsReference" to bindingsOf("state.atomic" to STR, "state.optional" to STR),
            "CsRename" to bindingsOf("state.foo_bar" to STR, "state.x" to STR),
            "CsSealedUnion" to bindingsOf(
                "state.shape" to PRESENCE,
                "state.shape.kind" to STR,
                "state.shape.radius" to NUM,
                "state.shape.side" to NUM,
            ),
            "CsSearched" to bindingsOf("state.body" to STR, "state.code" to STR_IDX),
            "CsTree" to bindingsOf("state.node" to PRESENCE),
            "CsTupleUnion" to bindingsOf(
                "state.piece" to PRESENCE,
                "state.piece.Item" to PRESENCE,
                "state.piece.Item.file" to ITEM_NUM,
                "state.piece.Item.rank" to ITEM_NUM,
            ),
            "CsUnwrapped" to bindingsOf("state.own" to STR, "state.p_a" to STR, "state.p_b" to NUM),
            "CsWords" to bindingsOf("state.label" to STR, "state.priority" to STR),
            "OrderState" to bindingsOf(
                "state.address" to PRESENCE,
                "state.address.city" to STR,
                "state.address.street" to STR,
                "state.backupPhone" to STR,
                "state.buyer" to STR,
                "state.buyerId" to STR,
                "state.createdAt" to EPOCH,
                "state.currency" to STR,
                "state.email" to STR,
                "state.lines" to ELEM_SCOPE,
                "state.lines.Item" to PRESENCE,
                "state.lines.Item.quantity" to ITEM_DEC,
                "state.lines.Item.sku" to ITEM_STR,
                "state.note" to STR,
                "state.paid" to DEC,
                "state.password" to STR,
                "state.phone" to STR,
                "state.placedAt" to PRESENCE,
                "state.productIds" to ITEM_STR,
                "state.productIds.Item" to ITEM_STR,
                "state.rate" to DEC,
                "state.shippedAt" to STR,
                "state.shipping" to PRESENCE,
                "state.shipping.city" to STR,
                "state.shipping.street" to STR,
                "state.timeout" to NUM,
                "state.tip" to DEC,
                "state.token" to STR,
                "state.total" to DEC,
            ),
        )
    }
}
