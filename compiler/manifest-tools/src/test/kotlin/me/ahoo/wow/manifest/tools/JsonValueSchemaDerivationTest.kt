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
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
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
}
