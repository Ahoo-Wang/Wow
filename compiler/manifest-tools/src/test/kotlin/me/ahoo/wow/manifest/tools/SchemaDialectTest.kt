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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.ManifestSchema
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.SchemaDialect.Role
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import java.io.File

/**
 * The dialect of the Manifest's `$defs` ([SchemaDialect]) is closed against the writer, the readers, and the shipped
 * validator (#10490):
 *
 * - the published `manifest.schema.json` `Schema` definition allows exactly the dialect's non-document keywords;
 * - every keyword a schema reader of the Manifest tools classes is the dialect's;
 * - the golden fragments, a definition of each shape the writer describes, are what the writer writes today, and they
 *   pass [SchemaDialect.problems];
 * - every Manifest of the repository passes [SchemaDialect.problems] in its `$defs`, but for an exact list of known
 *   failures, which fails once an entry stops failing.
 */
class SchemaDialectTest {
    private val mapper = jacksonObjectMapper()

    /** What the shipped dialect rule says of [definition]. */
    private fun failures(definition: Any?): List<String> = SchemaDialect.problems(definition)

    @Test
    fun `the published Schema definition allows the dialect's keywords, the document's aside`() {
        val defs = ManifestSchema.schema.getValue("\$defs") as Map<*, *>
        val schema = (defs["Schema"] as Map<*, *>)["properties"] as Map<*, *>
        schema.keys.assert().containsExactlyInAnyOrderElementsOf(
            SchemaDialect.KEYWORDS.keys - SchemaDialect.keywords(Role.DOCUMENT).toSet(),
        )
    }

    @Test
    fun `the dialect rule refuses a keyword outside the dialect and a value the writer does not write`() {
        val definition = mapOf(
            "type" to "object",
            "properties" to mapOf("pin" to mapOf("type" to "text", "x-wow-sensitive" to mapOf("level" to "secret"))),
            "x-wow-later" to true,
        )
        failures(definition).assert().hasSize(3)
        failures(definition).joinToString("\n").assert()
            .contains("properties.pin.type", "properties.pin.x-wow-sensitive.level", "x-wow-later")
    }

    @Test
    fun `the golden fragments carry every keyword of the dialect but an exact list`() {
        val carried = goldens.flatMap { type ->
            val text = requireNotNull(javaClass.getResource("$GOLDEN/${type.simpleName}.json")).readText()
            mapper.readValue<Map<String, Any?>>(text).values.flatMap(::keywordsIn)
        }.toSet()
        (SchemaDialect.KEYWORDS.keys - SchemaDialect.keywords(Role.DOCUMENT).toSet() - carried).assert()
            .containsExactlyInAnyOrderElementsOf(UNCARRIED)
    }

    @Test
    fun `every keyword a schema reader of the Manifest tools classes is the dialect's`() {
        val classed = SchemaShapes.LOWER_BOUNDS + SchemaShapes.UPPER_BOUNDS + SchemaShapes.ANNOTATIONS +
            SchemaShapes.CONTAINED.keys + SchemaShapes.BRANCHES + SensitiveSchemas.WALKED +
            SchemaCompatibility.SHAPES + SchemaCompatibility.HANDLED + SchemaCompatibility.IGNORED +
            SchemaCompatibility.CONSTRAINTS + SchemaCompatibility.QUERY_SEMANTICS
        classed.assert().isSubsetOf(SchemaDialect.KEYWORDS.keys)
    }

    @Test
    fun `the readers that look for a value's shape miss none of its keywords`() {
        val shaping = SchemaDialect.keywords(Role.REFERENCE, Role.SHAPE, Role.POSITION, Role.PART, Role.ALTERNATIVE)
        (shaping - SchemaCompatibility.SHAPES).assert().isEmpty()
        val atPath = SchemaDialect.keywords(Role.POSITION, Role.PART, Role.ALTERNATIVE).toSet()
        SensitiveSchemas.BRANCHES.toSet().assert().containsAll(atPath)
        SensitiveSchemas.WALKED.assert().containsAll(atPath + SchemaDialect.keywords(Role.REFERENCE))
    }

