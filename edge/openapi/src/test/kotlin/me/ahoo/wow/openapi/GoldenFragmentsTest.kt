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

package me.ahoo.wow.openapi

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.StateManifest
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.File

/**
 * Holds [ManifestOpenApi] to every golden dialect fragment under
 * `compiler/manifest-tools/src/test/resources/dialect/golden` (#10368):
 * - each golden fragment writes a valid OpenAPI 3.1 document passing [OpenApiChecks.check], or is refused with an
 *   exact listed reason;
 * - every golden `$defs` entry is preserved under `components.schemas` with only `#/$defs/` rewritten to
 *   `#/components/schemas/`;
 * - `CsComputed` used as a command body emits its `Input` variant keeping `readOnly: true` and dropping `doubled`
 *   from `required`.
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
        files.size.assert().describedAs("golden fragments in $goldenDir").isGreaterThanOrEqualTo(21)
        files.associate { file -> file.nameWithoutExtension to readDefs(file) }
    }

    @TestFactory
    fun `OpenAPI reads every golden fragment as written or refuses it cleanly`(): List<DynamicTest> =
        goldens.entries.map { (name, defs) ->
            DynamicTest.dynamicTest(name) {
                val expectedRefusal = EXPECTED_REFUSALS[name]
                val outcome = runCatching { ManifestOpenApi.write(manifestOf(name, defs)) }
                if (expectedRefusal != null) {
                    val error = outcome.exceptionOrNull()
                    requireNotNull(error) { "$name was expected to be refused with '$expectedRefusal' but succeeded" }
                    error.message.orEmpty().assert().contains(expectedRefusal)
                } else {
                    val document = outcome.getOrThrow()
                    OpenApiChecks.check(document)
                    @Suppress("UNCHECKED_CAST")
                    val schemas = (document["components"] as Map<String, Any?>)["schemas"] as Map<String, Any?>
                    defs.forEach { (key, expected) ->
                        schemas[key].assert().describedAs("$name components.schemas[$key]")
                            .isEqualTo(rewriteRefs(expected))
                    }
                    if (name == "CsComputed") {
                        @Suppress("UNCHECKED_CAST")
                        val input = schemas["shop.orderInput"] as? Map<String, Any?>
                        requireNotNull(input) { "CsComputed command input variant shop.orderInput is missing" }
                        @Suppress("UNCHECKED_CAST")
                        val required = (input["required"] as? List<String>).orEmpty()
                        required.assert().containsExactly("count")
                        @Suppress("UNCHECKED_CAST")
                        val doubled = (input["properties"] as Map<String, Map<String, Any?>>).getValue("doubled")
                        doubled["readOnly"].assert().isEqualTo(true)
                        @Suppress("UNCHECKED_CAST")
                        val paths = document["paths"] as Map<String, Map<String, Map<String, Any?>>>
                        val post = paths.getValue("/shop/order/{id}/submit").getValue("post")

                        @Suppress("UNCHECKED_CAST")
                        val requestBody = post["requestBody"] as Map<String, Any?>

                        @Suppress("UNCHECKED_CAST")
                        val content = requestBody["content"] as Map<String, Map<String, Any?>>
                        content.getValue("application/json")["schema"].assert()
                            .isEqualTo(mapOf("\$ref" to "#/components/schemas/shop.orderInput"))
                    }
                }
            }
        }

    @Test
    fun `every expected refusal names an existing golden fragment`() {
        EXPECTED_REFUSALS.keys.assert().isSubsetOf(goldens.keys)
    }

    private fun manifestOf(name: String, defs: Map<String, Any?>): Manifest {
        val isPlan = "shop.plan" in defs
        val aggregate = if (isPlan) "plan" else "order"
        val stateKey = if (isPlan) "shop.plan" else "shop.order"
        val commands = when {
            "shop.plan.Note" in defs -> listOf(CommandManifest("Note", schema = Manifest.schemaRef("shop.plan.Note")))
            name == "CsComputed" -> listOf(
                CommandManifest(
                    "Submit",
                    schema = Manifest.schemaRef(stateKey),
                    routes = listOf(RouteManifest("POST", "/shop/order/{id}/submit")),
                ),
            )
            else -> emptyList()
        }
        val events = if ("shop.plan.Noted" in defs) {
            listOf(EventManifest("Noted", schema = Manifest.schemaRef("shop.plan.Noted")))
        } else {
            emptyList()
        }
        return Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            name = aggregate,
                            state = StateManifest(Manifest.schemaRef(stateKey)),
                            commands = commands,
                            events = events,
                        ),
                    ),
                ),
            ),
            defs = defs,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun readDefs(file: File): Map<String, Any?> =
        OpenApiChecks.mapper.readValue(file.readText(), Map::class.java) as Map<String, Any?>

    private fun rewriteRefs(node: Any?): Any? = when (node) {
        is Map<*, *> -> linkedMapOf<String, Any?>().apply {
            node.forEach { (k, v) ->
                val key = k.toString()
                if (key in STRIPPED_BY_OPENAPI) return@forEach
                this[key] = if (key == "\$ref" && v is String && v.startsWith("#/\$defs/")) {
                    "#/components/schemas/" + v.removePrefix("#/\$defs/")
                } else {
                    rewriteRefs(v)
                }
            }
        }
        is List<*> -> node.map(::rewriteRefs)
        else -> node
    }

    private companion object {
        val EXPECTED_REFUSALS: Map<String, String> = emptyMap()
        val STRIPPED_BY_OPENAPI: Set<String> = setOf(
            "x-wow-class",
            "x-wow-given-up",
            "x-wow-json-alias",
            "x-wow-json-reader",
        )
    }
}
