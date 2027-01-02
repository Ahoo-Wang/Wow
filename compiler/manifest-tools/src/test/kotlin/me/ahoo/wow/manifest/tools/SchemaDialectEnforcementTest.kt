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
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestSchema
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.RouteParameterManifest
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.SchemaOverrideResources
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.io.File
import java.net.URLClassLoader
import java.util.function.Consumer
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/**
 * The Manifest's schema dialect (#10490): one table of accepted and refused definitions run through all four doors
 * (declared schemas — explicit and from an api jar, completed fragments, the build's merge, and strict Manifest reads)
 * plus the published `manifest.schema.json`, verifying identical verdicts (except unknown `x-wow-*` keywords, which
 * the published schema accepts for forward compatibility and peer contracts warn on instead of refusing).
 */
class SchemaDialectEnforcementTest {
    private val mapper = jacksonObjectMapper()

    private val published = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
        .getSchema(mapper.writeValueAsString(ManifestSchema.schema), InputFormat.JSON)

    data class OrderState(val id: String)

    data class PlaceCommand(val payload: String)

    private data class Row(
        val name: String,
        val json: String,
        val expectedReason: String? = null,
        val publishedAccepts: Boolean = expectedReason == null,
    )

    private fun manifestWith(definition: Map<String, Any?>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest("#/\$defs/shop.OrderState"),
                        commands = listOf(CommandManifest("Place", schema = "#/\$defs/shop.Place")),
                    ),
                ),
            ),
        ),
        defs = linkedMapOf(
            "shop.OrderState" to mapOf("type" to "object", "properties" to mapOf("id" to mapOf("type" to "string"))),
            "shop.Place" to definition,
        ),
    )

    private fun skeletonFragment(dir: File, name: String): File = File(dir, "$name-skeleton.json").also {
        ManifestJson.write(
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "shop",
                        aggregates = listOf(
                            AggregateManifest(
                                "order",
                                state = StateManifest(Manifest.schemaRef(OrderState::class.java.name)),
                                commands = listOf(
                                    CommandManifest(
                                        "Place",
                                        schema = Manifest.schemaRef(PlaceCommand::class.java.name),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            it,
        )
    }

    private fun overrideJar(dir: File, name: String, key: String, rawSchema: String): File {
        val jar = File(dir, "$name.jar")
        val content = """{"format":1,"overrides":{"$key":$rawSchema}}"""
        JarOutputStream(jar.outputStream()).use { out ->
            out.putNextEntry(JarEntry(SchemaOverrideResources.RESOURCE))
            out.write(content.toByteArray(Charsets.UTF_8))
            out.closeEntry()
        }
        return jar
    }

    @TestFactory
    fun `all four doors and the published schema enforce the same dialect`(@TempDir dir: File): List<DynamicTest> =
        ROWS.map { row ->
            DynamicTest.dynamicTest(row.name) { checkRow(dir, row) }
        }

    private fun checkRow(dir: File, row: Row) {
        val safe = row.name.replace(Regex("[^A-Za-z0-9]"), "_")

        @Suppress("UNCHECKED_CAST")
        val definition = mapper.readValue(row.json, Map::class.java) as Map<String, Any?>
        val manifest = manifestWith(definition)
        val tree = ManifestTree.write(manifest)
        val publishedErrors = published.validate(mapper.writeValueAsString(tree), InputFormat.JSON)

        if (row.publishedAccepts) {
            publishedErrors.map { it.toString() }.assert().describedAs("published schema: ${row.name}").isEmpty()
        } else {
            publishedErrors.assert().describedAs("published schema must refuse: ${row.name}").isNotEmpty()
        }

        val skeleton = skeletonFragment(dir, safe)
        val completedOut = File(dir, "$safe-completed.json")
        val overrides = mapOf(PlaceCommand::class.java.name to row.json)
        val jar = overrideJar(dir, safe, PlaceCommand::class.java.name, row.json)
        val entry = File(dir, "$safe-entry")
        ManifestJson.write(manifest, File(entry, "${Manifest.FRAGMENT_DIRECTORY}/shop-domain.json"))

        if (row.expectedReason == null) {
            assertAccepted(dir, safe, row, skeleton, completedOut, overrides, jar, entry, tree)
        } else {
            assertRefused(dir, safe, row, skeleton, completedOut, overrides, jar, entry, tree)
        }
    }

    private fun assertAccepted(
        dir: File,
        safe: String,
        row: Row,
        skeleton: File,
        completedOut: File,
        overrides: Map<String, String>,
        jar: File,
        entry: File,
        tree: Map<String, Any?>,
    ) {
        SchemaOverrideResources.parse("shop.Place", row.json)
        URLClassLoader(arrayOf(jar.toURI().toURL()), null).use { loader ->
            SchemaOverrideResources.resolve(loader, emptyMap())
        }
        if ("shop.OrderState" !in row.json) {
            ManifestTools.completeFragment(skeleton, completedOut, overrides)
        }
        ManifestTree.read(tree, ManifestTree.ReadMode.Strict)
        ManifestTools.merge(
            listOf(entry),
            mapOf(entry.path to "project ':shop-domain'"),
            "shop-service",
            "shop-service",
            "1.0.0",
            File(dir, "$safe-merged.json"),
        ).assert().isEqualTo(1)
    }

    private fun assertRefused(
        dir: File,
        safe: String,
        row: Row,
        skeleton: File,
        completedOut: File,
        overrides: Map<String, String>,
        jar: File,
        entry: File,
        tree: Map<String, Any?>,
    ) {
        val reason = checkNotNull(row.expectedReason)
        // Door 1a: explicit declared schema.
        assertThrows<IllegalArgumentException> {
            SchemaOverrideResources.parse("shop.Place", row.json)
        }.message.assert().describedAs("explicit override: ${row.name}").contains("shop.Place", reason)

        // Door 1b: classpath api jar declared schema.
        URLClassLoader(arrayOf(jar.toURI().toURL()), null).use { loader ->
            assertThrows<IllegalArgumentException> {
                SchemaOverrideResources.resolve(loader, emptyMap())
            }.message.assert().describedAs("jar override: ${row.name}").contains(jar.name, reason)
        }

        // Door 2 (override entry): completeFragment fails via override validation; post-completion check is tested below.
        assertThrows<IllegalArgumentException> {
            ManifestTools.completeFragment(skeleton, completedOut, overrides)
        }.message.assert().describedAs("completeFragment: ${row.name}").contains(reason)

        // Door 3: build merge, naming owner and fragment.
        assertThrows<IllegalArgumentException> {
            ManifestTools.merge(
                listOf(entry),
                mapOf(entry.path to "project ':shop-domain'"),
                "shop-service",
                "shop-service",
                "1.0.0",
                File(dir, "$safe-merged.json"),
            )
        }.message.assert().describedAs("merge: ${row.name}")
            .contains("project ':shop-domain'", "shop-domain.json", reason)

        // Door 4: strict read (as ManifestLoader uses at node start).
        assertThrows<IllegalArgumentException> {
            ManifestTree.read(tree, ManifestTree.ReadMode.Strict)
        }.message.assert().describedAs("strict read: ${row.name}").contains(reason)
    }

    @Test
    fun `completeFragment's post-completion dialect check refuses out-of-dialect schemas before writing`(
        @TempDir dir: File,
    ) {
        val skeleton = skeletonFragment(dir, "post-check")
        listOf(
            "leave the property out" to mapOf(
                "type" to "object",
                "properties" to mapOf("note" to mapOf("not" to emptyMap<String, Any>())),
            ),
            "patternProperties" to mapOf(
                "type" to "object",
                "patternProperties" to mapOf("^x-" to mapOf("type" to "string")),
            ),
            "requird" to mapOf("type" to "object", "requird" to listOf("id")),
            "type" to mapOf("type" to "text"),
            "x-wow-later" to mapOf("type" to "string", "x-wow-later" to true),
        ).forEachIndexed { index, (needle, badSchema) ->
            val out = File(dir, "out-$index.json")
            assertThrows<IllegalStateException> {
                ManifestTools.completeFragment(skeleton, out, emptyMap(), Consumer {}) { _, _ ->
                    manifestWith(badSchema)
                }
            }.message.assert().describedAs(needle).contains("The completed fragment ${skeleton.name}", needle)
            out.exists().assert().describedAs("must not write rejected fragment").isFalse()
        }
    }

    @Test
    fun `non-finite floating-point bounds are refused with a clear non-finite description`() {
        val problems = SchemaDialect.problems(
            mapOf("type" to "number", "maximum" to Double.POSITIVE_INFINITY, "minimum" to Double.NaN),
        )
        problems.assert().hasSize(2)
        problems.first().assert().contains("maximum", "non-finite number (Infinity)")
        problems.last().assert().contains("minimum", "non-finite number (NaN)")
    }

    @Test
    fun `peer contract warns on future x-wow extensions while refusing plain unknown keywords and wrong types`(
        @TempDir dir: File,
    ) {
        val peerDir = File(dir, "peer-api")
        val contractFile = File(peerDir, PeerContracts.RESOURCE)
        val withLaterWow = manifestWith(
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "id" to mapOf(
                        "type" to "string",
                        "x-wow-sensitive" to mapOf("level" to "later", "note" to "v10.1"),
                        "x-wow-mask" to mapOf("tokenize" to "v2"),
                        "x-wow-reference" to mapOf("aggregate" to "order", "futureFlag" to true),
                    ),
                ),
                "x-wow-future-hint" to mapOf("nested" to true),
            ),
        )
        ManifestJson.write(withLaterWow, contractFile)

        val warnings = mutableListOf<String>()
        val loaded = ManifestJson.contract(peerDir, warnings::add)
        loaded.assert().isNotNull()
        warnings.assert().hasSize(5)
        warnings.joinToString("\n").assert()
            .contains("x-wow-future-hint", "later", "note", "unrecognized shape", "futureFlag")

        val withPlainUnknown = manifestWith(
            mapOf("type" to "object", "patternProperties" to mapOf("^x-" to mapOf("type" to "string"))),
        )
        ManifestJson.write(withPlainUnknown, contractFile)
        assertThrows<IllegalArgumentException> {
            ManifestJson.contract(peerDir) {}
        }.message.assert().contains("contract ", PeerContracts.RESOURCE, "patternProperties")

        val withWrongPrimitive = manifestWith(
            mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to 42)),
        )
        ManifestJson.write(withWrongPrimitive, contractFile)
        assertThrows<IllegalArgumentException> {
            ManifestJson.contract(peerDir) {}
        }.message.assert().contains("contract ", PeerContracts.RESOURCE, "x-wow-sensitive.level")
    }

    @Test
    fun `inline service route schemas are held to the dialect, naming context and route`() {
        val base = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    routes = listOf(
                        ServiceRouteManifest(
                            name = "summary",
                            route = RouteManifest("POST", "/shop/summary/{day}"),
                            parameters = listOf(
                                RouteParameterManifest(
                                    "day",
                                    RouteParameterManifest.Location.PATH,
                                    mapOf("type" to "text"),
                                ),
                            ),
                            request = mapOf("type" to "object", "requird" to listOf("a")),
                            response = mapOf(
                                "type" to "object",
                                "patternProperties" to mapOf("^x" to mapOf("type" to "string")),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val tree = ManifestTree.write(base)
        assertThrows<IllegalArgumentException> {
            ManifestTree.read(tree, ManifestTree.ReadMode.Strict)
        }.message.assert().contains(
            "contexts[shop].routes[summary].parameters[day].schema.type",
            "contexts[shop].routes[summary].request.requird",
            "contexts[shop].routes[summary].response.patternProperties",
        )
        published.validate(mapper.writeValueAsString(tree), InputFormat.JSON).assert().isNotEmpty()
    }

    private companion object {
        const val ALL_WOW_KEYWORDS_SCHEMA = """{"type":"object","properties":{""" +
            """"card":{"type":"string","x-wow-sensitive":{"level":"confidential"},""" +
            """"x-wow-mask":{"keepPrefix":2,"keepSuffix":4}},""" +
            """"amount":{"type":"string","x-wow-decimal":{"scale":2},""" +
            """"x-wow-money":{"currency":"USD","scale":2}},""" +
            """"at":{"type":"integer","format":"int64","x-wow-temporal":{"unit":"milliseconds"}},""" +
            """"ttl":{"type":"integer","format":"int64","x-wow-duration":{"unit":"seconds"}},""" +
            """"orderId":{"type":"string","x-wow-reference":{"aggregate":"order","context":"shop",""" +
            """"tenantField":"orderTenantId"}},""" +
            """"note":{"type":"string","x-wow-text":{},"x-wow-alias":["legacyNote"]}},""" +
            """"x-wow-index":[{"name":"by_at","keys":["at"],"descending":["at"]}],""" +
            """"x-wow-given-up":["old"],"x-wow-json-alias":{"note":["memo"]},"x-wow-json-reader":"own"}"""

        val ROWS = listOf(
            // The four controls from #10490 — all red on main before the fix.
            Row(
                "control: not empty schema on property",
                """{"type":"object","properties":{"note":{"not":{}}}}""",
                "leave the property out",
            ),
            Row(
                "control: patternProperties",
                """{"type":"object","patternProperties":{"^x-":{"type":"string"}}}""",
                "patternProperties",
            ),
            Row("control: misspelled requird", """{"type":"object","requird":["id"]}""", "requird"),
            Row("control: wrong type value", """{"type":"text"}""", "type"),
            // Unknown x-wow-* keyword: refused strictly, accepted by published manifest.schema.json.
            Row(
                "unknown x-wow keyword",
                """{"type":"string","x-wow-later":{"v":1}}""",
                "x-wow-later",
                publishedAccepts = true,
            ),
            // Boolean schemas & {"not": {}} remedies across positions.
            Row("property false", """{"type":"object","properties":{"note":false}}""", "leave the property out"),
            Row("property true", """{"type":"object","properties":{"note":true}}""", "write {}"),
            Row("items true", """{"type":"array","items":true}""", "leave items out"),
            Row("items not empty", """{"type":"array","items":{"not":{}}}""", "write false"),
            Row(
                "additionalProperties not empty",
                """{"type":"object","additionalProperties":{"not":{}}}""",
                "write false",
            ),
            Row("anyOf entry false", """{"anyOf":[{"type":"string"},false]}""", "leave that entry out"),
            Row("allOf entry not empty", """{"allOf":[{"type":"string"},{"not":{}}]}""", "leave that entry out"),
            // Document keywords inside a definition.
            Row(
                "document keyword schema",
                """{"${'$'}schema":"https://json-schema.org/draft/2020-12/schema","type":"string"}""",
                "${'$'}schema",
            ),
            // Value-shape violations.
            Row("multipleOf zero", """{"type":"number","multipleOf":0}""", "multipleOf"),
            Row("minLength negative", """{"type":"string","minLength":-1}""", "minLength"),
            Row("minLength fractional", """{"type":"string","minLength":1.5}""", "minLength"),
            Row("required duplicate", """{"type":"object","required":["a","a"]}""", "required[1]"),
            Row("type empty array", """{"type":[]}""", "type"),
            Row("type duplicate array", """{"type":["string","string"]}""", "type[1]"),
            Row("allOf empty array", """{"allOf":[]}""", "allOf"),
            Row("foreign ref", """{"${'$'}ref":"#card"}""", "${'$'}ref"),
            Row(
                "invalid x-wow-sensitive level",
                """{"type":"string","x-wow-sensitive":{"level":"secret"}}""",
                "x-wow-sensitive.level",
            ),
            Row(
                "invalid x-wow-mask shape",
                """{"type":"string","x-wow-mask":{"redact":false}}""",
                "{keepPrefix, keepSuffix}, {redact: true}, or {strategy}",
            ),
            Row(
                "invalid x-wow-money both currencies",
                """{"type":"object","x-wow-money":{"currency":"USD","currencyField":"cur"}}""",
                "x-wow-money",
            ),
            Row("invalid x-wow-text non-empty", """{"type":"string","x-wow-text":{"analyzer":"en"}}""", "x-wow-text"),
            Row(
                "invalid x-wow-decimal non-integer",
                """{"type":"string","x-wow-decimal":{"scale":2.5}}""",
                "x-wow-decimal.scale",
            ),
            Row("invalid x-wow-json-reader", """{"type":"object","x-wow-json-reader":"full"}""", "x-wow-json-reader"),
            Row(
                "invalid x-wow-reference missing aggregate",
                """{"type":"string","x-wow-reference":{"context":"shop"}}""",
                "x-wow-reference",
            ),
            // Accepted rows: every schema the guides declare + dialect edge shapes.
            Row(
                "guide: Ledger object override",
                """{"type":"object","properties":{"owner":{"type":"string"},""" +
                    """"lines":{"type":"array","items":{"type":"integer","format":"int64"}}},""" +
                    """"required":["owner","lines"]}""",
            ),
            Row(
                "guide: Posted event override",
                """{"type":"object","properties":{"amount":{"type":"integer","format":"int64"}},""" +
                    """"required":["amount"]}""",
            ),
            Row("guide: Order#id string override", """{"type":"string"}"""),
            Row("guide: custom scalar with pattern", """{"type":"string","pattern":"^[0-9]+$"}"""),
            Row(
                "accepted: closed tuple with items false",
                """{"type":"array","prefixItems":[{"type":"string"}],"items":false}""",
            ),
            Row(
                "accepted: nullable reference via oneOf",
                """{"oneOf":[{"${'$'}ref":"#/${'$'}defs/shop.OrderState"},{"type":"null"}]}""",
            ),
            Row(
                "accepted: nullable reference via anyOf",
                """{"anyOf":[{"type":"null"},{"${'$'}ref":"#/${'$'}defs/shop.OrderState"}]}""",
            ),
            Row("accepted: hand-written allOf and const", """{"allOf":[{"type":"string"},{"const":"FIXED"}]}"""),
            Row(
                "accepted: map with additionalProperties boolean",
                """{"type":"object","additionalProperties":false}""",
            ),
            Row(
                "accepted: map with propertyNames and additionalProperties",
                """{"type":"object","propertyNames":{"type":"string","enum":["A","B"]},""" +
                    """"additionalProperties":{"type":"integer","format":"int32"}}""",
            ),
            Row("accepted: valid x-wow keywords", ALL_WOW_KEYWORDS_SCHEMA),
            Row(
                "accepted: x-wow-mask partial keep and redact",
                """{"type":"object","properties":{"a":{"type":"string","x-wow-mask":{"keepPrefix":2}},""" +
                    """"b":{"type":"string","x-wow-mask":{"redact":true}}}}""",
            ),
        )
    }
}
