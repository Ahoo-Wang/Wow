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
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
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
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.util.StdConverter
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

interface SgUntypedInterface {
    val holder: String
}

data class SgUntypedImpl(override val holder: String) : SgUntypedInterface

abstract class SgUntypedAbstract {
    abstract val holder: String
}

class SgStringConverter : StdConverter<SgConvertedFinal, String>() {
    override fun convert(value: SgConvertedFinal): String = value.raw
}

class SgFromStringConverter : StdConverter<String, SgConvertedFinal>() {
    override fun convert(value: String): SgConvertedFinal = SgConvertedFinal(value)
}

@JsonSerialize(converter = SgStringConverter::class)
@JsonDeserialize(converter = SgFromStringConverter::class)
data class SgConvertedFinal(val raw: String)

class SgPropTypeInfoNoneInterface(val id: String) {
    @get:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
    @get:JsonDeserialize(`as` = SgUntypedImpl::class)
    val card: SgUntypedInterface get() = SgUntypedImpl("a")
}

class SgPropTypeInfoNoneAbstract(val id: String) {
    @get:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
    val card: SgUntypedAbstract get() = error("unused")
}

class SgPropTypeInfoNameAbstract(val id: String) {
    @get:JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    val card: SgUntypedAbstract get() = error("unused")
}

class SgPropTypeInfoNameConverted(
    val id: String,
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    val card: SgConvertedFinal,
)

class SgPropTypeInfoNoneConverted(
    val id: String,
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
    val card: SgConvertedFinal,
)

data class SgSubA(override val holder: String) : SgUntypedInterface
data class SgSubB(override val holder: String) : SgUntypedInterface

class SgPropTypeInfoWithSubTypes(
    val id: String,
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(SgSubA::class, name = "a"),
        JsonSubTypes.Type(SgSubB::class, name = "b"),
    )
    val card: SgUntypedInterface,
)

/** Verifies `ModelSchemaGenerator` validation bounds, inheritance, and `-jvm-default` handling through `SchemaIntrospector.complete()` (#8862). */
@OptIn(ExperimentalCompilerApi::class)
class ModelSchemaGeneratorTest {
    @Suppress("UNCHECKED_CAST")
    private fun stateDef(type: Class<*>, loader: ClassLoader = javaClass.classLoader): Map<String, Any?> =
        SchemaIntrospector(loader, models = WrittenModels()).complete(stateFragment(type))
            .defs.values.single() as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun stateProps(type: Class<*>, loader: ClassLoader = javaClass.classLoader): Map<String, Any?> =
        stateDef(type, loader)["properties"] as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `Jakarta validation bounds and inherited constraints are written through SchemaIntrospector complete`() {
        val allProps = stateProps(SgAllValidationBounds::class.java)
        (allProps["agreed"] as Map<*, *>)["enum"].assert().isEqualTo(listOf(true))
        (allProps["disabled"] as Map<*, *>)["enum"].assert().isEqualTo(listOf(false))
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

        (stateProps(SgSku::class.java)["code"] as Map<*, *>)["maxLength"].assert().isEqualTo(64)
        (stateProps(SgFieldSku::class.java)["code"] as Map<*, *>)["maxLength"].assert().isEqualTo(32)

        listOf(SgProduct::class.java, SgComputedProduct::class.java).forEach { type ->
            (stateProps(type)["title"] as Map<*, *>)["description"].assert().describedAs(type.simpleName).isNull()
        }

        val labeledDef = stateDef(SgSubLabeled::class.java)
        ((labeledDef["properties"] as Map<*, *>)["label"] as Map<*, *>)["type"].assert().isEqualTo("string")
        (labeledDef["required"] as List<*>).assert().contains("label")

        (stateProps(SgWithPropertiesField::class.java)["properties"] as Map<*, *>)["description"]
            .assert().isEqualTo("Bag of labels")
        (stateDef(SgIndexedState::class.java)["x-wow-index"] as List<*>).assert().hasSize(1)

        val pickupDef = stateDef(SgPickup::class.java)
        pickupDef["allOf"].assert().isNull()
        (pickupDef["properties"] as Map<*, *>).keys.assert().containsExactly("id")
        listOf(SgUserFromInterface::class.java, SgUserFromSuperclass::class.java).forEach { type ->
            val props = stateProps(type)
            (props["phone"] as Map<*, *>)["pattern"].assert().describedAs(type.simpleName).isNull()
            (props["name"] as Map<*, *>)["minLength"].assert().describedAs(type.simpleName).isEqualTo(1)
            (props["accepted"] as Map<*, *>)["enum"].assert().describedAs(type.simpleName).isEqualTo(listOf(true))
            if (type == SgUserFromInterface::class.java) {
                (props["revoked"] as Map<*, *>)["enum"].assert().isEqualTo(listOf(false))
            }
        }
    }

