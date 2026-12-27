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

import com.networknt.schema.InputFormat
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.math.BigInteger

/**
 * Direct coverage of every value shape, error branch, forward-compatible peer warning, and published-schema parity
 * in [SchemaDialect] / [SchemaDialectValues].
 */
class SchemaDialectValuesTest {
    private val mapper = jacksonObjectMapper()
    private val published = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
        .getSchema(mapper.writeValueAsString(ManifestSchema.schema), InputFormat.JSON)

    @Test
    fun `every keyword value shape refuses wrong types and malformed entries, matching manifest schema`() {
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
            "{keepPrefix, keepSuffix}, {redact: true}, or {strategy}" to mapOf("x-wow-mask" to emptyMap<String, Any>()),
            "{keepPrefix, keepSuffix}, {redact: true}, or {strategy}" to mapOf("x-wow-mask" to mapOf("redact" to false)),
            "{keepPrefix, keepSuffix}, {redact: true}, or {strategy}" to
                mapOf("x-wow-mask" to mapOf("redact" to true, "keepPrefix" to 1)),
            "{unit} or {pattern}" to mapOf("x-wow-temporal" to mapOf("unit" to "days", "pattern" to "yyyy")),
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
            val tree = ManifestTree.write(Manifest(defs = mapOf("s.D" to schema)))
            published.validate(mapper.writeValueAsString(tree), InputFormat.JSON).assert()
                .describedAs("published schema must also refuse $schema").isNotEmpty()
        }
    }

    @Test
    fun `x-wow-mask accepts partial keep, redact true, and strategy in both code and published schema`() {
        listOf(
            mapOf("keepPrefix" to 1),
            mapOf("keepSuffix" to 4),
            mapOf("keepPrefix" to 2, "keepSuffix" to 4),
            mapOf("redact" to true),
            mapOf("strategy" to "custom"),
        ).forEach { mask ->
            val schema = mapOf("type" to "string", "x-wow-mask" to mask)
            SchemaDialect.problems(schema).assert().describedAs("$mask").isEmpty()
            val tree = ManifestTree.write(Manifest(defs = mapOf("s.D" to schema)))
            published.validate(mapper.writeValueAsString(tree), InputFormat.JSON).assert()
                .describedAs("published schema must accept $mask").isEmpty()
        }
    }

    @Test
    fun `lenient mode warns on future 10x x-wow values and members while still refusing wrong primitive types`() {
        val warnings = mutableListOf<String>()
        val futurePeerSchema = mapOf(
            "type" to "string",
            "x-wow-sensitive" to mapOf("level" to "later", "futureNote" to "v10.1"),
            "x-wow-mask" to mapOf("tokenize" to "hmac"),
            "x-wow-temporal" to mapOf("unit" to "weeks", "zone" to "UTC"),
            "x-wow-text" to mapOf("analyzer" to "en"),
            "x-wow-reference" to mapOf("aggregate" to "order", "futureFlag" to true),
        )
        SchemaDialect.problems(futurePeerSchema, later = warnings::add).assert().isEmpty()
        warnings.assert().hasSize(7)
        warnings.joinToString("\n").assert().contains(
            "later",
            "futureNote",
            "unrecognized shape",
            "weeks",
            "zone",
            "analyzer",
            "futureFlag",
        )

        // Strict mode refuses every single one of those future extensions.
        SchemaDialect.problems(futurePeerSchema).assert().isNotEmpty()

        // Lenient mode still refuses wrong primitive types and mixed mutually-exclusive branches.
        listOf(
            mapOf("type" to "string", "x-wow-sensitive" to "display"),
            mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to 42)),
            mapOf("type" to "string", "x-wow-mask" to mapOf("keepPrefix" to "two")),
            mapOf("type" to "string", "x-wow-mask" to mapOf("redact" to true, "keepPrefix" to 1)),
            mapOf("type" to "string", "x-wow-mask" to mapOf("redact" to true, "keepPrefix" to "two")),
            mapOf("type" to "string", "x-wow-mask" to mapOf("redact" to false, "keepPrefix" to 1)),
            mapOf("type" to "string", "x-wow-mask" to mapOf("strategy" to 42, "keepSuffix" to 4)),
            mapOf("type" to "string", "x-wow-mask" to emptyMap<String, Any>()),
            mapOf("type" to "string", "x-wow-temporal" to mapOf("unit" to 42, "pattern" to "yyyy")),
            mapOf("type" to "string", "x-wow-temporal" to mapOf("unit" to "days", "pattern" to 7)),
            mapOf("type" to "string", "x-wow-text" to true),
        ).forEach { bad ->
            SchemaDialect.problems(bad, later = {}).assert().describedAs("$bad").isNotEmpty()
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
        SchemaDialect.WOW_KEYWORDS.assert().containsExactlyInAnyOrder(
            SchemaDialect.CLASS,
            SchemaDialect.GIVEN_UP,
            SchemaDialect.JSON_ALIAS,
            SchemaDialect.JSON_READER,
            SchemaDialect.SENSITIVE,
            SchemaDialect.MASK,
            SchemaDialect.TEMPORAL,
            SchemaDialect.DECIMAL,
            SchemaDialect.MONEY,
            SchemaDialect.DURATION,
            SchemaDialect.REFERENCE,
            SchemaDialect.ALIAS,
            SchemaDialect.TEXT,
            SchemaDialect.INDEX,
            SchemaDialect.ENUM_DESCRIPTIONS,
            SchemaDialect.TYPE_ID,
        )
    }
}
