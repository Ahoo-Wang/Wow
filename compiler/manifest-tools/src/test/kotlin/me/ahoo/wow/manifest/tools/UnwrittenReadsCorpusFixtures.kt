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

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import tools.jackson.core.TokenStreamLocation
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder

/**
 * The writers the corpus answers for: a command's body and an event. A state is written by Wow's JSON too, walked and
 * refused as an event is but for a managed back reference (#9143): [UnwrittenReadsStatesTest] holds it.
 */
internal val CORPUS_WRITERS: List<UnwrittenReads.Writer> =
    listOf(UnwrittenReads.Writer.COMMAND_BODY, UnwrittenReads.Writer.WOW_JSON)

// The comparison corpus of UnwrittenReadsCorpusTest: how a value is read (a constructor's parameter, a setter, a field, a
// builder's property, an any-setter) against where the class that reads it comes from (a class read `as` another, a
// subtype listed on the class, a subtype listed on the property, an unwrapped member), each reading a value no getter
// writes, so a walk that reaches it says so on both writers; and a write-only mark the declared type declares and a
// class below overrides, which only an event loses. The declared type's own cells are `UnwrittenReadsTest`'s.

// Read `as` another class: what the declared type declares, and what only the class read as reads.

/** A concrete class read `as` its subclass: it declares a setter and a field, and the subclass reads one more each. */
@JsonDeserialize(`as` = UcAsSub::class)
@JsonIgnoreProperties(value = ["code", "mark"], allowSetters = true)
open class UcAsBase {
    var note: String = ""
    private var secret: String = ""

    @JvmField
    var code: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun secretLength(): Int = secret.length
}

class UcAsSub : UcAsBase() {
    private var tag: String = ""

    @JvmField
    var mark: String = ""

    fun setTag(value: String) {
        tag = value
    }

    fun tagLength(): Int = tag.length
}

class UcHoldsAs(val sku: String, val held: UcAsBase)

// A subtype listed on the class, read by each kind.

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(
    JsonSubTypes.Type(UcListedByCreator::class),
    JsonSubTypes.Type(UcListedBySetter::class),
    JsonSubTypes.Type(UcListedByField::class),
    JsonSubTypes.Type(UcListedByBuilder::class),
    JsonSubTypes.Type(UcListedByAnySetter::class),
)
abstract class UcListed

class UcListedByCreator(val note: String, pin: String?) : UcListed() {
    val hasPin: Boolean = pin != null
}

class UcListedBySetter : UcListed() {
    var note: String = ""
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun secretLength(): Int = secret.length
}

@JsonIgnoreProperties(value = ["code"], allowSetters = true)
class UcListedByField : UcListed() {
    var note: String = ""

    @JvmField
    var code: String = ""
}

@JsonDeserialize(builder = UcListedByBuilder.Builder::class)
class UcListedByBuilder private constructor(val note: String, private val pin: String) : UcListed() {
    fun pinLength(): Int = pin.length

    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private var pin: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun withPin(value: String): Builder = apply { pin = value }

        fun build(): UcListedByBuilder = UcListedByBuilder(note, pin)
    }
}

class UcListedByAnySetter(val note: String) : UcListed() {
    @JsonAnySetter
    fun put(@Suppress("UNUSED_PARAMETER") key: String, @Suppress("UNUSED_PARAMETER") value: Any?) = Unit
}

class UcHoldsListed(val sku: String, val held: UcListed)

// A subtype listed on the property, its type listing only another. The property names its own type id too: without it
// Jackson writes the subtype's id and its reader resolves only the type's own listing (`UrHoldsListedNote`'s shape).

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(JsonSubTypes.Type(UcPropPlain::class))
abstract class UcPropBase

class UcPropPlain(val amount: Int) : UcPropBase()

class UcPropByCreator(val note: String, pin: String?) : UcPropBase() {
    val hasPin: Boolean = pin != null
}

class UcPropBySetter : UcPropBase() {
    var note: String = ""
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun secretLength(): Int = secret.length
}

@JsonIgnoreProperties(value = ["code"], allowSetters = true)
class UcPropByField : UcPropBase() {
    var note: String = ""

    @JvmField
    var code: String = ""
}

@JsonDeserialize(builder = UcPropByBuilder.Builder::class)
class UcPropByBuilder private constructor(val note: String, private val pin: String) : UcPropBase() {
    fun pinLength(): Int = pin.length

    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private var pin: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun withPin(value: String): Builder = apply { pin = value }