    @Test
    fun `property-level JsonTypeInfo still runs type-level guards for untyped supertypes and custom converters`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
                .complete(stateFragment(SgPropTypeInfoNoneInterface::class.java))
        }.message.orEmpty().assert()
            .contains(SgUntypedInterface::class.java.name, "with no type id, as the class of the value")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
                .complete(stateFragment(SgPropTypeInfoNoneAbstract::class.java))
        }.message.orEmpty().assert()
            .contains(SgUntypedAbstract::class.java.name, "with no type id, as the class of the value")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
                .complete(stateFragment(SgPropTypeInfoNameAbstract::class.java))
        }.message.orEmpty().assert().contains(SgUntypedAbstract::class.java.name, "schemaOverrides")

        listOf(SgPropTypeInfoNameConverted::class.java, SgPropTypeInfoNoneConverted::class.java).forEach { type ->
            assertThrows<IllegalStateException> {
                SchemaIntrospector(javaClass.classLoader, models = WrittenModels()).complete(stateFragment(type))
            }.message.orEmpty().assert().describedAs(type.simpleName)
                .contains("Jackson does not write ${SgConvertedFinal::class.java.name} as an object")
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `declared property schemaOverride wins over property-level JsonTypeInfo and preserves x-wow-sensitive`() {
        val sensitiveSchema =
            """{"type":"object","properties":{"secret":{"type":"string","x-wow-sensitive":{"level":"confidential"}}}}"""
        listOf(
            SgPropTypeInfoNoneInterface::class.java,
            SgPropTypeInfoNameConverted::class.java,
            SgPropTypeInfoWithSubTypes::class.java,
        ).forEach { owner ->
            val completed = SchemaIntrospector(
                javaClass.classLoader,
                schemaOverrides = mapOf("${owner.name}#card" to sensitiveSchema),
                models = WrittenModels(),
            ).complete(stateFragment(owner))
            val props = (completed.defs.values.single() as Map<*, *>)["properties"] as Map<*, *>
            val card = props["card"] as Map<*, *>
            card["allOf"].assert().describedAs(owner.simpleName).isNull()
            card["anyOf"].assert().describedAs(owner.simpleName).isNull()
            val secret = (card["properties"] as Map<*, *>)["secret"] as Map<*, *>
            (secret["x-wow-sensitive"] as Map<*, *>)["level"].assert()
                .describedAs(owner.simpleName).isEqualTo("confidential")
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
        val props = stateProps(loader.loadClass("sg.InheritedDefaultState"), loader)
        (props["title"] as Map<*, *>)["description"].assert().describedAs("mode=$mode").isEqualTo("Computed title")
        (props["optionalNote"] as Map<*, *>)["maxLength"].assert().describedAs("mode=$mode").isEqualTo(8)
        ((props["typedTags"] as Map<*, *>)["items"] as Map<*, *>)["type"].assert()
            .describedAs("mode=$mode").isEqualTo("string")
        ((props["typedLabels"] as Map<*, *>)["additionalProperties"] as Map<*, *>)["type"].assert()
            .describedAs("mode=$mode").isEqualTo("string")

        val expectedKeyType: Any = if (mode == "enable") listOf("string", "null") else "string"
        listOf("sg.NonNullKeyedState", "sg.BoundedOrderState").forEach { name ->
            val def = stateDef(loader.loadClass(name), loader)
            ((def["properties"] as Map<*, *>)["key"] as Map<*, *>)["type"].assert()
                .describedAs("$name mode=$mode").isEqualTo(expectedKeyType)
            if (mode != "enable") (def["required"] as List<*>).assert().describedAs("$name mode=$mode").contains("key")
        }

        (stateProps(loader.loadClass("sg.JavaTitledState"), loader)["title"] as Map<*, *>)["description"]
            .assert().describedAs("mode=$mode").isNull()

        val compiledSubDef = stateDef(loader.loadClass("sg.CompiledSubLabeledState"), loader)
        ((compiledSubDef["properties"] as Map<*, *>)["label"] as Map<*, *>)["type"].assert()
            .describedAs("mode=$mode").isEqualTo("string")
        (compiledSubDef["required"] as List<*>).assert().describedAs("mode=$mode").contains("label")

        val displayName = stateProps(loader.loadClass("sg.PersonState"), loader)["displayName"] as Map<*, *>
        displayName["description"].assert().describedAs("mode=$mode").isNull()
        displayName["pattern"].assert().describedAs("mode=$mode").isNull()

        // Under -jvm-default=enable, an interface default getter with @QueryIndex compiles to a bridge on the state
        // class itself, so the walked-model generator accepts it and emits x-wow-index.
        if (mode == "enable") {
            stateDef(loader.loadClass("sg.IndexedDefaultState"), loader)["x-wow-index"].assert().isNotNull()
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
