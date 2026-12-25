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

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Mask
import me.ahoo.wow.api.query.annotation.MaskStrategy
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitiveValue
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.QueryKeywords
import me.ahoo.wow.manifest.tools.schema.RevealedDisplays
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Auto-derivation of primitive/scalar JSON Schemas for concrete `@JsonValue` wrapper classes (#9052).
 */
class JsonValueSchemaDerivationTest {
    class MaskedText(@get:JsonValue val value: String)

    class MethodCode(private val inner: String) {
        @JsonValue
        fun raw(): String = inner
    }

    class CountWrapper(@get:JsonValue val count: Int)

    class LongWrapper(@field:JsonValue val epoch: Long)

    class FlagWrapper(@get:JsonValue val active: Boolean)

    class RatioWrapper(@get:JsonValue val ratio: Double)

    class AmountWrapper(@get:JsonValue val amount: BigDecimal)

    class IdWrapper(@get:JsonValue val id: UUID)

    class TimestampWrapper(@get:JsonValue val at: Instant)

    class UnsignedWrapper(@get:JsonValue val code: UInt)

    @JvmInline
    value class FormattedInt(val raw: Int) {
        @JsonValue
        fun text(): String = "N-$raw"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): FormattedInt = FormattedInt(text.removePrefix("N-").toInt())
        }
    }

    enum class StatusCode(@get:JsonValue val wire: String) {
        OPEN("open"),
        CLOSED("closed"),
    }

    class DisabledJsonValue(
        @get:JsonValue(false) val value: String,
        val label: String,
    )

    data class InnerPayload(val a: String)

    class ObjectJsonValue(@get:JsonValue val inner: InnerPayload)

    @JsonSerialize(using = ToStringSerializer::class)
    class CustomSerializedJsonValue(@get:JsonValue val value: String)

    class DerivedState(
        val id: String,
        val masked: MaskedText,
        val optionalMasked: MaskedText? = null,
        val maskedList: List<MaskedText> = emptyList(),
        val maskedMap: Map<String, MaskedText> = emptyMap(),
        val code: MethodCode,
        val count: CountWrapper,
        val epoch: LongWrapper,
        val active: FlagWrapper,
        val ratio: RatioWrapper,
        val amount: AmountWrapper,
        val uuid: IdWrapper,
        val at: TimestampWrapper,
        val unsigned: UnsignedWrapper,
        val formatted: FormattedInt,
        val javaCode: JavaCode,
        val status: StatusCode,
        val disabled: DisabledJsonValue,
    )

    class ObjectJsonValueState(val id: String, val wrapped: ObjectJsonValue)

    class CustomSerializedState(val id: String, val custom: CustomSerializedJsonValue)

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `auto-derives primitive and scalar schemas for concrete @JsonValue wrapper classes`() {
        val completed = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(DerivedState::class.java))
        val state = defOf(completed, DerivedState::class.java)
        val properties = state["properties"] as Map<String, Map<String, Any?>>

        fun resolved(name: String): Map<String, Any?> {
            val schema = properties.getValue(name)
            val ref = schema["\$ref"] as? String ?: return schema
            val key = ref.removePrefix("#/\$defs/")
            return completed.defs.getValue(key) as Map<String, Any?>
        }

        resolved("masked").assert().isEqualTo(
            mapOf("type" to "string", "x-wow-class" to MaskedText::class.java.name),
        )
        resolved("code").assert().isEqualTo(
            mapOf("type" to "string", "x-wow-class" to MethodCode::class.java.name),
        )
        resolved("count").assert().isEqualTo(
            mapOf("type" to "integer", "format" to "int32", "x-wow-class" to CountWrapper::class.java.name),
        )
        resolved("epoch").assert().isEqualTo(
            mapOf("type" to "integer", "format" to "int64", "x-wow-class" to LongWrapper::class.java.name),
        )
        resolved("active").assert().isEqualTo(
            mapOf("type" to "boolean", "x-wow-class" to FlagWrapper::class.java.name),
        )
        resolved("ratio").assert().isEqualTo(
            mapOf("type" to "number", "x-wow-class" to RatioWrapper::class.java.name),
        )
        resolved("amount").assert().isEqualTo(
            mapOf("type" to "number", "format" to "decimal", "x-wow-class" to AmountWrapper::class.java.name),
        )
        resolved("uuid").assert().isEqualTo(
            mapOf("type" to "string", "format" to "uuid", "x-wow-class" to IdWrapper::class.java.name),
        )
        resolved("at").assert().isEqualTo(
            mapOf("type" to "string", "format" to "date-time", "x-wow-class" to TimestampWrapper::class.java.name),
        )
        resolved("unsigned").assert().isEqualTo(
            mapOf(
                "type" to "integer",
                "format" to "int64",
                "minimum" to 0,
                "maximum" to UInt.MAX_VALUE.toLong(),
                "x-wow-class" to UnsignedWrapper::class.java.name,
            ),
        )
        resolved("formatted").assert().isEqualTo(
            mapOf("type" to "string"),
        )
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `preserves enums, @JsonValue(false) beans, and Java @JsonValue sensitivity`() {
        val completed = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(DerivedState::class.java))
        val state = defOf(completed, DerivedState::class.java)
        val properties = state["properties"] as Map<String, Map<String, Any?>>

        fun resolved(name: String): Map<String, Any?> {
            val schema = properties.getValue(name)
            val ref = schema["\$ref"] as? String ?: return schema
            return completed.defs.getValue(ref.removePrefix("#/\$defs/")) as Map<String, Any?>
        }

        // Java @JsonValue class (no Kotlin metadata) derives scalar schema and preserves @Sensitive.
        properties.getValue("javaCode").assert().isEqualTo(
            mapOf(
                "type" to "string",
                "x-wow-class" to JavaCode::class.java.name,
                QueryKeywords.MASK_KEYWORD to mapOf("keepPrefix" to 0, "keepSuffix" to 0),
                QueryKeywords.SENSITIVE_KEYWORD to mapOf("level" to "display"),
            ),
        )
        // Enum with @JsonValue still flattens to its enum constants.
        resolved("status").assert().isEqualTo(
            mapOf(
                "type" to "string",
                "enum" to listOf("open", "closed"),
                "x-wow-class" to StatusCode::class.java.name,
            ),
        )
        // @JsonValue(false) is treated as a normal object bean, not a scalar.
        val disabled = resolved("disabled")
        disabled["type"].assert().isEqualTo("object")
        (disabled["properties"] as Map<*, *>).keys.assert().containsExactlyInAnyOrder("value", "label")
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `explicit schemaOverrides still take precedence over @JsonValue auto-derivation`() {
        val overrides = mapOf(
            MaskedText::class.java.name to """{"type":"string","pattern":"^[A-Z]+$"}""",
        )
        val completed = SchemaIntrospector(javaClass.classLoader, overrides)
            .complete(stateFragment(DerivedState::class.java))
        val state = defOf(completed, DerivedState::class.java)
        val properties = state["properties"] as Map<String, Map<String, Any?>>
        val maskedRef = properties.getValue("masked")["\$ref"] as String
        val maskedDef = completed.defs.getValue(maskedRef.removePrefix("#/\$defs/")) as Map<String, Any?>
        maskedDef.assert().isEqualTo(
            mapOf(
                "type" to "string",
                "pattern" to "^[A-Z]+$",
                "x-wow-class" to MaskedText::class.java.name,
            ),
        )
    }

    @Test
    fun `non-scalar @JsonValue and custom @JsonSerialize classes still require schemaOverrides`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(ObjectJsonValueState::class.java))
        }.message.assert().contains(ObjectJsonValue::class.java.name, "schemaOverrides")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(CustomSerializedState::class.java))
        }.message.assert().contains(CustomSerializedJsonValue::class.java.name, "schemaOverrides")
    }

    object FixedMaskStrategy : MaskStrategy {
        override fun mask(value: SensitiveValue): String = "***"
    }

    @JvmInline
    @Sensitive(SensitivityLevel.DISPLAY)
    value class SensitiveMaskedText(@get:JsonValue val value: String)

    @JvmInline
    @Sensitive(SensitivityLevel.CONFIDENTIAL)
    value class ConfidentialMaskedText(@get:JsonValue val value: String)

    @JvmInline
    @Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 2, keepSuffix = 3))
    value class PartialMaskedText(@get:JsonValue val value: String)

    @JvmInline
    @Sensitive(SensitivityLevel.DISPLAY, mask = Mask(strategy = FixedMaskStrategy::class))
    value class StrategyMaskedText(@get:JsonValue val value: String)

    @JvmInline
    value class PlainInlineText(@get:JsonValue val value: String)

    @Sensitive(SensitivityLevel.CONFIDENTIAL, mask = Mask(keepPrefix = 1, keepSuffix = 2))
    class SensitiveClassText(@get:JsonValue val value: String)

    @JvmInline
    @Sensitive(SensitivityLevel.CONFIDENTIAL)
    value class SensitiveFormattedInt(val raw: Int) {
        @JsonValue
        fun text(): String = "S-$raw"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): SensitiveFormattedInt = SensitiveFormattedInt(text.removePrefix("S-").toInt())
        }
    }

    data class NestedDelivery(
        val direct: SensitiveMaskedText,
        val nullable: SensitiveMaskedText? = null,
        val params: Map<String, SensitiveMaskedText> = emptyMap(),
        val items: List<SensitiveMaskedText> = emptyList(),
    )

    data class DeliveryContentState(
        val id: String,
        val direct: SensitiveMaskedText,
        val nullable: SensitiveMaskedText? = null,
        val templateParams: Map<String, SensitiveMaskedText> = emptyMap(),
        val items: List<SensitiveMaskedText> = emptyList(),
        val nested: NestedDelivery,
        val confidentialMap: Map<String, ConfidentialMaskedText> = emptyMap(),
        val confidentialList: List<ConfidentialMaskedText> = emptyList(),
        val partialMap: Map<String, PartialMaskedText> = emptyMap(),
        val strategyList: List<StrategyMaskedText> = emptyList(),
        val classDirect: SensitiveClassText,
        val classNullable: SensitiveClassText? = null,
        val classMap: Map<String, SensitiveClassText> = emptyMap(),
        val classList: List<SensitiveClassText> = emptyList(),
        val formattedDirect: SensitiveFormattedInt,
        val plainDirect: PlainInlineText,
        val plainNullable: PlainInlineText? = null,
        val plainMap: Map<String, PlainInlineText> = emptyMap(),
        val plainList: List<PlainInlineText> = emptyList(),
    )

    data class TightenedDeliveryState(
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val direct: SensitiveMaskedText,
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val nullable: SensitiveMaskedText? = null,
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val params: Map<String, SensitiveMaskedText> = emptyMap(),
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val items: List<SensitiveMaskedText> = emptyList(),
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 1, keepSuffix = 1))
        val customMaskParams: Map<String, SensitiveMaskedText> = emptyMap(),
    )

    data class TightenedOnlyConfidentialState(
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val params: Map<String, SensitiveMaskedText> = emptyMap(),
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val items: List<SensitiveMaskedText> = emptyList(),
    )

    data class LoosenedDeliveryState(
        @field:Sensitive(SensitivityLevel.DISPLAY)
        val params: Map<String, ConfidentialMaskedText> = emptyMap(),
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(TightenedUnionBranch::class, name = "secret"),
        JsonSubTypes.Type(PlainUnionBranch::class, name = "plain"),
    )
    sealed interface DeliveryUnion

    data class TightenedUnionBranch(
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val params: Map<String, SensitiveMaskedText> = emptyMap(),
    ) : DeliveryUnion

    data class PlainUnionBranch(val note: String) : DeliveryUnion

    data class UnionDeliveryState(val payload: DeliveryUnion)

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `emits x-wow-sensitive and x-wow-mask on auto-derived @Sensitive @JsonValue schemas in containers and defs`() {
        val completed = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(DeliveryContentState::class.java))
        val state = defOf(completed, DeliveryContentState::class.java)
        val properties = state["properties"] as Map<String, Map<String, Any?>>

        fun resolve(schema: Map<String, Any?>): Map<String, Any?> {
            val ref = schema["\$ref"] as? String ?: return schema
            return completed.defs.getValue(ref.removePrefix("#/\$defs/")) as Map<String, Any?>
        }

        val displaySensitive = mapOf("level" to "display")
        val confidentialSensitive = mapOf("level" to "confidential")
        val defaultMask = mapOf("keepPrefix" to 0, "keepSuffix" to 0)

        // @Sensitive @JvmInline value class with @get:JsonValue in Map, List, nullable, direct, nested (#9389).
        val maskedDef = defOf(completed, SensitiveMaskedText::class.java)
        maskedDef.assert().isEqualTo(
            mapOf(
                "type" to "string",
                "x-wow-class" to SensitiveMaskedText::class.java.name,
                QueryKeywords.SENSITIVE_KEYWORD to displaySensitive,
                QueryKeywords.MASK_KEYWORD to defaultMask,
            ),
        )
        val templateParams = properties.getValue("templateParams")
        templateParams[QueryKeywords.SENSITIVE_KEYWORD].assert().isEqualTo(displaySensitive)
        templateParams[QueryKeywords.MASK_KEYWORD].assert().isEqualTo(defaultMask)
        resolve(templateParams["additionalProperties"] as Map<String, Any?>).assert().isEqualTo(maskedDef)

        val items = properties.getValue("items")
        items[QueryKeywords.SENSITIVE_KEYWORD].assert().isEqualTo(displaySensitive)
        items[QueryKeywords.MASK_KEYWORD].assert().isEqualTo(defaultMask)
        resolve(items["items"] as Map<String, Any?>).assert().isEqualTo(maskedDef)

        properties.getValue("direct")[QueryKeywords.SENSITIVE_KEYWORD].assert().isEqualTo(displaySensitive)
        properties.getValue("nullable")[QueryKeywords.SENSITIVE_KEYWORD].assert().isEqualTo(displaySensitive)

        val nestedProps = (properties.getValue("nested")["properties"] as Map<String, Map<String, Any?>>)
        resolve(nestedProps.getValue("params")["additionalProperties"] as Map<String, Any?>).assert()
            .isEqualTo(maskedDef)
        resolve(nestedProps.getValue("items")["items"] as Map<String, Any?>).assert().isEqualTo(maskedDef)

        // CONFIDENTIAL level, custom keepPrefix/keepSuffix, and custom MaskStrategy.
        val confidentialDef = defOf(completed, ConfidentialMaskedText::class.java)
        confidentialDef[QueryKeywords.SENSITIVE_KEYWORD].assert().isEqualTo(confidentialSensitive)
        confidentialDef[QueryKeywords.MASK_KEYWORD].assert().isEqualTo(defaultMask)

        val partialElem = resolve(properties.getValue("partialMap")["additionalProperties"] as Map<String, Any?>)
        partialElem[QueryKeywords.SENSITIVE_KEYWORD].assert().isEqualTo(displaySensitive)
        partialElem[QueryKeywords.MASK_KEYWORD].assert().isEqualTo(mapOf("keepPrefix" to 2, "keepSuffix" to 3))

        val strategyElem = resolve(properties.getValue("strategyList")["items"] as Map<String, Any?>)
        strategyElem[QueryKeywords.SENSITIVE_KEYWORD].assert().isEqualTo(displaySensitive)
        strategyElem[QueryKeywords.MASK_KEYWORD].assert()
            .isEqualTo(mapOf("strategy" to FixedMaskStrategy::class.java.name))

        // Regular (non-value) @Sensitive @JsonValue class and @JsonValue method on value class.
        val classDef = defOf(completed, SensitiveClassText::class.java)
        classDef[QueryKeywords.SENSITIVE_KEYWORD].assert().isEqualTo(confidentialSensitive)
        classDef[QueryKeywords.MASK_KEYWORD].assert().isEqualTo(mapOf("keepPrefix" to 1, "keepSuffix" to 2))

        properties.getValue("formattedDirect")[QueryKeywords.SENSITIVE_KEYWORD].assert()
            .isEqualTo(confidentialSensitive)
        properties.getValue("formattedDirect")[QueryKeywords.MASK_KEYWORD].assert().isEqualTo(defaultMask)

        // Non-@Sensitive @JvmInline value class with @get:JsonValue must NOT emit x-wow-sensitive / x-wow-mask.
        val plainDef = defOf(completed, PlainInlineText::class.java)
        plainDef.containsKey(QueryKeywords.SENSITIVE_KEYWORD).assert().isFalse()
        plainDef.containsKey(QueryKeywords.MASK_KEYWORD).assert().isFalse()
        listOf("plainDirect", "plainNullable", "plainMap", "plainList").forEach { name ->
            properties.getValue(name).containsKey(QueryKeywords.SENSITIVE_KEYWORD).assert().describedAs(name).isFalse()
            properties.getValue(name).containsKey(QueryKeywords.MASK_KEYWORD).assert().describedAs(name).isFalse()
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `property-level @Sensitive tightening overrides value-type sensitivity cleanly across containers, unions, and RevealedDisplays`() {
        val tightened = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(TightenedDeliveryState::class.java))
        val props = defOf(tightened, TightenedDeliveryState::class.java)["properties"] as Map<String, Map<String, Any?>>
        val confidential = mapOf("level" to "confidential")
        val defaultMask = mapOf("keepPrefix" to 0, "keepSuffix" to 0)
        listOf("direct", "nullable", "params", "items").forEach { name ->
            props.getValue(name)[QueryKeywords.SENSITIVE_KEYWORD].assert().describedAs(name).isEqualTo(confidential)
            props.getValue(name)[QueryKeywords.MASK_KEYWORD].assert().describedAs(name).isEqualTo(defaultMask)
        }
        props.getValue("customMaskParams")[QueryKeywords.SENSITIVE_KEYWORD].assert()
            .isEqualTo(mapOf("level" to "display"))
        props.getValue("customMaskParams")[QueryKeywords.MASK_KEYWORD].assert()
            .isEqualTo(mapOf("keepPrefix" to 1, "keepSuffix" to 1))

        // Loosening from CONFIDENTIAL to DISPLAY on a property is still refused.
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(LoosenedDeliveryState::class.java))
        }.message.assert().contains("loosens", "CONFIDENTIAL", "DISPLAY")

        // Tightening inside a polymorphic union does not trigger a false alternative mask conflict.
        SchemaIntrospector(javaClass.classLoader).complete(stateFragment(UnionDeliveryState::class.java))

        // RevealedDisplays sees DISPLAY on un-tightened Map<String, SensitiveMaskedText>, but not when tightened to CONFIDENTIAL.
        val revealingStream = PublishedManifest("plan", "wow.shop.plan.state", revealsDisplay = true)
        val displayContract = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(DeliveryContentState::class.java))
            .let { m -> m.copyWith(contexts = m.contexts.map { it.copyWith(published = listOf(revealingStream)) }) }
        RevealedDisplays.problems(displayContract).assert().isEmpty()

        val confidentialOnlyContract = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(TightenedOnlyConfidentialState::class.java))
            .let { m -> m.copyWith(contexts = m.contexts.map { it.copyWith(published = listOf(revealingStream)) }) }
        RevealedDisplays.problems(confidentialOnlyContract).assert().hasSize(1)
    }
}
