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

import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.SchemaOverrideResources
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URI
import java.net.URL
import java.net.URLClassLoader
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Classpath discovery, merge precedence, duplicate handling, conflict refusal, and deterministic packaging of
 * `META-INF/wow/schema-overrides.json` ([SchemaOverrideResources]).
 */
class SchemaOverrideResourcesTest {
    class SharedMoney(@get:JsonValue val cents: Long)

    data class PayOrder(val amount: SharedMoney)
    data class OrderPaid(val amount: SharedMoney)
    class PaymentState(val id: String) {
        var amount: SharedMoney? = null
    }

    private fun fragment(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "payment",
                aggregates = listOf(
                    AggregateManifest(
                        name = "payment",
                        state = StateManifest(schema = schemaRef(PaymentState::class.java.name)),
                        commands = listOf(CommandManifest("PayOrder", schema = schemaRef(PayOrder::class.java.name))),
                        events = listOf(EventManifest("OrderPaid", schema = schemaRef(OrderPaid::class.java.name))),
                    ),
                ),
            ),
        ),
    )

    private fun jarWith(dir: File, name: String, content: String): File {
        val jar = File(dir, name)
        ZipOutputStream(jar.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(SchemaOverrideResources.RESOURCE))
            zip.write(content.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return jar
    }

    private fun jarFromOverrides(dir: File, name: String, overrides: Map<String, String>): File {
        val staging = File(dir, "staging-$name")
        ManifestTools.writeSchemaOverrides(overrides, staging)
        val resource = File(staging, SchemaOverrideResources.RESOURCE)
        return jarWith(dir, name, resource.readText(Charsets.UTF_8))
    }

    @Test
    fun `write should produce deterministic sorted-key UTF-8 JSON and clear stale output when empty`(
        @TempDir dir: File,
    ) {
        val first = File(dir, "first")
        val second = File(dir, "second")
        SchemaOverrideResources.write(
            linkedMapOf(
                "z.Type" to """{"type":"integer"}""",
                "a.Type" to """{"type":"string","pattern":"^[0-9]+$"}""",
            ),
            first,
        )
        SchemaOverrideResources.write(
            linkedMapOf(
                "a.Type" to """{"type":"string","pattern":"^[0-9]+$"}""",
                "z.Type" to """{"type":"integer"}""",
            ),
            second,
        )
        val firstFile = File(first, SchemaOverrideResources.RESOURCE)
        val secondFile = File(second, SchemaOverrideResources.RESOURCE)
        firstFile.isFile.assert().isTrue()
        firstFile.readText(Charsets.UTF_8).assert().isEqualTo(secondFile.readText(Charsets.UTF_8))
        firstFile.readText(Charsets.UTF_8).assert().startsWith("{\n  \"format\" : 1,\n  \"overrides\" : {\n")
        firstFile.readText(Charsets.UTF_8).indexOf("\"a.Type\"").assert()
            .isLessThan(firstFile.readText(Charsets.UTF_8).indexOf("\"z.Type\""))

        // Emptying overrides removes the previously generated file.
        SchemaOverrideResources.write(emptyMap(), first)
        firstFile.exists().assert().isFalse()
    }

    @Test
    fun `write should refuse invalid JSON, non-objects, blank keys, and non-object child schemas`(@TempDir dir: File) {
        assertThrows<IllegalArgumentException> {
            SchemaOverrideResources.write(mapOf(" " to """{"type":"string"}"""), File(dir, "blank"))
        }.message.assert().contains("must not be blank")

        assertThrows<IllegalArgumentException> {
            SchemaOverrideResources.write(mapOf("a.Money" to "{not valid json"), File(dir, "syntax"))
        }.message.assert().contains("a.Money", "not valid JSON")

        assertThrows<IllegalArgumentException> {
            SchemaOverrideResources.write(mapOf("a.Money" to "[]"), File(dir, "array"))
        }.message.assert().contains("a.Money", "not a JSON object")

        assertThrows<IllegalArgumentException> {
            SchemaOverrideResources.write(
                mapOf("a.Money" to """{"type":"object","properties":{"note":true}}"""),
                File(dir, "boolean"),
            )
        }.message.assert().contains("a.Money", "properties.note (true)")
    }

    @Test
    fun `introspector should discover classpath overrides from api jars without consumer duplication`(
        @TempDir dir: File,
    ) {
        val jar = jarFromOverrides(
            dir,
            "shared-api-1.0.0.jar",
            mapOf(SharedMoney::class.java.name to """{"type":"string","pattern":"^[0-9]+$"}"""),
        )
        URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { loader ->
            val completed = SchemaIntrospector(loader).complete(fragment())
            SchemaIntrospectorFixtures.defOf(completed, SharedMoney::class.java).assert().isEqualTo(
                mapOf("type" to "string", "pattern" to "^[0-9]+$", "x-wow-class" to SharedMoney::class.java.name),
            )
        }
    }

    @Test
    fun `explicit consumer overrides should take precedence over classpath overrides`(@TempDir dir: File) {
        val jar = jarFromOverrides(
            dir,
            "shared-api-1.0.0.jar",
            mapOf(
                SharedMoney::class.java.name to """{"type":"string"}""",
                "other.Code" to """{"type":"integer"}""",
            ),
        )
        URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { loader ->
            val resolved = SchemaOverrideResources.resolve(
                loader,
                mapOf(SharedMoney::class.java.name to """{"type":"string","minLength":1}"""),
            )
            resolved.keys.assert().containsExactly(SharedMoney::class.java.name, "other.Code")
            resolved[SharedMoney::class.java.name]?.get("minLength")?.asInt().assert().isEqualTo(1)
            resolved["other.Code"]?.get("type")?.asString().assert().isEqualTo("integer")

            val completed = SchemaIntrospector(
                loader,
                mapOf(SharedMoney::class.java.name to """{"type":"string","minLength":1}"""),
            ).complete(fragment())
            SchemaIntrospectorFixtures.defOf(completed, SharedMoney::class.java).assert().isEqualTo(
                mapOf("type" to "string", "minLength" to 1, "x-wow-class" to SharedMoney::class.java.name),
            )
        }
    }

    @Test
    fun `identical overrides across duplicate jars should be accepted regardless of key order or whitespace`(
        @TempDir dir: File,
    ) {
        val jarA = jarWith(
            dir,
            "alpha-api.jar",
            """{"format":1,"overrides":{"${SharedMoney::class.java.name}":{"type":"string","pattern":"^[0-9]+$"}}}""",
        )
        val jarB = jarWith(
            dir,
            "beta-api.jar",
            """
            {
              "overrides" : {
                "${SharedMoney::class.java.name}" : {
                  "pattern" : "^[0-9]+$",
                  "type" : "string"
                }
              },
              "format" : 1
            }
            """.trimIndent(),
        )
        URLClassLoader(arrayOf(jarA.toURI().toURL(), jarB.toURI().toURL()), javaClass.classLoader).use { loader ->
            val resolved = SchemaOverrideResources.resolve(loader, emptyMap())
            resolved.keys.assert().containsExactly(SharedMoney::class.java.name)
            resolved[SharedMoney::class.java.name]?.get("pattern")?.asString().assert().isEqualTo("^[0-9]+$")
        }
    }

    @Test
    fun `conflicting overrides across jars should fail naming both sources and the key unless consumer overrides`(
        @TempDir dir: File,
    ) {
        val jarA = jarFromOverrides(
            dir,
            "alpha-api-1.0.0.jar",
            mapOf(SharedMoney::class.java.name to """{"type":"string","pattern":"^[0-9]+$"}"""),
        )
        val jarB = jarFromOverrides(
            dir,
            "beta-api-1.0.0.jar",
            mapOf(SharedMoney::class.java.name to """{"type":"integer"}"""),
        )
        URLClassLoader(arrayOf(jarB.toURI().toURL(), jarA.toURI().toURL()), javaClass.classLoader).use { loader ->
            val failure = assertThrows<IllegalStateException> {
                SchemaIntrospector(loader).complete(fragment())
            }
            failure.message.assert().contains(
                "Conflicting schema overrides",
                SchemaOverrideResources.RESOURCE,
                SharedMoney::class.java.name,
                "alpha-api-1.0.0.jar!/${SchemaOverrideResources.RESOURCE}",
                "beta-api-1.0.0.jar!/${SchemaOverrideResources.RESOURCE}",
            )

            // Explicit consumer override resolves the conflict cleanly.
            val completed = SchemaIntrospector(
                loader,
                mapOf(SharedMoney::class.java.name to """{"type":"string","format":"decimal"}"""),
            ).complete(fragment())
            SchemaIntrospectorFixtures.defOf(completed, SharedMoney::class.java).assert().isEqualTo(
                mapOf("type" to "string", "format" to "decimal", "x-wow-class" to SharedMoney::class.java.name),
            )
        }
    }

    @Test
    fun `malformed classpath schema overrides resource should fail naming its source`(@TempDir dir: File) {
        val badSyntax = jarWith(dir, "bad-syntax.jar", "{not valid json")
        URLClassLoader(arrayOf(badSyntax.toURI().toURL()), javaClass.classLoader).use { loader ->
            assertThrows<IllegalArgumentException> {
                SchemaOverrideResources.resolve(loader, emptyMap())
            }.message.assert().contains("bad-syntax.jar!/${SchemaOverrideResources.RESOURCE}", "not valid JSON")
        }

        val badRoot = jarWith(dir, "bad-root.jar", "[]")
        URLClassLoader(arrayOf(badRoot.toURI().toURL()), javaClass.classLoader).use { loader ->
            assertThrows<IllegalArgumentException> {
                SchemaOverrideResources.resolve(loader, emptyMap())
            }.message.assert().contains("bad-root.jar!/${SchemaOverrideResources.RESOURCE}", "not a JSON object")
        }

        val blankKey = jarWith(dir, "blank-key.jar", """{"format":1,"overrides":{" ":{"type":"string"}}}""")
        URLClassLoader(arrayOf(blankKey.toURI().toURL()), javaClass.classLoader).use { loader ->
            assertThrows<IllegalArgumentException> {
                SchemaOverrideResources.resolve(loader, emptyMap())
            }.message.assert().contains("blank-key.jar!/${SchemaOverrideResources.RESOURCE}", "must not be blank")
        }

        val badEntry = jarWith(dir, "bad-entry.jar", """{"format":1,"overrides":{"a.Money":"not-an-object"}}""")
        URLClassLoader(arrayOf(badEntry.toURI().toURL()), javaClass.classLoader).use { loader ->
            assertThrows<IllegalArgumentException> {
                SchemaOverrideResources.resolve(loader, emptyMap())
            }.message.assert().contains(
                "a.Money",
                "bad-entry.jar!/${SchemaOverrideResources.RESOURCE}",
                "not a JSON object",
            )
        }
    }

    @Test
    fun `a classpath resource of another format, of none, or without its overrides should fail naming its source`(
        @TempDir dir: File,
    ) {
        val money = """{"a.Money":{"type":"string"}}"""
        listOf(
            """{"format":2,"overrides":$money}""" to "is of format 2; this version reads format 1.",
            """{"format":"1","overrides":$money}""" to "is of format \"1\"; this version reads format 1.",
            money to "is of format none; this version reads format 1.",
            """{"format":1}""" to "holds no \"overrides\" object.",
            """{"format":1,"overrides":[]}""" to "holds no \"overrides\" object.",
        ).forEachIndexed { index, (text, problem) ->
            val jar = jarWith(dir, "case-$index.jar", text)
            URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { loader ->
                assertThrows<IllegalArgumentException> {
                    SchemaOverrideResources.resolve(loader, emptyMap())
                }.message.assert().isEqualTo(
                    "The classpath schema overrides resource ${File(jar.path).path}!/" +
                        "${SchemaOverrideResources.RESOURCE} $problem",
                )
            }
        }
    }

    @Test
    fun `directory classpath resources, default parse, and sourceName URL formatting should behave consistently`(
        @TempDir dir: File,
    ) {
        SchemaOverrideResources.parse("a.Money", """{"type":"string"}""").get("type")?.asString().assert()
            .isEqualTo("string")

        val resourcesDir = File(dir, "api-resources")
        SchemaOverrideResources.write(
            mapOf(SharedMoney::class.java.name to """{"type":"string","pattern":"^[0-9]+$"}"""),
            resourcesDir,
        )
        URLClassLoader(arrayOf(resourcesDir.toURI().toURL()), javaClass.classLoader).use { loader ->
            val resolved = SchemaOverrideResources.resolve(loader, emptyMap())
            resolved[SharedMoney::class.java.name]?.get("pattern")?.asString().assert().isEqualTo("^[0-9]+$")
        }

        val resource = SchemaOverrideResources.RESOURCE
        SchemaOverrideResources.sourceName(URI("jar:file:/tmp/my%20api.jar!/$resource").toURL()).assert()
            .isEqualTo(File("/tmp/my api.jar").path + "!/$resource")
        @Suppress("DEPRECATION")
        SchemaOverrideResources.sourceName(URL("jar:file:/tmp/raw space.jar!/$resource")).assert()
            .isEqualTo("/tmp/raw space.jar!/$resource")
        @Suppress("DEPRECATION")
        SchemaOverrideResources.sourceName(URL("jar:https://example.com/api.jar!/$resource")).assert()
            .isEqualTo("https://example.com/api.jar!/$resource")
        @Suppress("DEPRECATION")
        SchemaOverrideResources.sourceName(URL("file:/tmp/raw space/$resource")).assert()
            .isEqualTo("/tmp/raw space/$resource")
        SchemaOverrideResources.sourceName(URI("https://example.com/$resource").toURL()).assert()
            .isEqualTo("https://example.com/$resource")
    }
}