    /**
     * The fixtures of each shape the writer describes, whose definitions the golden fragments hold, and a state of every
     * query keyword. A union of a type id with no subtypes listed and a value written by its own member are not among
     * them: the writer refuses the one and asks the module for the other's schema.
     */
    private val goldens = listOf(
        CsBean::class.java,
        CsRename::class.java,
        CsIgnoral::class.java,
        CsInclusion::class.java,
        CsAccess::class.java,
        CsEnum::class.java,
        CsContainer::class.java,
        CsReference::class.java,
        CsSealedUnion::class.java,
        CsTupleUnion::class.java,
        CsUnwrapped::class.java,
        CsOpenObject::class.java,
        CsTree::class.java,
        QueryKeywordsTest.OrderState::class.java,
        CsWords::class.java,
        CsBounds::class.java,
        CsComputed::class.java,
        CsKeyed::class.java,
        CsReading::class.java,
        CsSearched::class.java,
        CsDeclared::class.java,
        CsMasked::class.java,
    )

    /** The fixtures whose write-only property a command's body carries and a state's snapshot does not (#9143). */
    private val commands = setOf(CsAccess::class.java)

    /** The fixtures whose reader-side restriction (`@JsonIncludeProperties`) belongs on an event (#9181). */
    private val events = setOf(CsReading::class.java)

    /** Declared overrides carrying dialect keywords the generator does not emit today (`oneOf`, `allOf`, `examples`, `deprecated`, `multipleOf`). */
    private val overrides = mapOf(
        CsCustomSlot::class.java.name to
            """{"oneOf":[{"allOf":[{"type":"integer","format":"int32","multipleOf":5,"examples":[5,10],"deprecated":true},{"type":"integer","format":"int32","multipleOf":10}]},{"type":"string"}]}""",
    )

    /** The definitions the writer writes for [type]'s fragment, keyed as in `$defs`: a state's, command's, or event's. */
    private fun written(type: Class<*>): Map<String, Any?> {
        val fragment = when (type) {
            in commands -> SchemaIntrospectorFixtures.commandFragment(type)
            in events -> SchemaIntrospectorFixtures.eventFragment(type)
            else -> QueryKeywordsTest.fragment(type)
        }
        val activeOverrides = if (type == CsDeclared::class.java) overrides else emptyMap()
        val defs = SchemaIntrospector(javaClass.classLoader, activeOverrides).complete(fragment).defs
        return mapper.readValue(mapper.writeValueAsString(defs))
    }

