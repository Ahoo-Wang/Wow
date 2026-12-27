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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.SchemaDialect.Role
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.descriptor.QueryModelDescriptor
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.memory.InMemoryQueryStorageAdapter
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.node.ObjectNode
import java.io.File

/**
 * Holds the query side ([ManifestQuerySchemaSource], [QueryModelSchema.describe], [PayloadMasks]) to every golden
 * dialect fragment under `compiler/manifest-tools/src/test/resources/dialect/golden` (#10368):
 * - each golden fragment produces the exact expected `state.*` field signatures (never vacuous system fields);
 * - [PayloadMasks] actually masks sensitive state fields (`CsMasked`, `OrderState`) and strips `writeOnly` fields
 *   (`CsAccess`) while preserving plain fields;
 * - every non-document keyword of [SchemaDialect.KEYWORDS] is classified as read (dropping it at subschema positions
 *   produces a differing read — never silently treating an arbitrary exception as proof) or unread (dropping it
 *   succeeds with identical output on every golden).
 */
class GoldenFragmentsTest {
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
    fun `every golden fragment has an explicit state-field expectation and expected refusals match existing goldens`() {
        EXPECTED_STATE_FIELDS.keys.assert().containsExactlyInAnyOrderElementsOf(goldens.keys)
        EXPECTED_REFUSALS.keys.assert().isSubsetOf(goldens.keys)
    }

    @TestFactory
    fun `the query side reads every golden fragment with exact state fields and masks sensitive or write-only values`(): List<DynamicTest> =
        goldens.entries.map { (name, defs) ->
            DynamicTest.dynamicTest(name) {
                val expectedRefusal = EXPECTED_REFUSALS[name]
                val outcome = runCatching { readSnapshot(defs) }
                if (expectedRefusal != null) {
                    val error = outcome.exceptionOrNull()
                    requireNotNull(error) { "$name was expected to be refused with '$expectedRefusal' but succeeded" }
                    error.message.orEmpty().assert().contains(expectedRefusal)
                } else {
                    val snapshot = outcome.getOrThrow()
                    val actualState = snapshot.schema.definition.values.entries
                        .map { (path, value) -> renderPath(path) to fieldSig(value) }
                        .filter { (path, _) -> path.startsWith("state.") }
                        .toMap()
                        .toSortedMap()
                    actualState.assert().describedAs("$name state.* signatures")
                        .isEqualTo(EXPECTED_STATE_FIELDS.getValue(name).toSortedMap())
                    assertMasking(name, snapshot)
                }
            }
        }

