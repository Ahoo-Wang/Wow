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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import java.util.Optional
import java.util.UUID

// The payloads of [WrappedValuesTest] (#11158, #10531): each class held at four places, one payload each: directly
// (`…Direct`), in a value class (`…Boxed`), behind a class's `@JsonValue` (`…Valued`), and as an any-getter's entry
// (`…Entries`), whose any-setter reads it back.

/** Entries an any-getter writes beside the payload's own names and an any-setter reads back. */
abstract class WvEntries<T> {
    private val map = linkedMapOf<String, T>()

    @JsonAnyGetter
    fun entries(): Map<String, T> = map

    @JsonAnySetter
    fun put(name: String, value: T) {
        map[name] = value
    }
}

/** A class Wow's JSON writes and reads back whole. */
class WvPart(val code: String, val note: String? = null)

class WvPartDirect(val held: WvPart)

@JvmInline
value class WvPartBox(val held: WvPart)

class WvPartBoxed(val box: WvPartBox)

class WvPartValue
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val held: WvPart)

class WvPartValued(val valued: WvPartValue)

class WvPartEntries(val id: String) : WvEntries<WvPart>()

/** One a sourcing function assigns, and Wow's JSON writes and never reads. */
class WvReadOnly(val code: String = "c") {
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    var seen: Int = 0
}

class WvReadOnlyDirect(val held: WvReadOnly)

@JvmInline
value class WvReadOnlyBox(val held: WvReadOnly)

class WvReadOnlyBoxed(val box: WvReadOnlyBox)

class WvReadOnlyValue
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val held: WvReadOnly)

class WvReadOnlyValued(val valued: WvReadOnlyValue)

class WvReadOnlyEntries(val id: String) : WvEntries<WvReadOnly>()

/** One Wow's JSON does not write at all. */
class WvIgnored(val code: String = "c") {
    @JsonIgnore
    var attempts: Int = 0
}

class WvIgnoredDirect(val held: WvIgnored)

@JvmInline
value class WvIgnoredBox(val held: WvIgnored)

class WvIgnoredBoxed(val box: WvIgnoredBox)

class WvIgnoredValue
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val held: WvIgnored)

class WvIgnoredValued(val valued: WvIgnoredValue)

class WvIgnoredEntries(val id: String) : WvEntries<WvIgnored>()

/** Entries an any-getter writes and nothing reads. */
class WvUnpaired(val code: String = "c") {
    @get:JsonAnyGetter
    var extras: Map<String, String> = emptyMap()
}

class WvUnpairedDirect(val held: WvUnpaired)

@JvmInline
value class WvUnpairedBox(val held: WvUnpaired)

class WvUnpairedBoxed(val box: WvUnpairedBox)

class WvUnpairedValue
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val held: WvUnpaired)

class WvUnpairedValued(val valued: WvUnpairedValue)

class WvUnpairedEntries(val id: String) : WvEntries<WvUnpaired>()

/** A collection a sourcing function fills, which no getter shows. */
class WvFilled(val code: String = "c") {
    private val refunded: MutableSet<String> = mutableSetOf()

    fun refund(line: String) {
        refunded += line
    }

    fun hasRefunded(line: String): Boolean = line in refunded
}

class WvFilledDirect(val held: WvFilled)

@JvmInline
value class WvFilledBox(val held: WvFilled)

class WvFilledBoxed(val box: WvFilledBox)

class WvFilledValue
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val held: WvFilled)

class WvFilledValued(val valued: WvFilledValue)

class WvFilledEntries(val id: String) : WvEntries<WvFilled>()

/** An enumeration written as an object ([S4ObjectEnum]). */
class WvEnumDirect(val held: S4ObjectEnum)

@JvmInline
value class WvEnumBox(val held: S4ObjectEnum)

class WvEnumBoxed(val box: WvEnumBox)

class WvEnumValue
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val held: S4ObjectEnum)

class WvEnumValued(val valued: WvEnumValue)

class WvEnumEntries(val id: String) : WvEntries<S4ObjectEnum>()

/** An unwrapped member that may be null ([NuGetter]). */
class WvNullDirect(val held: NuGetter)

@JvmInline
value class WvNullBox(val held: NuGetter)

class WvNullBoxed(val box: WvNullBox)

class WvNullValue
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val held: NuGetter)

class WvNullValued(val valued: WvNullValue)