    @TestFactory
    fun `each golden fragment is what the writer writes, and satisfies the closed dialect`(): List<DynamicTest> =
        goldens.map { type ->
            DynamicTest.dynamicTest(type.simpleName) {
                val written = written(type)
                val goldenFile = File("src/test/resources$GOLDEN/${type.simpleName}.json")
                if (System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)) {
                    goldenFile.parentFile.mkdirs()
                    goldenFile.writeText(ManifestJson.pretty(written) + "\n")
                }
                val resource = javaClass.getResource("$GOLDEN/${type.simpleName}.json")
                if (resource == null) {
                    // A fixture without its golden: what the writer writes is left in the build, to be checked in.
                    File("build/dialect-golden/${type.simpleName}.json").apply { parentFile.mkdirs() }
                        .writeText(ManifestJson.pretty(written) + "\n")
                }
                requireNotNull(
                    resource
                ) { "the golden fragment of ${type.simpleName}, written to build/dialect-golden" }
                val golden: Map<String, Any?> = mapper.readValue(goldenFile.readText())
                written.assert().describedAs(ManifestJson.pretty(written)).isEqualTo(golden)
                golden.flatMap { (key, definition) -> failures(definition).map { "$key: $it" } }.assert().isEmpty()
                if (type != CsDeclared::class.java) {
                    canonicalProblems(golden).assert().describedAs(type.simpleName).isEmpty()
                }
            }
        }

    @Test
    fun `the canonical spelling check refuses every legacy spelling`() {
        // 1. Inlined class object inside a property.
        canonicalProblems(
            mapOf(
                "shop.State" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "item" to mapOf(
                            "type" to "object",
                            "properties" to mapOf("sku" to mapOf("type" to "string")),
                            "x-wow-class" to "shop.Item",
                        ),
                    ),
                    "x-wow-class" to "shop.State",
                ),
            ),
        ).assert().isNotEmpty()
        // 2. Empty class without properties.
        canonicalProblems(
            mapOf("shop.Empty" to mapOf("type" to "object", "x-wow-class" to "shop.Empty")),
        ).assert().isNotEmpty()
        // 3. One-value enum written as const.
        canonicalProblems(
            mapOf("shop.Only" to mapOf("type" to "string", "const" to "ONLY", "x-wow-class" to "shop.Only")),
        ).assert().isNotEmpty()
        // 4. One-subtype union or unwrapped member written with allOf.
        canonicalProblems(
            mapOf(
                "shop.Union" to mapOf(
                    "allOf" to listOf(mapOf("\$ref" to "#/\$defs/shop.Sub")),
                    "x-wow-class" to "shop.Union",
                ),
            ),
        ).assert().isNotEmpty()
        // 5. Union without x-wow-type-id.
        canonicalProblems(
            mapOf(
                "shop.Union" to mapOf(
                    "anyOf" to listOf(mapOf("\$ref" to "#/\$defs/shop.A"), mapOf("\$ref" to "#/\$defs/shop.B")),
                    "x-wow-class" to "shop.Union",
                ),
            ),
        ).assert().isNotEmpty()
        // 6. Inlined enum inside a property.
        canonicalProblems(
            mapOf(
                "shop.State" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "status" to mapOf(
                            "type" to "string",
                            "enum" to listOf("OPEN"),
                            "x-wow-class" to "shop.Status",
                        ),
                    ),
                    "x-wow-class" to "shop.State",
                ),
            ),
        ).assert().isNotEmpty()
    }

    @Test
    fun `every Manifest of the repository satisfies the closed dialect in its definitions, but the known failures`() {
        val root = File(requireNotNull(System.getProperty(SelfComparisonTest.ROOT)))
        val found = root.walkTopDown()
            .onEnter { it.name !in SelfComparisonTest.SKIPPED }
            .filter(SelfComparisonTest::isManifest)
            // A fixture of a refusal (a malformed Manifest, another format) is not one the writer wrote.
            .filter { runCatching { ManifestJson.read(it) }.isSuccess }
            .associateBy { it.relativeTo(root).invariantSeparatorsPath }
            .toSortedMap()
        found.keys.assert().contains("examples/eshop/ordering/ordering-server/manifest/baseline.json")
        val definitions = found.mapValues { (_, file) ->
            (mapper.readValue<Map<String, Any?>>(file)["\$defs"] as? Map<*, *>).orEmpty()
        }
        definitions.values.sumOf { it.size }.assert().isGreaterThan(found.size)
        definitions.flatMap { (path, defs) ->
            defs.flatMap { (key, definition) -> failures(definition).map { "$path: $key: $it" } }
        }.assert().containsExactlyInAnyOrderElementsOf(KNOWN_FAILURES)
        found.filterKeys { it.endsWith("manifest/baseline.json") }.forEach { (path, _) ->
            @Suppress("UNCHECKED_CAST")
            val defs = definitions.getValue(path) as Map<String, Any?>
            canonicalProblems(defs).assert().describedAs(path).isEmpty()
        }
    }

    private companion object {
        const val GOLDEN = "/dialect/golden"

        /** Verifies canonical #10484 spellings across generated `$defs` (refusing inlined classes/enums/unions, empty objects without `properties`, non-type-id `const`, `allOf`, and unions lacking `x-wow-type-id`). */
        fun canonicalProblems(defs: Map<String, Any?>): List<String> {
            val out = mutableListOf<String>()
            defs.forEach { (key, raw) ->
                val def = raw as? Map<*, *> ?: return@forEach
                checkCanonical(def, key, isRoot = true, parentClass = def[SchemaDialect.CLASS] as? String, out = out)
            }
            return out
        }

        private fun checkCanonical(
            node: Map<*, *>,
            path: String,
            isRoot: Boolean,
            parentClass: String?,
            out: MutableList<String>,
        ) {
            val nodeClass = node[SchemaDialect.CLASS] as? String
            val anyOf = node["anyOf"] as? List<*>
            checkCanonicalNode(node, path, isRoot, parentClass, nodeClass, anyOf, out)
            checkCanonicalChildren(node, path, nodeClass, anyOf, out)
        }

        private fun checkCanonicalNode(
            node: Map<*, *>,
            path: String,
            isRoot: Boolean,
            parentClass: String?,
            nodeClass: String?,
            anyOf: List<*>?,
            out: MutableList<String>,
        ) {
            if ("allOf" in node) out += "$path uses allOf"
            if ("const" in node && (node["const"] !is String || SchemaDialect.CLASS in node)) {
                out += "$path uses const outside a string type id"
            }
            if (node["type"] == "object" && nodeClass != null && "properties" !in node) {
                out += "$path is a class object without properties"
            }
            if (anyOf != null && !isNullablePair(anyOf) && SchemaDialect.TYPE_ID !in node) {
                out += "$path is a union without ${SchemaDialect.TYPE_ID}"
            }
            if (!isRoot && nodeClass != null && isForbiddenInline(node, parentClass, nodeClass, anyOf)) {
                out += "$path inlines class/enum/union $nodeClass instead of referencing \$defs"
            }
        }

        private fun isNullablePair(anyOf: List<*>): Boolean =
            anyOf.size == 2 && anyOf.any { (it as? Map<*, *>)?.get("type") == "null" }

        private fun isForbiddenInline(
            node: Map<*, *>,
            parentClass: String?,
            nodeClass: String,
            anyOf: List<*>?,
        ): Boolean {
            val isWrapperBody = parentClass != null && nodeClass == parentClass
            val isPlatformScalar = node["type"] != "object" && "enum" !in node && anyOf == null && "properties" !in node
            return !isWrapperBody && !isPlatformScalar
        }

        private fun checkCanonicalChildren(
            node: Map<*, *>,
            path: String,
            nodeClass: String?,
            anyOf: List<*>?,
            out: MutableList<String>,
        ) {
            (node["properties"] as? Map<*, *>)?.forEach { (prop, child) ->
                (child as? Map<*, *>)?.let { checkCanonical(it, "$path.$prop", false, nodeClass, out) }
            }
            (node["items"] as? Map<*, *>)?.let { checkCanonical(it, "$path[]", false, null, out) }
            (node["additionalProperties"] as? Map<*, *>)?.let { checkCanonical(it, "$path{}", false, null, out) }
            (node["prefixItems"] as? List<*>)?.forEachIndexed { idx, child ->
                (child as? Map<*, *>)?.let { checkCanonical(it, "$path[$idx]", false, nodeClass, out) }
            }
            anyOf?.forEachIndexed { idx, child ->
                (child as? Map<*, *>)?.let { checkCanonical(it, "$path.anyOf[$idx]", false, nodeClass, out) }
            }
        }

        /** Each known failure: the Manifest, the definition, and where and by which keyword it fails. */
        val KNOWN_FAILURES = listOf<String>()

        /**
         * The dialect's keywords no golden fragment carries yet. Kept empty (#10368) so any newly added dialect
         * keyword fails until a golden fragment carries it.
         */
        val UNCARRIED = emptyList<String>()

        private val CHILD_SHAPES = SchemaDialect.childShapes()

        /** The schema keywords a schema carries at subschema positions only (never inside keyword values like `x-wow-temporal`). */
        fun keywordsIn(node: Any?): Set<String> = when (node) {
            is Map<*, *> -> node.flatMap { (key, value) ->
                val name = "$key"
                val inner = when (CHILD_SHAPES[name]) {
                    "one" -> keywordsIn(value)
                    "list" -> (value as? List<*>).orEmpty().flatMap(::keywordsIn)
                    "named" -> (value as? Map<*, *>).orEmpty().values.flatMap(::keywordsIn)
                    else -> emptyList()
                }
                inner + name
            }.toSet()

            is List<*> -> node.flatMap(::keywordsIn).toSet()
            else -> emptySet()
        }
    }
}