        fun build(): UcPropByBuilder = UcPropByBuilder(note, pin)
    }
}

class UcPropByAnySetter(val note: String) : UcPropBase() {
    @JsonAnySetter
    fun put(@Suppress("UNUSED_PARAMETER") key: String, @Suppress("UNUSED_PARAMETER") value: Any?) = Unit
}

class UcHoldsPropListed(
    val sku: String,
    @get:JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    @get:JsonSubTypes(
        JsonSubTypes.Type(UcPropByCreator::class),
        JsonSubTypes.Type(UcPropBySetter::class),
        JsonSubTypes.Type(UcPropByField::class),
        JsonSubTypes.Type(UcPropByBuilder::class),
        JsonSubTypes.Type(UcPropByAnySetter::class),
    )
    val held: UcPropBase,
)

// An unwrapped member, read by each kind but a constructor's parameter (`UrUnwrapped`): each held alone, so that a
// member Jackson refuses to unwrap refuses only its own holder.

class UcUnwrappedSetter {
    var note: String = ""
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun secretLength(): Int = secret.length
}

class UcHoldsUnwrappedSetter(val sku: String, @field:JsonUnwrapped val inner: UcUnwrappedSetter)

@JsonIgnoreProperties(value = ["code"], allowSetters = true)
class UcUnwrappedField {
    var note: String = ""

    @JvmField
    var code: String = ""
}

class UcHoldsUnwrappedField(val sku: String, @field:JsonUnwrapped val inner: UcUnwrappedField)

@JsonDeserialize(builder = UcUnwrappedBuilt.Builder::class)
class UcUnwrappedBuilt private constructor(val note: String, private val pin: String) {
    fun pinLength(): Int = pin.length

    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private var pin: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun withPin(value: String): Builder = apply { pin = value }

        fun build(): UcUnwrappedBuilt = UcUnwrappedBuilt(note, pin)
    }
}

class UcHoldsUnwrappedBuilt(val sku: String, @field:JsonUnwrapped val inner: UcUnwrappedBuilt)

class UcUnwrappedBag(val note: String) {
    @JsonAnySetter
    fun put(@Suppress("UNUSED_PARAMETER") key: String, @Suppress("UNUSED_PARAMETER") value: Any?) = Unit
}

class UcHoldsUnwrappedBag(val sku: String, @field:JsonUnwrapped val inner: UcUnwrappedBag)

/**
 * An unwrapped value read `as` a class below, whose override inherits the declared type's write-only setter: Jackson
 * reads `pin` into the class below, and Wow's JSON writes none of it: the walk refuses it on an event (#9143), and
 * `WriteOnlyMarks` holds no mark of it.
 */
@JsonDeserialize(`as` = UcUnwrappedMarkedSub::class)
open class UcUnwrappedMarked {
    @JsonIgnore
    var secret: String = ""

    @get:JsonProperty(access = WRITE_ONLY)
    @set:JsonProperty(access = WRITE_ONLY)
    open var pin: String
        get() = secret
        set(value) {
            secret = value
        }
}

class UcUnwrappedMarkedSub : UcUnwrappedMarked() {
    override var pin: String
        get() = secret
        set(value) {
            secret = value
        }
}

class UcHoldsUnwrappedMarked(val sku: String, @field:JsonUnwrapped val inner: UcUnwrappedMarked)

/** An unwrapped value whose class reads, unwrapped in its own place, a write-only value (`WoUnwrappedWriteOnly`). */
class UcHoldsUnwrappedWriteOnly(val code: String, @field:JsonUnwrapped val inner: WoUnwrappedWriteOnly)

// A write-only mark the declared type declares and a class below overrides: on a setter, which the override inherits (a
// subtype listed on the class, on the property); on a getter, whose override's class reads the value by its
// constructor or its builder; on a field, which the class below hides with its own, unmarked (a subtype listed on the
// class, a class read `as`).

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(JsonSubTypes.Type(UcMarkedLeaf::class))
abstract class UcMarked {
    @get:JsonProperty(access = WRITE_ONLY)
    @set:JsonProperty(access = WRITE_ONLY)
    open var pin: String = ""
}

class UcMarkedLeaf : UcMarked() {
    override var pin: String = ""
}

