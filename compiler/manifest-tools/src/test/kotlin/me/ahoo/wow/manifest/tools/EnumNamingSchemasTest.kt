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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.EnumNamingStrategies
import tools.jackson.databind.EnumNamingStrategy
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.EnumNaming
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.AnnotatedClass

class KebabEnumNaming : EnumNamingStrategy {
    override fun convertEnumToExternalName(
        config: MapperConfig<*>?,
        cls: AnnotatedClass?,
        enumName: String,
    ): String = enumName.lowercase().replace('_', '-')
}

@EnumNaming(KebabEnumNaming::class)
enum class EnRenamedMode {
    DELIVERY_MODE,
    PICKUP_MODE,
}

@EnumNaming(EnumNamingStrategies.LowerCamelCaseStrategy::class)
enum class EnCamelStatus {
    IN_PROGRESS,
    DONE_NOW,
}

@EnumNaming(KebabEnumNaming::class)
enum class EnMixedPropertyMode {
    @JsonProperty("custom-delivery")
    DELIVERY_MODE,
    PICKUP_MODE,
}

@JacksonAnnotationsInside
@EnumNaming(KebabEnumNaming::class)
annotation class EnBundledKebab

@EnBundledKebab
enum class EnBundledMode {
    FAST_TRACK,
    STANDARD_TRACK,
}

@EnumNaming(KebabEnumNaming::class)
enum class EnBodyMode {
    DELIVERY_MODE {
        override fun label(): String = "d"
    },
    PICKUP_MODE {
        override fun label(): String = "p"
    },
    ;

    abstract fun label(): String
}

@EnumNaming(KebabEnumNaming::class)
enum class EnSingleMode {
    ONLY_OPTION,
}

@EnumNaming(KebabEnumNaming::class)
enum class EnEmptyMode

@EnumNaming(KebabEnumNaming::class)
enum class EnJsonValueMode(@get:JsonValue val code: String) {
    DELIVERY_MODE("del"),
    PICKUP_MODE("pck"),
    ;

    companion object {
        @JvmStatic
        @JsonCreator
        fun from(code: String): EnJsonValueMode = entries.first { it.code == code }
    }
}

@EnumNaming(KebabEnumNaming::class)
@JsonFormat(shape = JsonFormat.Shape.NUMBER)
enum class EnNumberMode {
    DELIVERY_MODE,
    PICKUP_MODE,
}

data class EnState(
    val mode: EnRenamedMode,
    val status: EnCamelStatus,
    val mixed: EnMixedPropertyMode,
    val bundled: EnBundledMode,
    val bodyMode: EnBodyMode,
    val single: EnSingleMode,
    val nullable: EnRenamedMode? = null,
    val list: List<EnRenamedMode> = emptyList(),
    val keyed: Map<EnRenamedMode, Int> = emptyMap(),
    val jsonValue: EnJsonValueMode = EnJsonValueMode.DELIVERY_MODE,
)

data class EnEmptyHolder(val empty: EnEmptyMode? = null)

data class EnNumberHolder(val mode: EnNumberMode)

class EnIntEnumSerializer : ValueSerializer<EnCustomIntMode>() {
    override fun serialize(value: EnCustomIntMode, gen: JsonGenerator, ctxt: SerializationContext) {
        gen.writeNumber(value.ordinal)
    }
}

class EnIntEnumDeserializer : tools.jackson.databind.ValueDeserializer<EnCustomIntMode>() {
    override fun deserialize(
        p: tools.jackson.core.JsonParser,
        ctxt: tools.jackson.databind.DeserializationContext,
    ): EnCustomIntMode = EnCustomIntMode.entries[p.intValue]
}

@EnumNaming(KebabEnumNaming::class)
@JsonSerialize(using = EnIntEnumSerializer::class)
@tools.jackson.databind.annotation.JsonDeserialize(using = EnIntEnumDeserializer::class)
enum class EnCustomIntMode {
    DELIVERY_MODE,
    PICKUP_MODE,
}

data class EnCustomIntHolder(val mode: EnCustomIntMode)

data class EnOverrideHolder(val mode: EnRenamedMode)

/**
 * An enumeration under `@EnumNaming` (#7938): its schema lists the wire names Wow's JSON writes and reads, honoring
 * per-constant `@JsonProperty`, `@JacksonAnnotationsInside` bundles, constant-specific class bodies, `@JsonValue`
 * precedence, `@JsonFormat(shape = NUMBER)` refusal, and explicit `schemaOverrides`.
 */
class EnumNamingSchemasTest {
    private fun complete(
        type: Class<*>,
        overrides: Map<String, String> = emptyMap(),
    ) = SchemaIntrospector(javaClass.classLoader, schemaOverrides = overrides).complete(stateFragment(type))