class WvNullEntries(val id: String) : WvEntries<NuGetter>()

/** A class written as an object and made of a text ([S4DelegatingOnly]). */
class WvTextMadeDirect(val held: S4DelegatingOnly)

@JvmInline
value class WvTextMadeBox(val held: S4DelegatingOnly)

class WvTextMadeBoxed(val box: WvTextMadeBox)

class WvTextMadeValue
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val held: S4DelegatingOnly)

class WvTextMadeValued(val valued: WvTextMadeValue)

class WvTextMadeEntries(val id: String) : WvEntries<S4DelegatingOnly>()

/** An inner class ([InLines.Line]). */
class WvInnerDirect(val held: InLines.Line)

@JvmInline
value class WvInnerBox(val held: InLines.Line)

class WvInnerBoxed(val box: WvInnerBox)

class WvInnerValue
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val held: InLines.Line)

class WvInnerValued(val valued: WvInnerValue)

class WvInnerEntries(val id: String) : WvEntries<InLines.Line>()

/** A map whose keys nothing reads ([UnreadableJsonKey]). */
class WvKeyed(val counts: Map<UnreadableJsonKey, Int>)

class WvKeyedDirect(val held: WvKeyed)

@JvmInline
value class WvKeyedBox(val held: WvKeyed)

class WvKeyedBoxed(val box: WvKeyedBox)

class WvKeyedValue
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val held: WvKeyed)

class WvKeyedValued(val valued: WvKeyedValue)

class WvKeyedEntries(val id: String) : WvEntries<WvKeyed>()

/** A wrapper in a wrapper, in a list. */
@JvmInline
value class WvReadOnlyTwice(val inner: WvReadOnlyBox)

class WvReadOnlyDeep(val all: List<WvReadOnlyTwice>)

/** A class written by its `@JsonValue` and read by a deserializer of its own. */
@JsonDeserialize(using = WvOwnReader::class)
class WvOwnRead(@get:JsonValue val held: WvReadOnly)

class WvOwnReader : ValueDeserializer<WvOwnRead>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WvOwnRead =
        WvOwnRead(WvReadOnly(ctxt.readTree(p).get("code").asString()))
}

class WvOwnReadHeld(val own: WvOwnRead)

/** Values that hold themselves through a value class, which a walk has to end on. */
class WvNode(val code: String, val next: WvNodeBox? = null)

@JvmInline
value class WvNodeBox(val node: WvNode)

@JvmInline
value class WvTree(val all: List<WvTree>)

class WvRecursive(val node: WvNodeBox, val tree: WvTree)

// Holder-level @JsonIgnoreProperties / @JsonIncludeProperties on boxed value classes and @JsonValue wrappers (#11158).
class WvHolderLine(val sku: String) {
    var attempts: Int = 0
}

@JvmInline
value class WvHolderLineBox(val line: WvHolderLine)

class WvHolderLineValue
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val line: WvHolderLine)

class WvHolderIgnoreList(
    val ok: List<WvHolderLineBox>,
    @field:JsonIgnoreProperties("attempts") val lines: List<WvHolderLineBox>,
)

class WvHolderIgnoreOptional(@field:JsonIgnoreProperties("attempts") val line: Optional<WvHolderLineBox>)

class WvHolderIgnoreMap(@field:JsonIgnoreProperties("attempts") val lines: Map<String, WvHolderLineBox>)

class WvHolderIgnoreNullable(@field:JsonIgnoreProperties("attempts") val line: WvHolderLineBox?)

class WvHolderIncludeList(@field:JsonIncludeProperties("sku") val lines: List<WvHolderLineBox>)

class WvHolderIgnoreValued(@field:JsonIgnoreProperties("attempts") val line: WvHolderLineValue)

// @JvmInline value classes written by their own @JsonValue function (#11158, #10531).
@JvmInline
value class WvReadOnlyFunBox(val held: WvReadOnly) {
    @JsonValue
    fun json(): WvReadOnly = held

    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun of(held: WvReadOnly): WvReadOnlyFunBox = WvReadOnlyFunBox(held)
    }
}

class WvReadOnlyFunBoxed(val box: WvReadOnlyFunBox)

@JvmInline
value class WvUnpairedFunBox(val held: WvUnpaired) {
    @JsonValue
    fun json(): WvUnpaired = held

    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun of(held: WvUnpaired): WvUnpairedFunBox = WvUnpairedFunBox(held)
    }
}

