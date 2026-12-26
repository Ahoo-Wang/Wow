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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonPropertyDescription
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import jakarta.validation.Constraint
import jakarta.validation.Payload
import jakarta.validation.constraints.AssertFalse
import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.DecimalMax
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Negative
import jakarta.validation.constraints.NegativeOrZero
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotEmpty
import jakarta.validation.constraints.Null
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.QueryIndex
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.generate.ModelSchemaGenerator
import me.ahoo.wow.manifest.tools.generate.ShadowComparison
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URLClassLoader
import java.util.Optional
import kotlin.reflect.KClass

/** Composed Jakarta constraint with no `@Inherited` meta-annotation, for interface & superclass getter tests. */
@Constraint(validatedBy = [])
@Pattern(regexp = "^1\\d{10}$")
@Target(AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.FIELD, AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
annotation class SgPhone(
    val message: String = "invalid phone",
    val groups: Array<KClass<*>> = [],
    val payload: Array<KClass<out Payload>> = [],
)

@Constraint(validatedBy = [])
@Size(max = 32)
@Target(AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.FIELD, AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
annotation class SgSkuCode(
    val message: String = "invalid sku",
    val groups: Array<KClass<*>> = [],
    val payload: Array<KClass<out Payload>> = [],
)

interface SgHasCode {
    @get:Size(max = 64)
    val code: String
}

data class SgSku(
    val id: String,
    @get:SgSkuCode override val code: String,
) : SgHasCode

data class SgFieldSku(
    val id: String,
    @field:SgSkuCode override val code: String,
) : SgHasCode

interface SgTitled {
    @get:JsonPropertyDescription("The title")
    val title: String
}

data class SgProduct(
    val id: String,
    override val title: String,
) : SgTitled

class SgComputedProduct(val id: String) : SgTitled {
    override val title: String get() = id
}

interface SgLabeled<T> {
    val label: T
}

open class SgBaseLabeled {
    open val label: String get() = "x"
}

class SgSubLabeled(val id: String) : SgBaseLabeled(), SgLabeled<String>

class SgWithPropertiesField(
    val id: String,
    @field:JsonPropertyDescription("Bag of labels")
    val properties: Map<String, String>,
)

data class SgAddr(val city: String)

interface SgHasAddr {
    @get:JsonUnwrapped
    val addr: SgAddr
}

class SgPickup(val id: String) : SgHasAddr {
    @get:JsonIgnore
    override val addr: SgAddr get() = SgAddr("store")
}

interface SgHasPhone {
    @get:SgPhone
    val phone: String

    @get:NotBlank
    val name: String

    @get:AssertTrue
    val accepted: Boolean

    @get:AssertFalse
    val revoked: Boolean
}

data class SgUserFromInterface(
    val id: String,
    override val phone: String,
    override val name: String,
    override val accepted: Boolean,
    override val revoked: Boolean,
) : SgHasPhone

open class SgBasePhone(
    @get:SgPhone open val phone: String,
    @get:NotBlank open val name: String,
    @get:AssertTrue open val accepted: Boolean,
)

class SgUserFromSuperclass(
    val id: String,
    override val phone: String,
    override val name: String,
    override val accepted: Boolean,
) : SgBasePhone(phone, name, accepted)

/** Exercises every Jakarta validation constraint handled by `ValidationBounds` through `SchemaIntrospector.complete`. */
class SgAllValidationBounds(
    val id: String,
    @field:AssertTrue val agreed: Boolean,
    @field:AssertFalse val disabled: Boolean,
    @field:NotBlank val title: String,
    @field:NotEmpty val summary: String,
    @field:Size(min = 2, max = 32) val code: String,
    @field:Pattern(regexp = "^[A-Z]+$") val upper: String,
    @field:Email val email: String,
    @field:Email(regexp = "^[^@]+@example\\.com$") val corpEmail: String,
    @field:Min(1) @field:Max(99) val count: Int,
    @field:DecimalMin("0.5") @field:DecimalMax("9.5") val ratio: Double,
    @field:DecimalMin(value = "0.0", inclusive = false)
    @field:DecimalMax(value = "100.0", inclusive = false)
    val strictRatio: Double,
    @field:Positive val positive: Int,
    @field:PositiveOrZero val nonNegative: Int,
    @field:Negative val negative: Int,
    @field:NegativeOrZero val nonPositive: Int,
    @field:NotEmpty
    @field:Size(min = 1, max = 5)
    val tags: List<String>,
    @field:NotEmpty
    @field:Size(min = 1, max = 4)
    val labels: Map<String, String>,
    @field:Size(max = 8)
    val note: Optional<String>,
    @field:Null val mustBeNull: String,
)

class SgIndexedState(
    val id: String,
    @QueryIndex(name = "by_code")
    val code: String,
)

/** Verifies [ShadowComparison] and `ModelSchemaGenerator` parity through `SchemaIntrospector.complete()` (#8862). */
@OptIn(ExperimentalCompilerApi::class)
class ShadowSchemaGeneratorTest {
    @Test
    fun `require passes when maps hold equal schemas regardless of keyword order`() {
        val victools = mapOf(
            "a.Item" to mapOf(
                "type" to "object",
                "properties" to mapOf("a" to mapOf("type" to "string"), "b" to mapOf("type" to "integer")),
                "required" to listOf("a", "b"),
            ),
        )
        val model = mapOf(
            "a.Item" to mapOf(
                "required" to listOf("a", "b"),
                "properties" to mapOf("a" to mapOf("type" to "string"), "b" to mapOf("type" to "integer")),
                "type" to "object",
            ),
        )
        ShadowComparison.differences(victools, model).assert().isEmpty()
        ShadowComparison.require(victools, model)

        val reorderedProps = mapOf(
            "a.Item" to mapOf(
                "type" to "object",
                "properties" to mapOf("b" to mapOf("type" to "integer"), "a" to mapOf("type" to "string")),
                "required" to listOf("a", "b"),
            ),
        )
        ShadowComparison.differences(victools, reorderedProps).map { it.place to it.what }.assert()
            .containsExactly("a.Item/properties#order" to "property order differs")
    }

    @Test
    fun `property order tracking ignores keyword order on a field named properties but checks its nested properties`() {
        val namedPropertiesVictools = mapOf(
            "a.Bag" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "properties" to mapOf("type" to "object", "description" to "Bag"),
                ),
            ),
        )
        val namedPropertiesModel = mapOf(
            "a.Bag" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "properties" to mapOf("description" to "Bag", "type" to "object"),
                ),
            ),
        )
        ShadowComparison.differences(namedPropertiesVictools, namedPropertiesModel).assert().isEmpty()

        val nestedPropertiesVictools = mapOf(
            "a.Bag" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "properties" to mapOf(
                        "type" to "object",
                        "properties" to mapOf("a" to mapOf("type" to "string"), "b" to mapOf("type" to "integer")),
                    ),
                ),
            ),
        )
        val nestedPropertiesModel = mapOf(
            "a.Bag" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "properties" to mapOf(
                        "type" to "object",
                        "properties" to mapOf("b" to mapOf("type" to "integer"), "a" to mapOf("type" to "string")),
                    ),
                ),
            ),
        )
        ShadowComparison.differences(nestedPropertiesVictools, nestedPropertiesModel)
            .map { it.place to it.what }.assert()
            .containsExactly("a.Bag/properties/properties/properties#order" to "property order differs")
    }

    @Test
    fun `differences reports missing, extra, keyword, list, and value mismatches`() {
        val victools = mapOf(
            "a.OnlyVictools" to mapOf("type" to "string"),
            "a.KeywordDiff" to mapOf("type" to "object", "additionalProperties" to true),
            "a.ExtraKeyword" to mapOf("type" to "string"),
            "a.ListItemDiff" to mapOf("required" to listOf("a", "b")),
            "a.ListSizeDiff" to mapOf("required" to listOf("a")),
            "a.ValueDiff" to mapOf("type" to "integer"),
        )
        val model = mapOf(
            "a.OnlyModel" to mapOf("type" to "string"),
            "a.KeywordDiff" to mapOf("type" to "object"),
            "a.ExtraKeyword" to mapOf("type" to "string", "format" to "uuid"),
            "a.ListItemDiff" to mapOf("required" to listOf("a", "c")),
            "a.ListSizeDiff" to mapOf("required" to listOf("a", "b")),
            "a.ValueDiff" to mapOf("type" to "string"),
        )
        val diffs = ShadowComparison.differences(victools, model)
        diffs.map { it.place to it.what }.assert().containsExactly(
            "a.ExtraKeyword/format" to "only the model writes it",
            "a.KeywordDiff/additionalProperties" to "only victools writes it",
            "a.ListItemDiff/required/1" to "they differ",
            "a.ListSizeDiff/required" to "they differ",
            "a.OnlyModel" to "the model defines it, victools does not",
            "a.OnlyVictools" to "victools defines it, the model does not",
            "a.ValueDiff/type" to "they differ",
        )
        val error = runCatching { ShadowComparison.require(victools, model) }.exceptionOrNull()
        error.assert().isInstanceOf(IllegalStateException::class.java)
        error!!.message.assert().contains("in 7 of 7 definitions", "a.ValueDiff/type: they differ")
    }

    @Test
    fun `require filters known differences and truncates output past twenty definitions`() {
        val victools = (1..25).associate { i -> "a.T$i" to mapOf("type" to "string") }
        val model = (1..25).associate { i -> "a.T$i" to mapOf("type" to "integer") }
        val allKnown = (1..25).mapTo(HashSet()) { i -> "a.T$i/type" }
        ShadowComparison.require(victools, model, known = allKnown)

        val error = runCatching { ShadowComparison.require(victools, model) }.exceptionOrNull()
        error.assert().isInstanceOf(IllegalStateException::class.java)
        error!!.message.assert().contains("in 25 of 25 definitions", "and 5 more")
    }

    @Test
    fun `SchemaIntrospector complete invokes shadow comparison and wraps shadow generator failures`() {
        val divergent = SchemaIntrospector(
            javaClass.classLoader,
            models = WrittenModels(),
            shadowGenerator = { _, _, _, _ -> ModelSchemaGenerator.Generated(emptyMap()) },
        )
        val mismatch = runCatching { divergent.complete(stateFragment(SgAllValidationBounds::class.java)) }
            .exceptionOrNull()
        mismatch.assert().isInstanceOf(IllegalStateException::class.java)
        mismatch!!.message.assert().contains("The schemas written from the walked model differ", "issues/8862")

        val crashing = SchemaIntrospector(
            javaClass.classLoader,
            models = WrittenModels(),
            shadowGenerator = { _, _, _, _ -> error("boom") },
        )
        val wrapped = runCatching { crashing.complete(stateFragment(SgAllValidationBounds::class.java)) }
            .exceptionOrNull()
        wrapped.assert().isInstanceOf(IllegalStateException::class.java)
        wrapped!!.message.assert().contains("walked-model schema generator failed", "issues/8862", "boom")
        wrapped.cause.assert().isInstanceOf(IllegalStateException::class.java)

        val overflowing = SchemaIntrospector(
            javaClass.classLoader,
            models = WrittenModels(),
            shadowGenerator = { _, _, _, _ -> throw StackOverflowError("cycle") },
        )
        val wrappedOverflow = runCatching { overflowing.complete(stateFragment(SgAllValidationBounds::class.java)) }
            .exceptionOrNull()
        wrappedOverflow.assert().isInstanceOf(IllegalStateException::class.java)
        wrappedOverflow!!.message.assert().contains("overflowed the stack", "issues/8862")
        wrappedOverflow.cause.assert().isInstanceOf(StackOverflowError::class.java)

        val missingIndexes = SchemaIntrospector(
            javaClass.classLoader,
            models = WrittenModels(),
            shadowGenerator = { inputs, types, existing, load ->
                val actual = ModelSchemaGenerator(inputs, load).generate(types, existing)
                ModelSchemaGenerator.Generated(actual.schemas)
            },
        )
        val indexDiff = runCatching { missingIndexes.complete(stateFragment(SgIndexedState::class.java)) }
            .exceptionOrNull()
        indexDiff.assert().isInstanceOf(IllegalStateException::class.java)
        indexDiff!!.message.assert().contains("x-wow-index")
    }

    @Test
    fun `Jakarta validation bounds and inherited constraints match victools through SchemaIntrospector complete`() {
        val allCompleted = SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
            .complete(stateFragment(SgAllValidationBounds::class.java))
        val allProps = (allCompleted.defs.values.single() as Map<*, *>)["properties"] as Map<*, *>
        (allProps["agreed"] as Map<*, *>)["const"].assert().isEqualTo(true)
        (allProps["disabled"] as Map<*, *>)["const"].assert().isEqualTo(false)
        (allProps["title"] as Map<*, *>)["minLength"].assert().isEqualTo(1)
        (allProps["summary"] as Map<*, *>)["minLength"].assert().isEqualTo(1)
        (allProps["corpEmail"] as Map<*, *>)["format"].assert().isEqualTo("email")
        (allProps["strictRatio"] as Map<*, *>)["exclusiveMinimum"].assert().isNotNull()
        (allProps["nonNegative"] as Map<*, *>)["minimum"].toString().assert().isEqualTo("0")
        (allProps["nonPositive"] as Map<*, *>)["maximum"].toString().assert().isEqualTo("0")
        (allProps["labels"] as Map<*, *>)["minProperties"].assert().isEqualTo(1)
        (allProps["tags"] as Map<*, *>)["minItems"].assert().isEqualTo(1)
        (allProps["tags"] as Map<*, *>)["maxItems"].assert().isEqualTo(5)
        (allProps["note"] as Map<*, *>)["maxLength"].assert().isEqualTo(8)
        (allProps["mustBeNull"] as Map<*, *>)["type"].assert().isEqualTo(listOf("string", "null"))

        val sku = SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
            .complete(stateFragment(SgSku::class.java))
        val skuProps = (sku.defs.values.single() as Map<*, *>)["properties"] as Map<*, *>
        (skuProps["code"] as Map<*, *>)["maxLength"].assert().isEqualTo(64)

        val fieldSku = SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
            .complete(stateFragment(SgFieldSku::class.java))
        val fieldSkuProps = (fieldSku.defs.values.single() as Map<*, *>)["properties"] as Map<*, *>
        (fieldSkuProps["code"] as Map<*, *>)["maxLength"].assert().isEqualTo(32)

        listOf(SgProduct::class.java, SgComputedProduct::class.java).forEach { type ->
            val completed = SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
                .complete(stateFragment(type))
            val props = (completed.defs.values.single() as Map<*, *>)["properties"] as Map<*, *>
            (props["title"] as Map<*, *>)["description"].assert().describedAs(type.simpleName).isNull()
        }

        val labeled = SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
            .complete(stateFragment(SgSubLabeled::class.java))
        val labeledDef = labeled.defs.values.single() as Map<*, *>
        ((labeledDef["properties"] as Map<*, *>)["label"] as Map<*, *>)["type"].assert().isEqualTo("string")
        (labeledDef["required"] as List<*>).assert().contains("label")

        SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
            .complete(stateFragment(SgWithPropertiesField::class.java))
        val pickup = SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
            .complete(stateFragment(SgPickup::class.java))
        val pickupDef = pickup.defs.values.single() as Map<*, *>
        pickupDef["allOf"].assert().isNull()
        (pickupDef["properties"] as Map<*, *>).keys.assert().containsExactly("id")
        listOf(SgUserFromInterface::class.java, SgUserFromSuperclass::class.java).forEach { type ->
            val completed = SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
                .complete(stateFragment(type))
            val props = (completed.defs.values.single() as Map<*, *>)["properties"] as Map<*, *>
            (props["name"] as Map<*, *>)["minLength"].assert().describedAs(type.simpleName).isEqualTo(1)
            (props["accepted"] as Map<*, *>)["const"].assert().describedAs(type.simpleName).isEqualTo(true)
        }
    }

    @ParameterizedTest(name = "-jvm-default={0}")
    @ValueSource(strings = ["no-compatibility", "enable"])
    fun `inherited default getters with generic nullability and JsonPropertyDescription match in both modes`(
        mode: String,
    ) {
        val compiled = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(
                SourceFile.kotlin("InheritedDefaults.kt", INHERITED_DEFAULTS),
                SourceFile.java("JavaTitled.java", JAVA_TITLED),
            )
            kotlincArguments = listOf("-jvm-default=$mode", "-Xemit-jvm-type-annotations")
            jvmTarget = "21"
        }.compile()
        compiled.exitCode.assert().withFailMessage { compiled.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val loader = URLClassLoader(arrayOf(compiled.outputDirectory.toURI().toURL()), javaClass.classLoader)
        val stateType = loader.loadClass("sg.InheritedDefaultState")
        val completed = SchemaIntrospector(loader, models = WrittenModels()).complete(stateFragment(stateType))
        val stateDef = completed.defs.values.single() as Map<*, *>
        val props = stateDef["properties"] as Map<*, *>
        (props["title"] as Map<*, *>)["description"].assert().describedAs("mode=$mode").isEqualTo("Computed title")
        (props["optionalNote"] as Map<*, *>)["maxLength"].assert().describedAs("mode=$mode").isEqualTo(8)

        val nonNullKeyed = SchemaIntrospector(loader, models = WrittenModels())
            .complete(stateFragment(loader.loadClass("sg.NonNullKeyedState")))
        val nonNullDef = nonNullKeyed.defs.values.single() as Map<*, *>
        val expectedKeyType: Any = if (mode == "enable") listOf("string", "null") else "string"
        ((nonNullDef["properties"] as Map<*, *>)["key"] as Map<*, *>)["type"].assert()
            .describedAs("mode=$mode").isEqualTo(expectedKeyType)
        if (mode != "enable") {
            (nonNullDef["required"] as List<*>).assert().describedAs("mode=$mode").contains("key")
        }

        listOf("sg.JavaTitledState", "sg.CompiledSubLabeledState").forEach { name ->
            SchemaIntrospector(loader, models = WrittenModels()).complete(stateFragment(loader.loadClass(name)))
        }
        val bounded = SchemaIntrospector(loader, models = WrittenModels())
            .complete(stateFragment(loader.loadClass("sg.BoundedOrderState")))
        val boundedDef = bounded.defs.values.single() as Map<*, *>
        ((boundedDef["properties"] as Map<*, *>)["key"] as Map<*, *>)["type"].assert()
            .describedAs("mode=$mode").isEqualTo(expectedKeyType)
        if (mode != "enable") {
            (boundedDef["required"] as List<*>).assert().describedAs("mode=$mode").contains("key")
        }
        val person = SchemaIntrospector(loader, models = WrittenModels())
            .complete(stateFragment(loader.loadClass("sg.PersonState")))
        val personProps = (person.defs.values.single() as Map<*, *>)["properties"] as Map<*, *>
        val displayName = personProps["displayName"] as Map<*, *>
        displayName["description"].assert().describedAs("mode=$mode").isNull()
        displayName["pattern"].assert().describedAs("mode=$mode").isNull()

        // Under -jvm-default=enable, an interface default getter with @QueryIndex compiles to a bridge on the state
        // class itself, so both victools and the walked-model generator accept it and emit identical x-wow-index.
        if (mode == "enable") {
            val indexedType = loader.loadClass("sg.IndexedDefaultState")
            val indexed = SchemaIntrospector(loader, models = WrittenModels()).complete(stateFragment(indexedType))
            val indexedDef = indexed.defs.values.single() as Map<*, *>
            indexedDef["x-wow-index"].assert().isNotNull()
        }
    }

    private companion object {
        val INHERITED_DEFAULTS = """
            package sg

            import com.fasterxml.jackson.annotation.JsonPropertyDescription
            import jakarta.validation.constraints.Size
            import me.ahoo.wow.api.query.annotation.QueryIndex
            import java.util.Optional

            interface Described {
                val name: String

                @get:JsonPropertyDescription("Computed title")
                val title: String get() = name
            }

            interface Keyed<K> {
                val first: K
                val key: K get() = first
            }

            class InheritedDefaultState(
                val id: String,
                override val name: String = "",
                override val first: String? = null,
                val optionalNote: Optional<@Size(max = 8) String> = Optional.empty(),
                val typedTags: List<@Size(max = 8) String> = emptyList(),
                val typedLabels: Map<String, @Size(max = 8) String> = emptyMap(),
            ) : Described, Keyed<String?>

            class NonNullKeyedState(
                val id: String,
                override val first: String = "",
            ) : Keyed<String>

            class JavaTitledState(val id: String) : JavaTitled {
                override fun getTitle(): String = id
            }

            interface CompiledLabeled<T> {
                val label: T
            }

            open class CompiledBaseLabeled {
                open val label: String get() = "x"
            }

            class CompiledSubLabeledState(val id: String) : CompiledBaseLabeled(), CompiledLabeled<String>

            interface BoundedKeyed<K : Comparable<K>> {
                val first: K
                val key: K get() = first
            }

            class BoundedOrderState(
                val id: String,
                override val first: String = "",
            ) : BoundedKeyed<String>

            interface NamedDisplay {
                @get:JsonPropertyDescription("Display name")
                @get:me.ahoo.wow.manifest.tools.SgPhone
                val displayName: String
            }

            interface PersonDisplay : NamedDisplay {
                val first: String
                override val displayName: String get() = first
            }

            class PersonState(
                val id: String,
                override val first: String = "",
            ) : PersonDisplay

            interface IndexedTitled {
                val name: String

                @get:QueryIndex(name = "by_title")
                val title: String get() = name
            }

            class IndexedDefaultState(
                val id: String,
                override val name: String = "",
            ) : IndexedTitled
        """.trimIndent() + "\n"

        val JAVA_TITLED = """
            package sg;

            import com.fasterxml.jackson.annotation.JsonPropertyDescription;

            public interface JavaTitled {
                @JsonPropertyDescription("Java title")
                String getTitle();
            }
        """.trimIndent() + "\n"
    }
}