    @Suppress("UNCHECKED_CAST")
    private fun propertyOf(manifest: Manifest, holder: Class<*>, name: String): Map<String, Any?> {
        val properties = defOf(manifest, holder)["properties"] as Map<String, Any?>
        return properties.getValue(name) as Map<String, Any?>
    }

    private fun resolveSchema(manifest: Manifest, schema: Map<String, Any?>): Map<String, Any?> {
        val ref = schema["\$ref"] as? String ?: return schema
        @Suppress("UNCHECKED_CAST")
        return manifest.defs.getValue(ref.removePrefix("#/\$defs/")) as Map<String, Any?>
    }

    private fun allowedValuesOf(schema: Map<String, Any?>): List<String> = when {
        "enum" in schema -> (schema["enum"] as List<*>).map { it as String }
        "const" in schema -> listOf(schema["const"] as String)
        else -> emptyList()
    }

    private fun <E : Enum<E>> assertRoundTrip(enumClass: Class<E>, schema: Map<String, Any?>) {
        schema["type"].assert().isEqualTo("string")
        val names = allowedValuesOf(schema)
        val constants = enumClass.enumConstants.toList()
        names.assert().hasSize(constants.size)
        constants.zip(names).forEach { (constant, wire) ->
            StateJson.mapper.writeValueAsString(constant).assert().isEqualTo("\"$wire\"")
            StateJson.mapper.readValue("\"$wire\"", enumClass).assert().isEqualTo(constant)
            WowJson.mapper.writeValueAsString(constant).assert().isEqualTo("\"$wire\"")
            WowJson.mapper.readValue("\"$wire\"", enumClass).assert().isEqualTo(constant)
        }
    }

    private fun <E : Enum<E>> assertProperty(manifest: Manifest, name: String, enumClass: Class<E>) {
        assertRoundTrip(enumClass, resolveSchema(manifest, propertyOf(manifest, EnState::class.java, name)))
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `every @EnumNaming shape lists the exact wire names Wow's JSON writes and reads`() {
        val manifest = complete(EnState::class.java)
        assertProperty(manifest, "mode", EnRenamedMode::class.java)
        assertProperty(manifest, "status", EnCamelStatus::class.java)
        assertProperty(manifest, "mixed", EnMixedPropertyMode::class.java)
        assertProperty(manifest, "bundled", EnBundledMode::class.java)
        assertProperty(manifest, "bodyMode", EnBodyMode::class.java)
        assertProperty(manifest, "single", EnSingleMode::class.java)
        assertProperty(manifest, "jsonValue", EnJsonValueMode::class.java)
        val nullable = propertyOf(manifest, EnState::class.java, "nullable")
        val nullableType = (nullable["anyOf"] as List<Map<String, Any?>>).first { it["type"] != "null" }
        allowedValuesOf(resolveSchema(manifest, nullableType)).assert().containsExactly("delivery-mode", "pickup-mode")
        val items = propertyOf(manifest, EnState::class.java, "list")["items"] as Map<String, Any?>
        allowedValuesOf(resolveSchema(manifest, items)).assert().containsExactly("delivery-mode", "pickup-mode")
    }

    @Test
    fun `empty @EnumNaming enum completes cleanly and numeric @JsonFormat is still refused`() {
        complete(EnEmptyHolder::class.java).defs.assert().containsKey("shop.plan")
        assertThrownBy<IllegalStateException> { complete(EnNumberHolder::class.java) }
            .message().contains(EnNumberMode::class.java.name)
    }

    @Test
    fun `explicit schemaOverrides entry still wins over @EnumNaming`() {
        val manifest = complete(
            EnOverrideHolder::class.java,
            overrides = mapOf(EnRenamedMode::class.java.name to """{"type":"string","enum":["override-only"]}"""),
        )
        val schema = resolveSchema(manifest, propertyOf(manifest, EnOverrideHolder::class.java, "mode"))
        allowedValuesOf(schema).assert().containsExactly("override-only")
        // Without an override, a custom serializer on an @EnumNaming enum still hits SchemaOverrides' refusal.
        assertThrownBy<IllegalStateException> { complete(EnCustomIntHolder::class.java) }
            .message().contains(EnCustomIntMode::class.java.name, "schemaOverrides")
        // With an explicit schemaOverrides entry, the declared integer schema wins.
        val intManifest = complete(
            EnCustomIntHolder::class.java,
            overrides = mapOf(EnCustomIntMode::class.java.name to """{"type":"integer","format":"int32"}"""),
        )
        resolveSchema(intManifest, propertyOf(intManifest, EnCustomIntHolder::class.java, "mode"))["type"]
            .assert().isEqualTo("integer")
    }
}