class WvUnpairedFunBoxed(val box: WvUnpairedFunBox)

@JvmInline
value class WvNullFunBox(val held: NuGetter) {
    @JsonValue
    fun json(): NuGetter = held

    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun of(held: NuGetter): WvNullFunBox = WvNullFunBox(held)
    }
}

class WvNullFunBoxed(val box: WvNullFunBox)

// @JsonAnyGetter paired with a JsonNode @JsonAnySetter (owner parses entries itself) or custom deserializer (#10531).
class WvJsonNodeAnySetter(val id: String) {
    private val map = linkedMapOf<String, NuGetter>()

    @JsonAnyGetter
    fun entries(): Map<String, NuGetter> = map

    @JsonAnySetter
    fun put(name: String, value: JsonNode) {
        val sku = value.get("sku")?.asString() ?: ""
        val street = value.get("street")?.asString()
        val zip = value.get("zip")?.asString()
        map[name] = NuGetter(sku, if (street != null && zip != null) NuHome(street, zip) else null)
    }
}

@JsonDeserialize(using = WvCustomAnyGetterReader::class)
class WvCustomAnyGetterOwner(val id: String) {
    private val map = linkedMapOf<String, WvUnpaired>()

    @JsonAnyGetter
    fun entries(): Map<String, WvUnpaired> = map
}

class WvCustomAnyGetterReader : ValueDeserializer<WvCustomAnyGetterOwner>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WvCustomAnyGetterOwner =
        WvCustomAnyGetterOwner(ctxt.readTree(p).get("id").asString())
}

// @JsonValue classes writing a JSON object (bean or map) while their creator only takes a scalar (#10531).
class WvMismatchedKind
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(val name: String) {
    @get:JsonValue
    val held: S4ObjectEnum = S4ObjectEnum.entries.first()
}

class WvMismatchedKindHeld(val kind: WvMismatchedKind)

class WvMismatchedMap
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(val name: String) {
    @get:JsonValue
    val held: Map<String, String> = mapOf("name" to name)
}

class WvMismatchedMapHeld(val kind: WvMismatchedMap)

class WvMismatchedUuid
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(val id: UUID) {
    @get:JsonValue
    val held: WvPart = WvPart(id.toString())
}

class WvMismatchedUuidHeld(val kind: WvMismatchedUuid)

class WvMismatchedUuidMap
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(val id: UUID) {
    @get:JsonValue
    val held: Map<String, String> = mapOf("id" to id.toString())
}

class WvMismatchedUuidMapHeld(val kind: WvMismatchedUuidMap)

enum class WvKindTag { ALPHA, BETA }

class WvMismatchedEnum
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(val tag: WvKindTag) {
    @get:JsonValue
    val held: WvPart = WvPart(tag.name)
}

class WvMismatchedEnumHeld(val kind: WvMismatchedEnum)

// Valid @JsonValue classes and contexts that must stay accepted and round-trip through Jackson (#10531).
/** Explicit @JsonProperty creator (properties mode) reads the JSON object written by @JsonValue. */
class WvPropCreatorValue private constructor(val name: String) {
    @get:JsonValue
    val view: Map<String, String> get() = mapOf("name" to name)

    companion object {
        @JvmStatic
        @JsonCreator
        fun of(@JsonProperty("name") name: String): WvPropCreatorValue = WvPropCreatorValue(name)
    }
}

class WvPropCreatorHeld(val value: WvPropCreatorValue)

/** No-arg constructor + setter alongside a delegating String creator reads JSON objects via default constructor. */
class WvDefaultAndScalarValue {
    var name: String = ""

    @JsonValue
    fun view(): Map<String, String> = mapOf("name" to name)

    companion object {
        @JvmStatic
        @JsonCreator
        fun of(text: String): WvDefaultAndScalarValue = WvDefaultAndScalarValue().apply { name = text }
    }
}

class WvDefaultAndScalarHeld(val value: WvDefaultAndScalarValue)

/** Delegating Map creator reads the JSON object written by @JsonValue. */
class WvMapDelegateValue
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(private val fields: Map<String, String>) {
    val name: String get() = fields["name"].orEmpty()

    @JsonValue
    fun view(): Map<String, String> = fields
}

class WvMapDelegateHeld(val value: WvMapDelegateValue)

