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
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY
import com.fasterxml.jackson.annotation.JsonProperty.Access.READ_WRITE
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.probe.JacksonReads
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize

open class SuperMixedParam(
    @param:JsonProperty(access = WRITE_ONLY)
    @field:JsonProperty(access = READ_WRITE)
    open val pin: String,
)

class SubOwnCreatorOverMixedParam(val sku: String, pin: String) : SuperMixedParam(pin)

open class SuperWriteOnlyGetter {
    @get:JsonProperty(access = WRITE_ONLY)
    open var pin: String = ""
}

class SubPlainOverrideGetter(val sku: String) : SuperWriteOnlyGetter() {
    @get:JsonProperty
    override var pin: String = ""
}

interface WriteOnlyBooleanVault {
    @get:JsonProperty(access = WRITE_ONLY)
    val isFlagged: Boolean
}

class ReadWriteOverBooleanInterface(val sku: String) : WriteOnlyBooleanVault {
    @get:JsonProperty(access = READ_WRITE)
    override var isFlagged: Boolean = false
}

class ReadOnlyParamWriteOnlySetter(
    val sku: String,
    @param:JsonProperty(access = READ_ONLY)
    @set:JsonProperty(access = WRITE_ONLY)
    var pin: String = "",
)

class SecondaryCreatorPrimaryWriteOnly(
    val sku: String,
    @param:JsonProperty(access = WRITE_ONLY)
    val pin: String,
    val note: String = "",
) {
    @JsonCreator
    constructor(
        @JsonProperty("sku") sku: String,
        @JsonProperty("pin") pin: String,
    ) : this(sku, pin, "")
}

class ExplicitNameNonCreatorParam(
    val sku: String,
    @param:JsonProperty(value = "pin", access = WRITE_ONLY)
    val secretValue: String,
) {
    @JsonCreator
    constructor(
        @JsonProperty("sku") sku: String,
        @JsonProperty("pin") pin: String,
        @JsonProperty("extra") extra: String? = null,
    ) : this(sku, if (extra.isNullOrEmpty()) pin else "$pin:$extra")

    @get:JsonProperty("pin")
    val pin: String
        get() = secretValue

    /** Written, as its creator reads it, so that the class reads nothing its writers leave out. */
    @get:JsonProperty("extra")
    val extra: String?
        get() = null
}

open class SuperWriteOnlyFieldNeither {
    @field:JsonProperty(access = WRITE_ONLY)
    @set:JsonProperty(access = READ_ONLY)
    open var pin: String = ""
}

class SubOverWriteOnlyFieldNeither(val sku: String) : SuperWriteOnlyFieldNeither() {
    override var pin: String = ""
}

class BrokenBuilder {
    fun withSku(sku: String): BrokenBuilder = apply { sku.length }
}

@JsonDeserialize(builder = BrokenBuilder::class)
class BuiltWithBrokenBuilder(val sku: String)

class CustomBuiltDeserializer : ValueDeserializer<BuiltWithCustomDeserializer>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): BuiltWithCustomDeserializer =
        BuiltWithCustomDeserializer("custom")
}

@JsonDeserialize(builder = NoPinBuilder::class, using = CustomBuiltDeserializer::class)
class BuiltWithCustomDeserializer(val sku: String)

class NoPinBuilder {
    private var sku: String = ""

    fun withSku(sku: String): NoPinBuilder = apply { this.sku = sku }

    fun build(): BuiltWithoutPin = BuiltWithoutPin(sku, "", "fixed")
}

@JsonDeserialize(builder = NoPinBuilder::class)
class BuiltWithoutPin(
    val sku: String,
    @get:JsonProperty(access = WRITE_ONLY) val pin: String,
    val label: String,
)

class WithPinBuilder {
    private var sku: String = ""
    private var pin: String = ""

    fun withSku(sku: String): WithPinBuilder = apply { this.sku = sku }

    fun withPin(pin: String): WithPinBuilder = apply { this.pin = pin }

    fun build(): BuiltWithPin = BuiltWithPin(sku, pin)
}

@JsonDeserialize(builder = WithPinBuilder::class)
class BuiltWithPin(
    val sku: String,
    @get:JsonProperty(access = WRITE_ONLY) val pin: String,
)

