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

import com.networknt.schema.InputFormat
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import me.ahoo.test.asserts.assert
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
 * The dialect of the Manifest's `$defs` ([SchemaDialect]) is closed against the writer and the readers:
 *
 * - the meta-schema of a definition (`dialect/defs.meta-schema.json`, test data only) allows exactly the dialect's
 *   keywords, each with the values the writer gives it;
 * - every keyword a schema reader of the Manifest tools classes is the dialect's;
 * - the golden fragments, a definition of each shape the writer describes, are what the writer writes today, and they
 *   satisfy the meta-schema;
 * - every Manifest of the repository satisfies it in its `$defs`, but for an exact list of known failures, which fails
 *   once an entry stops failing.
 *
 * Nothing here runs at build time: the meta-schema is no part of `manifest.schema.json`, and no build stops on it.
 */
class SchemaDialectTest {
    private val mapper = jacksonObjectMapper()
    private val metaText = requireNotNull(javaClass.getResource(META_SCHEMA)) { META_SCHEMA }.readText()
    private val meta = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
        .getSchema(metaText, InputFormat.JSON)

    /** What the meta-schema says of [definition], each failure as `<keyword>` or `<keyword> <property>`, at its place. */
    private fun failures(definition: Any?): List<String> =
        meta.validate(mapper.writeValueAsString(definition), InputFormat.JSON).map { error ->
            listOfNotNull("${error.instanceLocation}", error.keyword, error.property).joinToString(" ")
        }

    @Test
    fun `the meta-schema allows the dialect's keywords, the document's aside`() {
        val tree: Map<String, Any?> = mapper.readValue(metaText)
        val schema = ((tree.getValue("\$defs") as Map<*, *>)["schema"] as Map<*, *>)["properties"] as Map<*, *>
        schema.keys.assert().containsExactlyInAnyOrderElementsOf(
            SchemaDialect.KEYWORDS.keys - SchemaDialect.keywords(Role.DOCUMENT).toSet(),
        )
    }

    @Test
    fun `the meta-schema refuses a keyword outside the dialect and a value the writer does not write`() {
        val definition = mapOf(
            "type" to "object",
            "properties" to mapOf("pin" to mapOf("type" to "text", "x-wow-sensitive" to mapOf("level" to "secret"))),
            "x-wow-later" to true,
        )
        failures(definition).assert().containsExactlyInAnyOrderElementsOf(REFUSED)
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
    )

    /** The fixtures whose write-only property a command's body carries and a state's snapshot does not (#9143). */
    private val commands = setOf(CsAccess::class.java)

    /** The definitions the writer writes for [type]'s fragment, keyed as in `$defs`: a state's, or a command's. */
    private fun written(type: Class<*>): Map<String, Any?> {
        val fragment = if (type in commands) {
            SchemaIntrospectorFixtures.commandFragment(type)
        } else {
            QueryKeywordsTest.fragment(type)
        }
        return mapper.readValue(
            mapper.writeValueAsString(SchemaIntrospector(javaClass.classLoader).complete(fragment).defs)
        )
    }

    @TestFactory
    fun `each golden fragment is what the writer writes, and satisfies the meta-schema`(): List<DynamicTest> =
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
    fun `every Manifest of the repository satisfies the meta-schema in its definitions, but the known failures`() {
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
        const val META_SCHEMA = "/dialect/defs.meta-schema.json"
        const val GOLDEN = "/dialect/golden"

        /** Each known failure: the Manifest, the definition, and where and by which keyword it fails. */
        val KNOWN_FAILURES = listOf<String>()

        /** What the meta-schema says of a definition with a keyword outside the dialect and two values out of place. */
        val REFUSED = listOf(
            "/properties/pin/type enum",
            "/properties/pin/type type",
            "/properties/pin/x-wow-sensitive/level enum",
            " additionalProperties x-wow-later",
        )

        /**
         * The dialect's keywords no golden fragment carries yet, so the meta-schema's shape of each is checked against
         * the repository's Manifests at most. The list shortens as fixtures are added.
         */
        val UNCARRIED = listOf(
            "oneOf",
            "\$comment", "title", "description", "x-wow-enum-descriptions", "default", "examples", "deprecated", "readOnly",
            "minLength", "minItems", "minProperties", "minimum", "exclusiveMinimum",
            "maxLength", "maxItems", "maxProperties", "maximum", "exclusiveMaximum",
            "multipleOf", "x-wow-json-alias", "x-wow-json-reader", "x-wow-text", "x-wow-index",
        )

        /** The keywords a schema carries, at any depth; the names of its properties are no keywords. */
        fun keywordsIn(node: Any?): Set<String> = when (node) {
            is Map<*, *> -> node.flatMap { (key, value) ->
                val inner = if (key == "properties" && value is Map<*, *>) {
                    value.values.flatMap(::keywordsIn)
                } else {
                    keywordsIn(value)
                }
                inner + "$key"
            }.toSet()

            is List<*> -> node.flatMap(::keywordsIn).toSet()
            else -> emptySet()
        }
    }
}
