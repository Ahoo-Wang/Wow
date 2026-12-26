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
import me.ahoo.wow.manifest.tools.schema.QueryAliasPlaces
import me.ahoo.wow.manifest.tools.schema.QueryIndexes
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SensitiveLeaves
import me.ahoo.wow.manifest.tools.schema.UnmaskableSensitives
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
            SchemaCompatibility.CONSTRAINTS + SchemaCompatibility.QUERY_SEMANTICS + SensitiveLeaves.ALTERNATIVES +
            UnmaskableSensitives.ALTERNATIVES + QueryIndexes.AT_PATH + QueryAliasPlaces.AT_PATH
        classed.assert().isSubsetOf(SchemaDialect.KEYWORDS.keys)
    }

    @Test
    fun `the readers that look for a value's shape miss none of its keywords`() {
        val shaping = SchemaDialect.keywords(Role.REFERENCE, Role.SHAPE, Role.POSITION, Role.PART, Role.ALTERNATIVE)
        (shaping - SchemaCompatibility.SHAPES).assert().isEmpty()
        val atPath = SchemaDialect.keywords(Role.POSITION, Role.PART, Role.ALTERNATIVE).toSet()
        listOf(QueryIndexes.AT_PATH, QueryAliasPlaces.AT_PATH, SensitiveSchemas.BRANCHES).assert().allSatisfy {
            it.toSet().assert().containsAll(atPath)
        }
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

    /** Declared overrides carrying dialect keywords no Java annotation emits today (`oneOf`, `examples`, `deprecated`, `multipleOf`). */
    private val overrides = mapOf(
        CsCustomSlot::class.java.name to
            """{"oneOf":[{"type":"integer","format":"int32","multipleOf":5,"examples":[5,10],"deprecated":true},{"type":"string"}]}""",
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
            }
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
    }

    private companion object {
        const val GOLDEN = "/dialect/golden"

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