@JsonIncludeProperties("sku")
class IncludedOnlyWriteOnlyGetter(val sku: String) {
    @get:JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

interface StarBoundFace {
    val label: String
}

class StarBoundBox<T : StarBoundFace>(val item: T)

class StarBoundState(val id: String, val box: StarBoundBox<*>)

class PlatformComparableState(val id: String, val cmp: Comparable<*>)

class PlatformSerializableState(val id: String, val ser: java.io.Serializable)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
enum class TypedEnumMode { FAST, SLOW }

class TypedEnumState(val id: String, val mode: TypedEnumMode)

/**
 * Verifies the remaining #7852 gaps (dropped `WRITE_ONLY` marks, builder-deserialized `WRITE_ONLY` getters,
 * `@JsonIncludeProperties`, and `CommandBodyJson` unread properties) and locks in the #7840 refusals on
 * star-projected interface bounds, platform interfaces, and `@JsonTypeInfo` enums.
 */
class WriteOnlyDroppedMarksAndBuilderTest {
    @Test
    fun `dropped WRITE_ONLY marks on supertypes, overrides, setters, and non-creator constructors stop generation`() {
        val cases = listOf(
            SubOwnCreatorOverMixedParam::class.java to "parameter 0 of the constructor of ${SuperMixedParam::class.java.name}",
            SubPlainOverrideGetter::class.java to "method ${SuperWriteOnlyGetter::class.java.name}.getPin",
            ReadWriteOverBooleanInterface::class.java to "method ${WriteOnlyBooleanVault::class.java.name}.isFlagged",
            ReadOnlyParamWriteOnlySetter::class.java to "method ${ReadOnlyParamWriteOnlySetter::class.java.name}.setPin",
            SecondaryCreatorPrimaryWriteOnly::class.java to
                "parameter 1 of the constructor of ${SecondaryCreatorPrimaryWriteOnly::class.java.name}",
            ExplicitNameNonCreatorParam::class.java to
                "parameter 1 of the constructor of ${ExplicitNameNonCreatorParam::class.java.name}",
            SubOverWriteOnlyFieldNeither::class.java to
                "field ${SuperWriteOnlyFieldNeither::class.java.name}.pin",
        )
        // As commands: a state that reads a value Wow's JSON does not write is refused before its marks (#9143).
        cases.forEach { (type, expectedWhere) ->
            assertThrownBy<IllegalStateException> {
                SchemaIntrospector(javaClass.classLoader).complete(SchemaIntrospectorFixtures.commandFragment(type))
            }.hasMessageContaining("Write-only marks Wow's JSON does not take:", expectedWhere)
        }
    }

    @Test
    fun `builder-deserialized class omits WRITE_ONLY getter when builder lacks it and marks it when builder reads it`() {
        val readWithout = WowJson.mapper.readValue("""{"sku":"s","pin":"p","label":"x"}""", BuiltWithoutPin::class.java)
        readWithout.pin.assert().isEqualTo("")
        readWithout.label.assert().isEqualTo("fixed")
        WowJson.mapper.valueToTree<JsonNode>(readWithout).has("pin").assert().isFalse()

        val completedWithout = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(BuiltWithoutPin::class.java))
        val propsWithout = defOf(completedWithout, BuiltWithoutPin::class.java)["properties"] as Map<*, *>
        propsWithout.keys.assert().containsExactlyInAnyOrder("sku", "label")
        (propsWithout["label"] as Map<*, *>)["readOnly"].assert().isEqualTo(true)

        val readWith = WowJson.mapper.readValue("""{"sku":"s","pin":"p"}""", BuiltWithPin::class.java)
        readWith.pin.assert().isEqualTo("p")
        WowJson.mapper.valueToTree<JsonNode>(readWith).has("pin").assert().isFalse()

        // As a state its builder's pin, which Wow's JSON writes none of, is refused (#9078); as a command it is carried.
        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(BuiltWithPin::class.java))
        }.hasMessageContaining("(${BuiltWithPin::class.java.name}): pin, a property of its builder")
        val withPinCommand = AggregateManifest(
            "plan",
            state = StateManifest(schemaRef(BuiltWithoutPin::class.java.name)),
            commands = listOf(CommandManifest("Pin", schema = schemaRef(BuiltWithPin::class.java.name))),
        )
        val completedWith = SchemaIntrospector(javaClass.classLoader)
            .complete(Manifest(contexts = listOf(ContextManifest("shop", aggregates = listOf(withPinCommand)))))
        val propsWith = defOf(completedWith, BuiltWithPin::class.java)["properties"] as Map<*, *>
        propsWith.keys.assert().containsExactlyInAnyOrder("sku", "pin")
        (propsWith["pin"] as Map<*, *>)["writeOnly"].assert().isEqualTo(true)

        // Fallback when builder deserializer cannot be constructed or is superseded by a custom `using` deserializer.
        JacksonReads.reads(JacksonReads.reading(BuiltWithBrokenBuilder::class.java), "sku").assert().isTrue()
        JacksonReads.reads(JacksonReads.reading(BuiltWithCustomDeserializer::class.java), "sku").assert().isTrue()
    }

    @Test
    fun `JsonIncludeProperties excludes unmarked and WRITE_ONLY properties from both schema and CommandBodyJson`() {
        val instance = IncludedOnlyWriteOnlyGetter("s").apply { pin = "secret" }
        CommandBodyJson.tree(instance).has("pin").assert().isFalse()
        // A command: a state's var Wow's JSON leaves out would be in no snapshot, which the build refuses (#9181).
        val completed = SchemaIntrospector(javaClass.classLoader)
            .complete(SchemaIntrospectorFixtures.commandFragment(IncludedOnlyWriteOnlyGetter::class.java))
        val props = defOf(completed, IncludedOnlyWriteOnlyGetter::class.java)["properties"] as Map<*, *>
        props.keys.assert().containsExactly("sku")
    }

    @Test
    fun `star-projected interface bounds, platform interfaces, and JsonTypeInfo enums are refused (#7840)`() {
        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(StarBoundState::class.java))
        }.hasMessageContaining("StarBoundFace", "abstract type no subtype of which is named")

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(PlatformComparableState::class.java))
        }.hasMessageContaining("java.lang.Comparable", "UnknownSerializer")

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(PlatformSerializableState::class.java))
        }.hasMessageContaining("java.io.Serializable", "UnknownSerializer")

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(TypedEnumState::class.java))
        }.hasMessageContaining("TypedEnumMode", "written as a scalar/enum, but schema describes an object")
    }
}