    @Test
    fun `every non-document dialect keyword is classified as query-read or query-unread, and dropping proves it`() {
        val allKeywords = SchemaDialect.KEYWORDS.keys - SchemaDialect.keywords(Role.DOCUMENT).toSet()
        (READ_KEYWORDS + UNREAD_KEYWORDS).assert().containsExactlyInAnyOrderElementsOf(allKeywords)
        (READ_KEYWORDS intersect UNREAD_KEYWORDS).assert().isEmpty()

        val accepted = goldens.filterKeys { it !in EXPECTED_REFUSALS }
        val baseline = accepted.mapValues { (name, defs) -> fingerprintOf(name, defs) }

        val readNoEffect = mutableListOf<String>()
        val unreadHadEffect = mutableListOf<String>()
        val unexpectedErrors = mutableListOf<String>()
        for (keyword in allKeywords) {
            var changed = false
            for ((name, defs) in accepted) {
                val stripped = stripKeyword(defs, keyword)
                if (stripped == defs) continue
                val expectedError = EXPECTED_STRIP_REFUSALS[name to keyword]
                val attempt = runCatching { fingerprintOf(name, stripped) }
                if (expectedError != null) {
                    val error = attempt.exceptionOrNull()
                    requireNotNull(error) { "Stripping $keyword from $name should have failed with '$expectedError'" }
                    error.message.orEmpty().assert().contains(expectedError)
                    changed = true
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
        readNoEffect.assert().describedAs("READ_KEYWORDS whose removal changed nothing").isEmpty()
        unreadHadEffect.assert().describedAs("UNREAD_KEYWORDS whose removal changed output").isEmpty()

        // Also prove x-wow-sensitive itself (without x-wow-mask) changes mask level & revealsDisplay behavior.
        val csMaskedNoMask = stripKeyword(goldens.getValue("CsMasked"), "x-wow-mask")
        val csMaskedPlain = stripKeyword(csMaskedNoMask, "x-wow-sensitive")
        fingerprintOf("CsMasked", csMaskedNoMask).assert().isNotEqualTo(fingerprintOf("CsMasked", csMaskedPlain))
        val pinRule = readSnapshot(csMaskedNoMask).schema.definition.values.entries
            .single { renderPath(it.key) == "state.pin" }.value.maskRule
        pinRule?.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
    }

    private data class ReadSnapshot(
        val type: AggregateType,
        val descriptor: QueryModelDescriptor,
        val schema: QueryModelSchema,
        val masks: PayloadMasks,
    )

    private fun readSnapshot(defs: Map<String, Any?>): ReadSnapshot {
        val (type, manifest) = manifestOf(defs)
        val source = ManifestQuerySchemaSource(manifest, ManifestFixtures.STRATEGIES)
        val schema = runBlocking {
            DefaultQueryModelSchemaProvider(
                QuerySchemaContext(QueryModelRef.Snapshot(type)),
                listOf(source),
                InMemoryQueryStorageAdapter,
            ).schema()
        }
        val descriptor = schema.describe(null, null)
        val masks = PayloadMasks(manifest, strategies = ManifestFixtures.STRATEGIES).apply { requireCompiled() }
        return ReadSnapshot(type, descriptor, schema, masks)
    }

    private fun assertMasking(name: String, snapshot: ReadSnapshot) {
        when (name) {
            "CsMasked" -> {
                val raw = WowJson.mapper.readTree("""{"note":"keep-me","opensAt":"09:30:00","pin":"secret-pin"}""")
                val expected = WowJson.mapper.readTree("""{"note":"keep-me","opensAt":"09:30:00","pin":"**********"}""")
                snapshot.masks.state(snapshot.type, raw.deepCopy(), revealsDisplay = false).assert().isEqualTo(expected)
                snapshot.masks.state(snapshot.type, raw.deepCopy(), revealsDisplay = true).assert().isEqualTo(expected)
            }
            "CsAccess" -> {
                val raw = WowJson.mapper.readTree("""{"r":"visible","w":"write-only-secret"}""")
                val expected = WowJson.mapper.readTree("""{"r":"visible"}""")
                snapshot.masks.event(snapshot.type, "Note", 1, raw.deepCopy(), revealsDisplay = false)
                    .assert().isEqualTo(expected)
                snapshot.masks.event(snapshot.type, "Note", 1, raw.deepCopy(), revealsDisplay = true)
                    .assert().isEqualTo(expected)
            }
            "OrderState" -> {
                snapshot.masks.state(snapshot.type, orderStateSample(), revealsDisplay = false)
                    .assert().isEqualTo(expectedOrderState(revealsDisplay = false))
                snapshot.masks.state(snapshot.type, orderStateSample(), revealsDisplay = true)
                    .assert().isEqualTo(expectedOrderState(revealsDisplay = true))
            }
        }
    }

    private fun expectedOrderState(revealsDisplay: Boolean): ObjectNode = orderStateSample().apply {
        (get("address") as ObjectNode).put("street", "*******")
        (get("shipping") as ObjectNode).put("street", "*******")
        put("backupPhone", "***********")
        put("password", "***********")
        put("token", "**********")
        if (!revealsDisplay) {
            put("email", "[redacted]")
            put("phone", "138****8000")
        }
    }

    private fun fingerprintOf(name: String, defs: Map<String, Any?>): String {
        val snapshot = readSnapshot(defs)
        val descriptorJson = WowJson.mapper.writeValueAsString(snapshot.descriptor)
        val values = snapshot.schema.definition.values.entries
            .sortedBy { it.key.toString() }
            .joinToString("\n") { (path, value) -> valueSummary(path.toString(), value) }
        val indexes = snapshot.schema.definition.indexes.joinToString("\n") { it.toString() }
        val aliases = snapshot.schema.definition.aliases.entries
            .sortedBy { it.key.path }
            .joinToString("\n") { "${it.key.path}=${it.value.path}" }
        val maskedPayload = when (name) {
            "CsMasked" -> {
                val raw = WowJson.mapper.readTree("""{"note":"keep-me","opensAt":"09:30:00","pin":"secret-pin"}""")
                listOf(false, true).joinToString("|") { reveal ->
                    snapshot.masks.state(snapshot.type, raw.deepCopy(), revealsDisplay = reveal).toString()
                }
            }
            "CsAccess" -> {
                val raw = WowJson.mapper.readTree("""{"r":"visible","w":"write-only-secret"}""")
                snapshot.masks.event(snapshot.type, "Note", 1, raw, revealsDisplay = false).toString()
            }
            "OrderState" -> listOf(false, true).joinToString("|") { reveal ->
                snapshot.masks.state(snapshot.type, orderStateSample(), revealsDisplay = reveal).toString()
            }
            else -> ""
        }
        return listOf(descriptorJson, values, indexes, aliases, maskedPayload).joinToString("\n---\n")
    }

    private fun orderStateSample(): ObjectNode = WowJson.mapper.readTree(
        """
        {
          "address":{"city":"Shanghai","street":"Nanjing"},
          "backupPhone":"13900139000",
          "buyer":"Alice",
          "buyerId":"u-1",
          "createdAt":1700000000000,
          "currency":"CNY",
          "email":"alice@example.com",
          "lines":[{"quantity":2,"sku":"SKU-1"}],
          "note":"plain-note",
          "paid":1000,
          "password":"pass-secret",
          "phone":"13800138000",
          "placedAt":"2026-01-01",
          "productIds":["p-1"],
          "rate":1.25,
          "shippedAt":"2026-01-02T10:00:00Z",
          "shipping":{"city":"Beijing","street":"Changan"},
          "timeout":30,
          "tip":5.0,
          "token":"tok-secret",
          "total":100.0
        }
        """.trimIndent(),
    ) as ObjectNode

    private fun renderPath(path: QueryPathTemplate): String = path.segments.joinToString(".") { segment ->
        when (segment) {
            is QueryPathSegment.Property -> segment.name
            is QueryPathSegment.Key -> "*"
            else -> segment.toString()
        }
    }

    private fun fieldSig(v: QueryValueSchema): String {
        val types = v.valueTypes.map { it.toString() }.sorted().joinToString(",")
        val extra = buildList {
            v.maskRule?.let { add("mask=${it.level}:${it.mask}") }
            v.enumValues?.let { values -> add("enum=${values.map { it.toString() }.sorted()}") }
            if (v.alternatives.isNotEmpty()) {
                val alts = v.alternatives.map {
                    "${it.kind.name}[${it.valueTypes.map { t -> t.toString() }.sorted().joinToString(",")}]"
                }.sorted()
                add("alts=$alts")
            }
        }.joinToString(" ")
        val base = "${v.kind.name}[$types] nullable=${v.nullable} required=${v.required} semantic=${v.semanticType}"
        return if (extra.isEmpty()) base else "$base $extra"
    }

    private fun valueSummary(path: String, v: QueryValueSchema): String = listOf(
        path,
        fieldSig(v),
        v.title,
        v.description,
        v.maskRule?.let { "${it.level}:${it.mask}" },
        v.deprecated,
        v.text,
        v.bigInteger,
        v.enumValues?.map { it.toString() },
        v.enumDescriptions.entries.sortedBy { it.key.toString() }.map { "${it.key}=${it.value}" },
        v.declaredNames?.sorted(),
        v.alternatives.size,
    ).joinToString("|")

    private fun manifestOf(defs: Map<String, Any?>): Pair<AggregateType, Manifest> {
        val isPlan = "shop.plan" in defs
        val aggregate = if (isPlan) "plan" else "order"
        val stateKey = if (isPlan) "shop.plan" else "shop.order"
        val commands = if ("shop.plan.Note" in defs) {
            listOf(CommandManifest("Note", schema = Manifest.schemaRef("shop.plan.Note")))
        } else {
            emptyList()
        }
        val events = buildList {
            if ("shop.plan.Noted" in defs) add(EventManifest("Noted", schema = Manifest.schemaRef("shop.plan.Noted")))
            if ("shop.plan.Note" in defs) add(EventManifest("Note", schema = Manifest.schemaRef("shop.plan.Note")))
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

    /** Strips [keyword] only from subschema positions, never inside keyword values such as `x-wow-temporal`. */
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
        val CHILD_SHAPES: Map<String, String> = SchemaDialect.childShapes()
        val EXPECTED_REFUSALS: Map<String, String> = emptyMap()

        /** Strip operations that intentionally violate a schema invariant rather than producing a valid alternate schema. */
        val EXPECTED_STRIP_REFUSALS: Map<Pair<String, String>, String> = mapOf(
            ("CsMasked" to "type") to "no known type",
            ("CsSearched" to "type") to "requires a string",
            ("OrderState" to "type") to "no known type",
            ("OrderState" to "items") to "semantic type requires a scalar field",
            ("CsMasked" to "x-wow-sensitive") to "x-wow-mask",
            ("OrderState" to "x-wow-sensitive") to "x-wow-mask",
        )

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
            "writeOnly",
            "x-wow-class",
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
            "x-wow-given-up",
            "x-wow-json-alias",
            "x-wow-json-reader",
            "x-wow-type-id",
        )

        val EXPECTED_STATE_FIELDS: Map<String, Map<String, String>> = mapOf(
            "CsAccess" to mapOf("state.id" to "SCALAR[string] nullable=false required=false semantic=null"),
            "CsBean" to mapOf(
                "state.a" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.b" to "SCALAR[integer] nullable=false required=true semantic=null",
            ),
            "CsBounds" to mapOf(
                "state.aboveZero" to "SCALAR[integer] nullable=false required=true semantic=null",
                "state.attrs" to "OBJECT[object] nullable=false required=true semantic=null",
                "state.attrs.*" to "SCALAR[string] nullable=false required=false semantic=null",
                "state.belowZero" to "SCALAR[integer] nullable=false required=true semantic=null",
                "state.code" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.count" to "SCALAR[integer] nullable=false required=true semantic=null",
                "state.sku" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.tags" to "ARRAY[] nullable=false required=true semantic=null",
                "state.tags.Item" to "SCALAR[string] nullable=false required=false semantic=null",
            ),
            "CsComputed" to mapOf(
                "state.count" to "SCALAR[integer] nullable=false required=true semantic=null",
                "state.doubled" to "SCALAR[integer] nullable=false required=true semantic=null",
            ),
            "CsContainer" to mapOf(
                "state.array" to "ARRAY[] nullable=false required=true semantic=null",
                "state.array.Item" to "OBJECT[object] nullable=false required=false semantic=null",
                "state.array.Item.a" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.array.Item.b" to "SCALAR[integer] nullable=false required=true semantic=null",
                "state.beans" to "ARRAY[] nullable=false required=true semantic=null",
                "state.beans.Item" to "OBJECT[object] nullable=false required=false semantic=null",
                "state.beans.Item.a" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.beans.Item.b" to "SCALAR[integer] nullable=false required=true semantic=null",
                "state.counts" to "OBJECT[object] nullable=false required=true semantic=null",
                "state.counts.*" to "SCALAR[integer] nullable=false required=false semantic=null",
                "state.indexed" to "ARRAY[] nullable=false required=true semantic=null",
                "state.indexed.Item" to "SCALAR[string] nullable=false required=false semantic=null",
                "state.ints" to "ARRAY[] nullable=false required=true semantic=null",
                "state.ints.Item" to "SCALAR[integer] nullable=false required=false semantic=null",
                "state.names" to "ARRAY[] nullable=false required=true semantic=null",
                "state.names.Item" to "SCALAR[string] nullable=false required=false semantic=null",
                "state.tags" to "ARRAY[] nullable=false required=true semantic=null",
                "state.tags.Item" to "SCALAR[string] nullable=false required=false semantic=null",
            ),
            "CsDeclared" to mapOf(
                "state.slot" to "UNION[] nullable=false required=true semantic=null alts=[SCALAR[integer], SCALAR[string]]",
            ),
            "CsEnum" to mapOf("state.letter" to """SCALAR[string] nullable=false required=true semantic=null enum=["A", "B"]"""),
            "CsIgnoral" to mapOf("state.a" to "SCALAR[string] nullable=false required=true semantic=null"),
            "CsInclusion" to mapOf("state.a" to "SCALAR[string] nullable=true required=false semantic=null"),
            "CsKeyed" to mapOf(
                "state.entries" to "OBJECT[object] nullable=false required=true semantic=null",
                "state.entries.*" to "SCALAR[integer] nullable=false required=false semantic=null",
            ),
            "CsMasked" to mapOf(
                "state.note" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.opensAt" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.pin" to "SCALAR[string] nullable=false required=true semantic=null mask=CONFIDENTIAL:Keep(prefix=0, suffix=0)",
            ),
            "CsOpenObject" to mapOf(
                "state.*" to "UNKNOWN[] nullable=true required=false semantic=null",
                "state.a" to "SCALAR[string] nullable=false required=true semantic=null",
            ),
            "CsReading" to mapOf("state.id" to "SCALAR[string] nullable=false required=false semantic=null"),
            "CsReference" to mapOf(
                "state.atomic" to "SCALAR[string] nullable=true required=false semantic=null",
                "state.optional" to "SCALAR[string] nullable=true required=false semantic=null",
            ),
            "CsRename" to mapOf(
                "state.foo_bar" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.x" to "SCALAR[string] nullable=false required=true semantic=null",
            ),
            "CsSealedUnion" to mapOf(
                "state.shape" to "UNION[] nullable=false required=true semantic=null alts=[OBJECT[object], OBJECT[object]]",
                "state.shape.kind" to "UNION[] nullable=true required=false semantic=null alts=[SCALAR[string], SCALAR[string]]",
                "state.shape.radius" to "SCALAR[integer] nullable=false required=true semantic=null",
                "state.shape.side" to "SCALAR[integer] nullable=false required=true semantic=null",
            ),
            "CsSearched" to mapOf(
                "state.body" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.code" to "SCALAR[string] nullable=false required=true semantic=null",
            ),
            "CsTree" to mapOf("state.node" to "UNKNOWN[] nullable=true required=true semantic=null"),
            "CsTupleUnion" to mapOf(
                "state.piece" to "UNION[] nullable=false required=true semantic=null alts=[ARRAY[], ARRAY[]]",
                "state.piece.Item" to "UNION[] nullable=false required=false semantic=null alts=[UNION[], UNION[]]",
                "state.piece.Item.file" to "SCALAR[integer] nullable=false required=true semantic=null",
                "state.piece.Item.rank" to "SCALAR[integer] nullable=false required=true semantic=null",
            ),
            "CsUnwrapped" to mapOf(
                "state.own" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.p_a" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.p_b" to "SCALAR[integer] nullable=false required=true semantic=null",
            ),
            "CsWords" to mapOf(
                "state.label" to "SCALAR[string] nullable=false required=false semantic=null",
                "state.priority" to """SCALAR[string] nullable=false required=false semantic=null enum=["HIGH", "LOW"]""",
            ),
            "OrderState" to mapOf(
                "state.address" to "OBJECT[object] nullable=false required=true semantic=null",
                "state.address.city" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.address.street" to "SCALAR[string] nullable=false required=true semantic=null mask=CONFIDENTIAL:Keep(prefix=0, suffix=0)",
                "state.backupPhone" to "SCALAR[string] nullable=false required=true semantic=null mask=CONFIDENTIAL:Keep(prefix=0, suffix=0)",
                "state.buyer" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.buyerId" to "SCALAR[string] nullable=false required=true semantic=Reference(contextName=shop, aggregateName=member, contextNameField=null, aggregateNameField=null, tenantField=null)",
                "state.createdAt" to "SCALAR[integer] nullable=false required=true semantic=Epoch(timeUnit=SECONDS)",
                "state.currency" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.email" to "SCALAR[string] nullable=true required=false semantic=null mask=DISPLAY:Strategy(name=me.ahoo.wow.manifest.tools.QueryKeywordsTest\$Redact)",
                "state.lines" to "ARRAY[] nullable=false required=true semantic=null",
                "state.lines.Item" to "OBJECT[object] nullable=false required=false semantic=null",
                "state.lines.Item.quantity" to "SCALAR[decimal] nullable=false required=true semantic=Decimal(scale=3)",
                "state.lines.Item.sku" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.note" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.paid" to "SCALAR[decimal] nullable=false required=true semantic=Money(currency=null, currencyField=currency, scale=2)",
                "state.password" to "SCALAR[string] nullable=false required=true semantic=null mask=CONFIDENTIAL:Keep(prefix=0, suffix=0)",
                "state.phone" to "SCALAR[string] nullable=false required=true semantic=null mask=DISPLAY:Keep(prefix=3, suffix=4)",
                "state.placedAt" to "SCALAR[string] nullable=false required=true semantic=Date",
                "state.productIds" to "ARRAY[] nullable=false required=true semantic=null",
                "state.productIds.Item" to "SCALAR[string] nullable=false required=false semantic=Reference(contextName=catalog, aggregateName=product, contextNameField=null, aggregateNameField=null, tenantField=null)",
                "state.rate" to "SCALAR[decimal] nullable=false required=true semantic=Decimal(scale=4)",
                "state.shippedAt" to "SCALAR[string] nullable=true required=false semantic=Formatted(pattern=yyyy-MM-dd HH:mm:ss)",
                "state.shipping" to "OBJECT[object] nullable=true required=false semantic=null",
                "state.shipping.city" to "SCALAR[string] nullable=false required=true semantic=null",
                "state.shipping.street" to "SCALAR[string] nullable=false required=true semantic=null mask=CONFIDENTIAL:Keep(prefix=0, suffix=0)",
                "state.timeout" to "SCALAR[integer] nullable=false required=true semantic=TimeSpan(timeUnit=SECONDS)",
                "state.tip" to "SCALAR[decimal] nullable=false required=true semantic=Money(currency=JPY, currencyField=null, scale=1)",
                "state.token" to "SCALAR[string] nullable=false required=true semantic=null mask=CONFIDENTIAL:Keep(prefix=0, suffix=0)",
                "state.total" to "SCALAR[decimal] nullable=false required=true semantic=Money(currency=CNY, currencyField=null, scale=2)",
            ),
        )
    }
}
