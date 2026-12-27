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
import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.annotation.ObjectIdGenerators
import com.networknt.schema.InputFormat
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import java.math.BigDecimal

/**
 * Verifies that numeric and boolean `@JsonValue` enum schemas match serialized constants across Jackson 3.1.9 and
 * 3.2.3 (including nullable, nested, custom-serializer, and legacy-baseline compatibility), and that `schemaOverrides`
 * for `Owner#prop`, inherited `Base#prop`, and `@JvmInline value class` `@JsonValue` + `@JsonCreator` apply on
 * `WRITE_ONLY` properties (#11272).
 */
class NumericJsonValueEnumSchemaTest {
    enum class ShortPriority(@get:JsonValue val code: Short) {
        LOW(1),
        HIGH(2),
        ;

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(code: Short): ShortPriority = entries.first { it.code == code }
        }
    }

    enum class IntLevel(@get:JsonValue val level: Int) {
        INFO(10),
        WARN(20),
        ERROR(30),
        ;

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(level: Int): IntLevel = entries.first { it.level == level }
        }
    }

    enum class LongCode(@get:JsonValue val id: Long) {
        FIRST(1L),
        BIG(9007199254740993L),
        ;

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(id: Long): LongCode = entries.first { it.id == id }
        }
    }

    enum class DecimalRate(@get:JsonValue val rate: BigDecimal) {
        HALF(BigDecimal("0.5")),
        FULL(BigDecimal("1.25")),
        ;

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(rate: BigDecimal): DecimalRate = entries.first { it.rate.compareTo(rate) == 0 }
        }
    }

    enum class TextStatus(@get:JsonValue val wire: String) {
        OPEN("open"),
        CLOSED("closed"),
        ;

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(wire: String): TextStatus = entries.first { it.wire == wire }
        }
    }

    enum class SingleInt(@get:JsonValue val code: Int) {
        ONLY(7),
        ;

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(code: Int): SingleInt = entries.first { it.code == code }
        }
    }

    enum class EmptyInt(@get:JsonValue val code: Int)

    enum class BoolFlag(@get:JsonValue val enabled: Boolean) {
        ON(true),
        OFF(false),
        ;

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(enabled: Boolean): BoolFlag = if (enabled) ON else OFF
        }
    }

    enum class OptionalCode(@get:JsonValue val code: Int?) {
        NONE(null),
        ONE(1),
        ;

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(code: Int?): OptionalCode = entries.first { it.code == code }
        }
    }

    enum class AllNullCode(@get:JsonValue val code: Int?) {
        ONLY(null),
        ;

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(code: Int?): AllNullCode {
                require(code == null) { "Expected null" }
                return ONLY
            }
        }
    }

    enum class OuterCode(@get:JsonValue val inner: IntLevel) {
        FIRST(IntLevel.INFO),
        LAST(IntLevel.ERROR),
        ;

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(level: Int): OuterCode = entries.first { it.inner.level == level }
        }
    }

    enum class SpecialDouble(@get:JsonValue val value: Double) {
        ONE(1.0),
        NAN(Double.NaN),
    }

    enum class NonScalarInner(@get:JsonValue val items: List<String>) {
        ONE(listOf("a")),
    }

    enum class OuterNonScalar(@get:JsonValue val inner: NonScalarInner) {
        FIRST(NonScalarInner.ONE),
    }

    class CustomEnumSerializer : ValueSerializer<CustomSerializedJsonValueEnum>() {
        override fun serialize(
            value: CustomSerializedJsonValueEnum,
            gen: JsonGenerator,
            ctxt: SerializationContext,
        ) {
            gen.writeNumber(value.items.size)
        }
    }

    @JsonSerialize(using = CustomEnumSerializer::class)
    enum class CustomSerializedJsonValueEnum(@get:JsonValue val items: List<String>) {
        ONE(listOf("a")),
    }

    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class)
    enum class IdentityJsonValueEnum(@get:JsonValue val code: Int) {
        ONE(1),
    }

    class InnerPlainCustomSerializer : ValueSerializer<InnerCustomSerializedEnum>() {
        override fun serialize(
            value: InnerCustomSerializedEnum,
            gen: JsonGenerator,
            ctxt: SerializationContext,
        ) {
            gen.writeNumber(value.ordinal)
        }
    }

    @JsonSerialize(using = InnerPlainCustomSerializer::class)
    enum class InnerCustomSerializedEnum {
        ZERO,
        ONE,
    }

    enum class OuterCustomSerialized(@get:JsonValue val inner: InnerCustomSerializedEnum) {
        FIRST(InnerCustomSerializedEnum.ZERO),
        SECOND(InnerCustomSerializedEnum.ONE),
    }

    data class OuterCustomSerializedHolder(val outer: OuterCustomSerialized)

    data class NumericEnumState(
        val shortPriority: ShortPriority,
        val intLevel: IntLevel,
        val longCode: LongCode,
        val decimalRate: DecimalRate,
        val textStatus: TextStatus,
        val singleInt: SingleInt,
        val boolFlag: BoolFlag,
        val optionalCode: OptionalCode,
        val allNullCode: AllNullCode,
        val outerCode: OuterCode,
        val emptyInt: EmptyInt? = null,
    )

    data class SpecialDoubleHolder(val special: SpecialDouble)
    data class OuterNonScalarHolder(val nested: OuterNonScalar)
    data class CustomSerializedHolder(val custom: CustomSerializedJsonValueEnum)
    data class IdentityEnumHolder(val identity: IdentityJsonValueEnum)

    open class BaseWriteOnlyCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: SomeBean,
    )

    class SubWriteOnlyCmd(secret: SomeBean) : BaseWriteOnlyCmd(secret)

    data class SomeBean(val raw: String)

    @JvmInline
    value class CreatorStringOfBean(val bean: SomeBean) {
        @JsonValue
        fun json(): String = bean.raw

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): CreatorStringOfBean = CreatorStringOfBean(SomeBean(text))
        }
    }

    data class WriteOnlyState(val id: String)

    data class WriteOnlyCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val bean: CreatorStringOfBean,
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val plain: SomeBean,
    )

    data class ParamWriteOnlyCmd(
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val paramPlain: SomeBean,
    )

    private fun commandFragment(command: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "plan",
                        state = StateManifest(schemaRef(WriteOnlyState::class.java.name)),
                        commands = listOf(
                            CommandManifest(
                                command.simpleName,
                                schema = schemaRef(command.name),
                                routes = listOf(RouteManifest("POST", "/shop/plan/{id}/run")),
                            ),
                        ),
                    ),
                ),
            ),
        ),
    )

    @Suppress("UNCHECKED_CAST")
    private fun rawProp(manifest: Manifest, owner: Class<*>, prop: String): Map<String, Any?> =
        (defOf(manifest, owner)["properties"] as Map<String, Map<String, Any?>>).getValue(prop)

    @Suppress("UNCHECKED_CAST")
    private fun resolveProp(manifest: Manifest, owner: Class<*>, prop: String): Map<String, Any?> {
        val schema = rawProp(manifest, owner, prop)
        val ref = schema["\$ref"] as? String ?: return schema
        return manifest.defs.getValue(ref.removePrefix("#/\$defs/")) as Map<String, Any?>
    }

    private fun assertConstantsSatisfySchema(enumClass: Class<out Enum<*>>, schema: Map<String, Any?>) {
        val validator = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
            .getSchema(WowJson.mapper.writeValueAsString(schema), InputFormat.JSON)
        enumClass.enumConstants.forEach { constant ->
            val wowJson = WowJson.mapper.writeValueAsString(constant)
            validator.validate(wowJson, InputFormat.JSON).assert()
                .describedAs("${enumClass.simpleName}.${constant.name} ($wowJson) vs $schema").isEmpty()
            val stateJson = StateJson.mapper.writeValueAsString(constant)
            validator.validate(stateJson, InputFormat.JSON).assert()
                .describedAs("${enumClass.simpleName}.${constant.name} ($stateJson) vs $schema").isEmpty()
        }
    }

    @Test
    fun `numeric @JsonValue enums emit numeric type, format and values that every constant satisfies`() {
        val completed = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(NumericEnumState::class.java))

        val shortSchema = resolveProp(completed, NumericEnumState::class.java, "shortPriority")
        shortSchema["type"].assert().isEqualTo("integer")
        shortSchema["format"].assert().isEqualTo("int32")
        shortSchema["enum"].assert().isEqualTo(listOf(1, 2))
        assertConstantsSatisfySchema(ShortPriority::class.java, shortSchema)

        val intSchema = resolveProp(completed, NumericEnumState::class.java, "intLevel")
        intSchema["type"].assert().isEqualTo("integer")
        intSchema["format"].assert().isEqualTo("int32")
        intSchema["enum"].assert().isEqualTo(listOf(10, 20, 30))
        assertConstantsSatisfySchema(IntLevel::class.java, intSchema)

        val longSchema = resolveProp(completed, NumericEnumState::class.java, "longCode")
        longSchema["type"].assert().isEqualTo("integer")
        longSchema["format"].assert().isEqualTo("int64")
        longSchema["enum"].assert().isEqualTo(listOf<Number>(1, 9007199254740993L))
        assertConstantsSatisfySchema(LongCode::class.java, longSchema)

        val decimalSchema = resolveProp(completed, NumericEnumState::class.java, "decimalRate")
        decimalSchema["type"].assert().isEqualTo("number")
        decimalSchema["format"].assert().isEqualTo("decimal")
        assertConstantsSatisfySchema(DecimalRate::class.java, decimalSchema)

        val singleSchema = resolveProp(completed, NumericEnumState::class.java, "singleInt")
        singleSchema["type"].assert().isEqualTo("integer")
        singleSchema["format"].assert().isEqualTo("int32")
        singleSchema["enum"].assert().isEqualTo(listOf(7))
        singleSchema.containsKey("const").assert().isFalse()
        assertConstantsSatisfySchema(SingleInt::class.java, singleSchema)

        val boolSchema = resolveProp(completed, NumericEnumState::class.java, "boolFlag")
        boolSchema["type"].assert().isEqualTo("boolean")
        boolSchema["enum"].assert().isEqualTo(listOf(true, false))
        assertConstantsSatisfySchema(BoolFlag::class.java, boolSchema)

        // Control: text @JsonValue enum remains string.
        val textSchema = resolveProp(completed, NumericEnumState::class.java, "textStatus")
        textSchema["type"].assert().isEqualTo("string")
        textSchema["enum"].assert().isEqualTo(listOf("open", "closed"))
        assertConstantsSatisfySchema(TextStatus::class.java, textSchema)
    }

    @Test
    fun `nullable, chained, and empty numeric @JsonValue enums emit valid schemas`() {
        val completed = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(NumericEnumState::class.java))

        val optionalSchema = resolveProp(completed, NumericEnumState::class.java, "optionalCode")
        optionalSchema["type"].assert().isEqualTo(listOf("integer", "null"))
        optionalSchema["format"].assert().isEqualTo("int32")
        optionalSchema["enum"].assert().isEqualTo(listOf(null, 1))
        assertConstantsSatisfySchema(OptionalCode::class.java, optionalSchema)

        val allNullSchema = resolveProp(completed, NumericEnumState::class.java, "allNullCode")
        allNullSchema["type"].assert().isEqualTo("null")
        allNullSchema.containsKey("format").assert().isFalse()
        allNullSchema.containsKey("const").assert().isFalse()
        allNullSchema["enum"].assert().isEqualTo(listOf<Any?>(null))
        assertConstantsSatisfySchema(AllNullCode::class.java, allNullSchema)

        val outerSchema = resolveProp(completed, NumericEnumState::class.java, "outerCode")
        outerSchema["type"].assert().isEqualTo("integer")
        outerSchema["format"].assert().isEqualTo("int32")
        outerSchema["enum"].assert().isEqualTo(listOf(10, 30))
        assertConstantsSatisfySchema(OuterCode::class.java, outerSchema)

        val emptySchema = resolveProp(completed, NumericEnumState::class.java, "emptyInt").let { prop ->
            val anyOf = prop["anyOf"] as? List<*>
            if (anyOf != null) {
                val nonNull = anyOf.filterIsInstance<Map<*, *>>().first { it["type"] != "null" }
                val ref = nonNull["\$ref"] as? String
                if (ref != null) completed.defs.getValue(ref.removePrefix("#/\$defs/")) as Map<*, *> else nonNull
            } else {
                prop
            }
        }
        val emptyTypes = emptySchema["type"].let { if (it is List<*>) it else listOf(it) }
        emptyTypes.assert().contains("integer")
        emptySchema["format"].assert().isEqualTo("int32")
        emptySchema.containsKey("enum").assert().isFalse()
        emptySchema.containsKey("const").assert().isFalse()
    }

    @Test
    fun `incompatible @JsonValue enum tokens, nested non-scalars, custom serializers, and @JsonIdentityInfo stop`() {
        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(SpecialDoubleHolder::class.java))
        }.message().contains(SpecialDouble::class.java.name, "schemaOverrides")

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(OuterNonScalarHolder::class.java))
        }.message().contains(OuterNonScalar::class.java.name, "schemaOverrides")

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(CustomSerializedHolder::class.java))
        }.message().contains(CustomSerializedJsonValueEnum::class.java.name, "schemaOverrides")

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(IdentityEnumHolder::class.java))
        }.message().contains(IdentityJsonValueEnum::class.java.name, "schemaOverrides", "and give it a reader.")

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(OuterCustomSerializedHolder::class.java))
        }.message().contains(OuterCustomSerialized::class.java.name, "schemaOverrides")
    }

    @Test
    fun `legacy type-string baselines for unchanged numeric and boolean @JsonValue enums pass compatibility gates`() {
        val current = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(NumericEnumState::class.java))
        val intSchema = resolveProp(current, NumericEnumState::class.java, "intLevel")
        val longSchema = resolveProp(current, NumericEnumState::class.java, "longCode")
        val decimalSchema = resolveProp(current, NumericEnumState::class.java, "decimalRate")
        val singleSchema = resolveProp(current, NumericEnumState::class.java, "singleInt")
        val boolSchema = resolveProp(current, NumericEnumState::class.java, "boolFlag")
        val optionalSchema = resolveProp(current, NumericEnumState::class.java, "optionalCode")

        val baselineDefs = mapOf(
            "IntLevel" to mapOf("type" to "string", "enum" to listOf(10, 20, 30)),
            "LongCode" to mapOf("type" to "string", "enum" to listOf(1, 9007199254740993L)),
            "DecimalRate" to mapOf("type" to "string", "enum" to listOf(0.5, 1.25)),
            "IntegralDecimal" to mapOf("type" to "string", "enum" to listOf(1, 2)),
            "SingleInt" to mapOf("type" to "string", "const" to 7),
            "BoolFlag" to mapOf("type" to "string", "enum" to listOf(true, false)),
            "OptionalCode" to mapOf("type" to "string", "enum" to listOf(null, 1)),
            "OptionalString" to mapOf("type" to "string", "enum" to listOf(null, "open")),
            "AllNull" to mapOf("type" to "string", "const" to null),
            "SelfLegacy" to mapOf("type" to "string", "enum" to listOf(1, 2)),
        )
        val currentDefs = mapOf(
            "IntLevel" to intSchema,
            "LongCode" to longSchema,
            "DecimalRate" to decimalSchema,
            "IntegralDecimal" to mapOf("type" to "number", "format" to "decimal", "enum" to listOf(1, 2)),
            "SingleInt" to singleSchema,
            "BoolFlag" to boolSchema,
            "OptionalCode" to optionalSchema,
            "OptionalString" to mapOf("type" to listOf("string", "null"), "enum" to listOf(null, "open")),
            "AllNull" to mapOf("type" to "null", "const" to null),
            "SelfLegacy" to mapOf("type" to "string", "enum" to listOf(1, 2)),
        )
        val compatibility = SchemaCompatibility(baselineDefs, currentDefs)
        listOf(SchemaDirection.INPUT, SchemaDirection.STORED, SchemaDirection.OUTPUT).forEach { direction ->
            baselineDefs.keys.forEach { key ->
                compatibility.compare(key, schemaRef(key), schemaRef(key), direction = direction)
                    .assert().describedAs("$key in $direction").isEmpty()
            }
        }

        // Removing a constant from a legacy baseline still breaks commands and is unreadable on events.
        val narrowedCurrent = mapOf(
            "IntLevel" to mapOf("type" to "integer", "format" to "int32", "enum" to listOf(10, 20)),
        )
        val narrowed = SchemaCompatibility(baselineDefs, narrowedCurrent)
        narrowed.compare("IntLevel", schemaRef("IntLevel"), schemaRef("IntLevel"), direction = SchemaDirection.INPUT)
            .map { it.kind }.assert().containsExactly(ChangeKind.BREAKING)
        narrowed.compare("IntLevel", schemaRef("IntLevel"), schemaRef("IntLevel"), direction = SchemaDirection.STORED)
            .map { it.kind }.assert().containsExactly(ChangeKind.UNREADABLE)
    }

    @Test
    fun `schemaOverrides apply on WRITE_ONLY properties for both Owner#prop and @JsonValue value classes (#11272)`() {
        val classOverrides = mapOf(
            CreatorStringOfBean::class.java.name to """{"type":"string","minLength":1}""",
            "${WriteOnlyCmd::class.java.name}#plain" to """{"type":"string","pattern":"^[a-z]+$"}""",
        )
        val byClass = SchemaIntrospector(javaClass.classLoader, schemaOverrides = classOverrides)
            .complete(commandFragment(WriteOnlyCmd::class.java))
        val beanByClass = resolveProp(byClass, WriteOnlyCmd::class.java, "bean")
        beanByClass["type"].assert().isEqualTo("string")
        beanByClass["minLength"].assert().isEqualTo(1)
        rawProp(byClass, WriteOnlyCmd::class.java, "bean")["writeOnly"].assert().isEqualTo(true)
        beanByClass.containsKey("properties").assert().isFalse()

        val plainByProp = resolveProp(byClass, WriteOnlyCmd::class.java, "plain")
        plainByProp["type"].assert().isEqualTo("string")
        plainByProp["pattern"].assert().isEqualTo("^[a-z]+$")
        plainByProp["writeOnly"].assert().isEqualTo(true)
        plainByProp.containsKey("properties").assert().isFalse()

        val paramOverrides = mapOf(
            "${ParamWriteOnlyCmd::class.java.name}#paramPlain" to """{"type":"string","pattern":"^[0-9]+$"}""",
        )
        val byParam = SchemaIntrospector(javaClass.classLoader, schemaOverrides = paramOverrides)
            .complete(commandFragment(ParamWriteOnlyCmd::class.java))
        val paramPlainByProp = resolveProp(byParam, ParamWriteOnlyCmd::class.java, "paramPlain")
        paramPlainByProp["type"].assert().isEqualTo("string")
        paramPlainByProp["pattern"].assert().isEqualTo("^[0-9]+$")
        paramPlainByProp["writeOnly"].assert().isEqualTo(true)
        paramPlainByProp.containsKey("properties").assert().isFalse()

        // Property-level override on WRITE_ONLY @JsonValue value class wins too.
        val propOverrides = mapOf(
            "${WriteOnlyCmd::class.java.name}#bean" to """{"type":"string","maxLength":16}""",
        )
        val byProp = SchemaIntrospector(javaClass.classLoader, schemaOverrides = propOverrides)
            .complete(commandFragment(WriteOnlyCmd::class.java))
        val beanByProp = resolveProp(byProp, WriteOnlyCmd::class.java, "bean")
        beanByProp["type"].assert().isEqualTo("string")
        beanByProp["maxLength"].assert().isEqualTo(16)
        beanByProp["writeOnly"].assert().isEqualTo(true)

        // Inherited WRITE_ONLY property keeps Base#prop key on subclasses (#11272).
        val baseOverrides = mapOf(
            "${BaseWriteOnlyCmd::class.java.name}#secret" to """{"type":"string","minLength":4}""",
        )
        val byBase = SchemaIntrospector(javaClass.classLoader, schemaOverrides = baseOverrides)
            .complete(commandFragment(SubWriteOnlyCmd::class.java))
        val inheritedSecret = resolveProp(byBase, SubWriteOnlyCmd::class.java, "secret")
        inheritedSecret["type"].assert().isEqualTo("string")
        inheritedSecret["minLength"].assert().isEqualTo(4)
        inheritedSecret["writeOnly"].assert().isEqualTo(true)
        inheritedSecret.containsKey("properties").assert().isFalse()

        // Auto-derived scalar @JsonValue value class works on WRITE_ONLY without explicit schemaOverrides.
        val autoDerived = SchemaIntrospector(javaClass.classLoader)
            .complete(commandFragment(WriteOnlyCmd::class.java))
        val beanAuto = resolveProp(autoDerived, WriteOnlyCmd::class.java, "bean")
        beanAuto["type"].assert().isEqualTo("string")
        rawProp(autoDerived, WriteOnlyCmd::class.java, "bean")["writeOnly"].assert().isEqualTo(true)
        beanAuto.containsKey("properties").assert().isFalse()
    }
}
