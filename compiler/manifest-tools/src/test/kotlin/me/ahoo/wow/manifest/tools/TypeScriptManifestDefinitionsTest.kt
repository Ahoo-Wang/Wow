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

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.probe.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import java.nio.file.Path

/**
 * What `typescript/wow-ai-tools`'s command tools read a Manifest's `$defs` by, held in the fixture their test reads
 * (`test/client/manifestDefinitions.test.ts`), so that a change of what the writer writes fails here until the fixture
 * follows, and the fixture's change runs that test:
 *
 * - `$defs`, the definitions the writer writes of commands that take the shapes the tools must read whole: the ones of
 *   [WriterShapesTest], computed properties, type ids, a nullable definition, a deep one and maps of exact numbers;
 * - `keywords`, each keyword of the dialect by how its value holds schemas: `one`, a `list`, one a name (`named`), or
 *   none (`value`), as the meta-schema of a definition says it, which [SchemaDialectTest] holds to the dialect.
 */
class TypeScriptManifestDefinitionsTest {
    /** What an order is of; its search code is computed, so no caller sends one (D460). */
    data class Product(val id: String, val code: String, val brandName: String) {
        val searchCode: String get() = "$brandName $code"
    }

    /** A sealed type told by its type id; the card's masked number is computed. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Payment {
        @JsonTypeName("card")
        data class Card(val holder: String, val number: String) : Payment {
            val masked: String get() = "****" + number.takeLast(4)
        }

        @JsonTypeName("bank")
        data class Bank(val holder: String) : Payment
    }

    /** A sealed type whose type id is a property each subtype computes, which a caller sends all the same. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    sealed interface Discount {
        val kind: String

        @JsonTypeName("percent")
        data class Percent(val percent: Int) : Discount {
            override val kind: String get() = "percent"
        }

        @JsonTypeName("amount")
        data class Amount(val amountMinor: Long) : Discount {
            override val kind: String get() = "amount"
        }
    }

    /** A sealed type as [Discount], one of whose subtypes is what a value with no type id is read as. */
    @JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.EXISTING_PROPERTY,
        property = "kind",
        defaultImpl = Shipping.Standard::class,
    )
    sealed interface Shipping {
        val kind: String

        @JsonTypeName("standard")
        data class Standard(val days: Int) : Shipping {
            override val kind: String get() = "standard"
        }

        @JsonTypeName("express")
        data class Express(val carrier: String) : Shipping {
            override val kind: String get() = "express"
        }
    }

    /** Computed properties of a command itself, of a value, a list's and a map's, and of subtypes. */
    data class CreateOrder(
        val product: Product,
        val lines: List<Product>,
        val byCode: Map<String, Product>,
        val payment: Payment,
        val discount: Discount,
        val shipping: Shipping,
    ) {
        val label: String get() = product.searchCode
    }

    enum class Misfire {
        @JsonProperty("coalesce")
        COALESCE,

        @JsonProperty("catch-up")
        CATCH_UP,
    }

    data class Rule(val cron: String, val misfire: Misfire)

    /** A value that may be null, of a definition of its own since [ReplaceRule] holds it too. */
    data class EnableJob(val job: String, val rule: Rule?)

    data class ReplaceRule(val rule: Rule)

    /** A command of classes that stand five deep, none of them recursive. */
    data class SyncTopology(val digest: String, val context: Context)

    data class Context(val name: String, val aggregates: List<Aggregate>)

    data class Aggregate(val name: String, val commands: List<Command>)

    data class Command(val name: String, val routes: List<Route>)

    data class Route(val method: String, val path: String)

    /** Numbers a double does not hold, as a map's values and in the lists of a map's. */
    data class AdjustStock(val bySku: Map<String, Long>, val batches: Map<String, List<Long>>)

    data class OrderState(val id: String)

    private val mapper = jacksonObjectMapper()

    private val definitions: Map<String, Any?> = SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels())
        .complete(
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "tools",
                        aggregates = listOf(
                            AggregateManifest(
                                "order",
                                state = StateManifest(schemaRef(OrderState::class.java.name)),
                                commands = COMMANDS.map { CommandManifest(it.simpleName, schema = schemaRef(it.name)) },
                            ),
                        ),
                    ),
                ),
            ),
        ).defs

    private val keywords: Map<String, String> = run {
        val meta: Map<String, Any?> = mapper.readValue(requireNotNull(javaClass.getResource(META_SCHEMA)).readText())
        val schema = (meta.getValue("\$defs") as Map<*, *>)["schema"] as Map<*, *>
        (schema["properties"] as Map<*, *>).entries.associate { (keyword, value) -> keyword as String to holds(value) }
    }

    /** How the value the meta-schema describes as [value] holds schemas. */
    private fun holds(value: Any?): String {
        val description = value as? Map<*, *> ?: return "value"
        return when {
            description["\$ref"] == "#/\$defs/schema" -> "one"
            description["\$ref"] == "#/\$defs/schemas" -> "list"
            (description["additionalProperties"] as? Map<*, *>)?.get("\$ref") == "#/\$defs/schema" -> "named"
            else -> "value"
        }
    }

    @Test
    fun `wow-ai-tools' fixture is what the writer writes, and the dialect's keywords`() {
        val written = ManifestJson.pretty(linkedMapOf("keywords" to keywords, "\$defs" to definitions)) + "\n"
        val fixture = Path.of(System.getProperty("wow-test.repository.root")).resolve(FIXTURE).toFile()
        if (System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)) {
            fixture.writeText(written)
        }
        val committed: Map<String, Any?> = mapper.readValue(fixture.readText())
        val expected: Map<String, Any?> = mapper.readValue(written)
        committed.assert()
            .describedAs(
                "Regenerate $FIXTURE with ./gradlew :manifest-tools:test --tests \"*TypeScriptManifestDefinitionsTest\" " +
                    "--rerun -Dwow-test.snapshot.update=true and pnpm exec prettier --write $FIXTURE, then make " +
                    "typescript/wow-ai-tools follow until its manifestDefinitions.test.ts passes.",
            )
            .isEqualTo(expected)
    }

    private companion object {
        const val META_SCHEMA = "/dialect/defs.meta-schema.json"
        const val FIXTURE = "typescript/wow-ai-tools/test/fixtures/manifest-definitions.json"

        val COMMANDS = listOf(
            WriterShapes::class.java,
            MoveHome::class.java,
            CreateOrder::class.java,
            EnableJob::class.java,
            ReplaceRule::class.java,
            SyncTopology::class.java,
            AdjustStock::class.java,
        )
    }
}
