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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.math.BigInteger

/** Direct coverage of every value shape, error branch, and numeric type in [SchemaDialect] / [SchemaDialectValues]. */
class SchemaDialectValuesTest {
    @Test
    fun `every keyword value shape refuses wrong types and malformed entries`() {
        val cases = listOf(
            "title" to mapOf("title" to 123),
            "x-wow-class" to mapOf(CLASS_KEYWORD to ""),
            "deprecated" to mapOf("deprecated" to "yes"),
            "minimum" to mapOf("minimum" to "low"),
            "multipleOf" to mapOf("multipleOf" to "two"),
            "type" to mapOf("type" to 42),
            "type[0]" to mapOf("type" to listOf("text")),
            "enum" to mapOf("enum" to "not-array"),
            "enum" to mapOf("enum" to emptyList<Any>()),
            "required" to mapOf("required" to "id"),
            "required[0]" to mapOf("required" to listOf(1)),
            "x-wow-alias" to mapOf("x-wow-alias" to emptyList<String>()),
            "x-wow-alias[0]" to mapOf("x-wow-alias" to listOf("")),
            "x-wow-enum-descriptions" to mapOf(SchemaDialect.ENUM_DESCRIPTIONS to emptyList<Any>()),
            "x-wow-enum-descriptions" to mapOf(SchemaDialect.ENUM_DESCRIPTIONS to emptyMap<String, Any>()),
            "x-wow-enum-descriptions.A" to mapOf(SchemaDialect.ENUM_DESCRIPTIONS to mapOf("A" to "")),
            "x-wow-text" to mapOf("x-wow-text" to true),
            "x-wow-sensitive" to mapOf("x-wow-sensitive" to "display"),
            "unknown property \"extra\"" to mapOf("x-wow-sensitive" to mapOf("level" to "display", "extra" to 1)),
            "x-wow-mask" to mapOf("x-wow-mask" to "full"),
            "x-wow-index" to mapOf("x-wow-index" to "bad"),
            "properties" to mapOf("properties" to emptyList<Any>()),
            "propertyNames" to mapOf("propertyNames" to false),
            "items" to mapOf("items" to 7),
            "write {}" to true,
            "omit the unreachable branch" to false,
            "omit the unreachable branch" to mapOf("not" to emptyMap<String, Any>()),
        )
        cases.forEach { (needle, schema) ->
            val problems = SchemaDialect.problems(schema)
            problems.assert().describedAs("$needle in $schema").isNotEmpty()
            problems.joinToString("\n").assert().describedAs("$needle in $schema").contains(needle)
        }
    }

    @Test
    fun `numeric shapes accept all finite JDK Number types and refuse non-finite or non-numeric values`() {
        val valid = mapOf(
            "minimum" to 1.toShort(),
            "maximum" to 10.toByte(),
            "exclusiveMinimum" to 0.5f,
            "exclusiveMaximum" to BigInteger.valueOf(100),
            "multipleOf" to 2L,
        )
        SchemaDialect.problems(valid).assert().isEmpty()

        val invalid = mapOf(
            "minimum" to Float.NaN,
            "maximum" to Float.POSITIVE_INFINITY,
            "exclusiveMinimum" to null,
            "exclusiveMaximum" to true,
            "multipleOf" to Any(),
        )
        val problems = SchemaDialect.problems(invalid)
        problems.assert().hasSize(5)
        problems.joinToString("\n").assert().contains(
            "non-finite number (NaN)",
            "non-finite number (Infinity)",
            "got null",
            "got boolean",
            "got Object",
        )
    }

    @Test
    fun `SchemaDialect problems reports manifest defs and route schemas and passes unknown x-wow to later`() {
        val warnings = mutableListOf<String>()
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    routes = listOf(
                        ServiceRouteManifest(
                            name = "list",
                            route = RouteManifest("GET", "/shop/list"),
                            parameters = listOf(
                                RouteParameterManifest(
                                    "q",
                                    RouteParameterManifest.Location.QUERY,
                                    mapOf("type" to "string", "x-wow-later" to true),
                                ),
                            ),
                            request = mapOf("type" to "object"),
                            response = mapOf("type" to "object", "x-wow-next" to 1),
                        ),
                    ),
                ),
            ),
            defs = mapOf("shop.State" to mapOf("type" to "object", "x-wow-def" to "ok")),
        )
        SchemaDialect.problems(manifest, warnings::add).assert().isEmpty()
        warnings.assert().hasSize(3)
        SchemaDialect.problems(manifest).assert().hasSize(3)
        SchemaDialect.keywords(SchemaDialect.Role.DOCUMENT).assert().contains("\$schema", "\$id", "\$defs")
    }
}