/** Delegating JsonNode creator reads the JSON object written by @JsonValue. */
class WvJsonNodeDelegateValue private constructor(val name: String) {
    @JsonValue
    fun view(): WvPart = WvPart(name)

    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun of(tree: JsonNode): WvJsonNodeDelegateValue = WvJsonNodeDelegateValue(tree.get("code").asString())
    }
}

class WvJsonNodeDelegateHeld(val value: WvJsonNodeDelegateValue)

/** Computed getter (not read back) returning a @JsonValue view class is never read back. */
class WvComputedMismatchedHeld(val id: String) {
    val summary: WvMismatchedKind get() = WvMismatchedKind(id)
}

/** Custom-deserialized owner holds a @JsonValue class whose creator takes a scalar. */
@JsonDeserialize(using = WvCustomMismatchedOwnerReader::class)
class WvCustomMismatchedOwner(val id: String, val kind: WvMismatchedKind)

class WvCustomMismatchedOwnerReader : ValueDeserializer<WvCustomMismatchedOwner>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WvCustomMismatchedOwner {
        val tree = ctxt.readTree(p)
        return WvCustomMismatchedOwner(tree.get("id").asString(), WvMismatchedKind(tree.get("id").asString()))
    }
}

/** Property-level custom deserializer reads a nested bean holding a mismatched @JsonValue wrapper whole. */
class WvCustomPropMismatchedHeld(
    val id: String,
    @field:JsonDeserialize(using = WvMismatchedKindHeldReader::class)
    val nested: WvMismatchedKindHeld,
)

class WvMismatchedKindHeldReader : ValueDeserializer<WvMismatchedKindHeld>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WvMismatchedKindHeld {
        ctxt.readTree(p)
        return WvMismatchedKindHeld(WvMismatchedKind("custom"))
    }
}

// List-valued @JsonAnyGetter / @JsonValue paired with a JsonNode or List<JsonNode> reader (#10531).
class WvListJsonNodeAnySetter(val id: String) {
    private val map = linkedMapOf<String, List<NuGetter>>()

    @JsonAnyGetter
    fun entries(): Map<String, List<NuGetter>> = map

    @JsonAnySetter
    fun put(name: String, value: JsonNode) {
        map[name] = value.values().map { item ->
            val sku = item.get("sku")?.asString() ?: ""
            val street = item.get("street")?.asString()
            val zip = item.get("zip")?.asString()
            NuGetter(sku, if (street != null && zip != null) NuHome(street, zip) else null)
        }
    }
}

class WvListOfJsonNodeAnySetter(val id: String) {
    private val map = linkedMapOf<String, List<NuGetter>>()

    @JsonAnyGetter
    fun entries(): Map<String, List<NuGetter>> = map

    @JsonAnySetter
    fun put(name: String, value: List<JsonNode>) {
        map[name] = value.map { item -> NuGetter(item.get("sku")?.asString() ?: "", null) }
    }
}

class WvListJsonNodeValue private constructor(private val items: List<NuGetter>) {
    @JsonValue
    fun json(): List<NuGetter> = items

    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun of(tree: JsonNode): WvListJsonNodeValue = WvListJsonNodeValue(
            tree.values().map { item -> NuGetter(item.get("sku")?.asString() ?: "", null) },
        )
    }
}

class WvListJsonNodeValued(val items: WvListJsonNodeValue)

// Holder allowGetters = true on a @JsonValue wrapper does not suppress reading the inner delegate's property (#11158).
class WvHolderAllowGettersValued(
    @field:JsonIgnoreProperties("attempts", allowGetters = true) val line: WvHolderLineValue,
)

// WRITE_ONLY member held directly, in a boxed value class, behind @JsonValue, and as an @JsonAnyGetter entry (#11158).
class WvWriteOnly(val sku: String = "s") {
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    var secret: String? = null
}

class WvWriteOnlyDirect(val held: WvWriteOnly)

@JvmInline
value class WvWriteOnlyBox(val held: WvWriteOnly)

class WvWriteOnlyBoxed(val lines: List<WvWriteOnlyBox>)

class WvWriteOnlyValue
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val held: WvWriteOnly)

class WvWriteOnlyValued(val valued: WvWriteOnlyValue)

class WvWriteOnlyEntries(val id: String) : WvEntries<WvWriteOnly>()
