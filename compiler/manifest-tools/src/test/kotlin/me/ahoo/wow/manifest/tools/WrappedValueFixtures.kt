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
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize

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