class UcHoldsMarked(val sku: String, val held: UcMarked)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(JsonSubTypes.Type(UcPropMarkedPlain::class))
abstract class UcPropMarked {
    @get:JsonProperty(access = WRITE_ONLY)
    @set:JsonProperty(access = WRITE_ONLY)
    open var pin: String = ""
}

class UcPropMarkedPlain(val amount: Int) : UcPropMarked()

class UcPropMarkedLeaf : UcPropMarked() {
    override var pin: String = ""
}

class UcHoldsPropMarked(
    val sku: String,
    @get:JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    @get:JsonSubTypes(JsonSubTypes.Type(UcPropMarkedLeaf::class))
    val held: UcPropMarked,
)

/** A write-only getter the declared type declares, which the class read `as` overrides by its constructor's value. */
@JsonDeserialize(`as` = UcMarkedCreated::class)
open class UcMarkedGetter {
    @get:JsonProperty(access = WRITE_ONLY)
    open val pin: String = ""
}

class UcMarkedCreated(override val pin: String) : UcMarkedGetter()

class UcHoldsMarkedGetter(val sku: String, val held: UcMarkedGetter)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(JsonSubTypes.Type(UcFieldMarkedLeaf::class))
abstract class UcFieldMarked {
    @field:JsonProperty(access = WRITE_ONLY)
    open var pin: String = ""
}

class UcFieldMarkedLeaf : UcFieldMarked() {
    override var pin: String = ""
}

class UcHoldsFieldMarked(val sku: String, val held: UcFieldMarked)

@JsonDeserialize(`as` = UcFieldMarkedAsSub::class)
open class UcFieldMarkedAs {
    @field:JsonProperty(access = WRITE_ONLY)
    open var pin: String = ""
}

class UcFieldMarkedAsSub : UcFieldMarkedAs() {
    override var pin: String = ""
}

class UcHoldsFieldMarkedAs(val sku: String, val held: UcFieldMarkedAs)

@JsonDeserialize(`as` = UcMarkedBuilt::class)
open class UcMarkedBuiltBase {
    @get:JsonProperty(access = WRITE_ONLY)
    open val pin: String = ""
}

@JsonDeserialize(builder = UcMarkedBuilt.Builder::class)
class UcMarkedBuilt private constructor(override val pin: String) : UcMarkedBuiltBase() {
    @JsonPOJOBuilder
    class Builder {
        private var pin: String = ""

        fun withPin(value: String): Builder = apply { pin = value }

        fun build(): UcMarkedBuilt = UcMarkedBuilt(pin)
    }
}

class UcHoldsMarkedBuilt(val sku: String, val held: UcMarkedBuiltBase)

// A subtype listed on the property that lists its own: its leaf is walked too, as this check walked before.

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(JsonSubTypes.Type(UcDeepLeaf::class))
abstract class UcDeepMid : UcPropBase()

class UcDeepLeaf(val note: String, pin: String?) : UcDeepMid() {
    val hasPin: Boolean = pin != null
}

class UcHoldsDeepListed(
    val sku: String,
    @get:JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    @get:JsonSubTypes(JsonSubTypes.Type(UcDeepMid::class))
    val held: UcPropBase,
)

/** A subtype listed on the property of an abstract type with no type id: Jackson writes it as itself. */
abstract class UcUntyped

class UcUntypedLeaf(val note: String, pin: String?) : UcUntyped() {
    val hasPin: Boolean = pin != null
}

class UcHoldsUntypedListed(
    val sku: String,
    @get:JsonSubTypes(JsonSubTypes.Type(UcUntypedLeaf::class)) val held: UcUntyped,
)

/** A platform class whose reader reads a value its writer writes none of (`Random`'s `seed`), which no check holds. */
class UcHoldsRandom(val sku: String, val random: java.util.Random)

/** A platform class written in its owner's place: held at its holder's path, not itself (`Random` reads a `seed`). */
class UcUnwrapsRandom(val note: String) {
    @field:JsonUnwrapped
    var random: java.util.Random = java.util.Random(1)
}

// A creator property with no member: Jackson's own `TokenStreamLocation`'s `sourceRef`, and each of
// `UcJavaInstantiated`'s, a Java class (the Kotlin module refuses a Kotlin class's own value instantiator).

/** A payload holding Jackson's own `TokenStreamLocation`, whose instantiator reads a `sourceRef` no member holds. */
class UcHoldsLocation(val sku: String, val location: TokenStreamLocation)
