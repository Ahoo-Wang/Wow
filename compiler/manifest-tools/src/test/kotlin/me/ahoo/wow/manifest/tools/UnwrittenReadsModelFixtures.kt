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
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import tools.jackson.databind.annotation.JsonSerialize

// The fixtures of UnwrittenReadsModelTest: each a place the walk keeps main's answer on purpose, or one where the
// answer changed. `Knock` reads a constructor parameter (`pin`) no getter writes, so a walk that reaches it says so.

/** A value behind a write-only property, which a command's body writes and Wow's JSON does not. */
class UrBehindWriteOnly(
    val sku: String,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val knock: UnwrittenReadsTest.Knock,
)

/** An unwrapped value whose class reads a value it does not write. */
class UrUnwrapped(val sku: String, @field:JsonUnwrapped val knock: UnwrittenReadsTest.Knock)

/** An object written as an array, holding a value whose class reads a value it does not write. */
@JsonFormat(shape = JsonFormat.Shape.ARRAY)
class UrArrayShaped(val sku: String, val knock: UnwrittenReadsTest.Knock)

/** A value no row classes the serializer of (an `Iterable`), whose argument's class reads a value it does not write. */
class UrIterable(val knocks: Iterable<UnwrittenReadsTest.Knock>)

/** A platform class's object (`kotlin.Pair`), holding such a value. */
class UrPair(val pair: Pair<String, UnwrittenReadsTest.Knock>)

/** Read through a delegating creator, beside a setter it would read property by property. */
class UrDelegating
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(val note: String) {
    private var pin: String = ""

    fun setPin(value: String) {
        pin = value
    }
}

/** A bean as a map's key, which is written as text and read by a key deserializer. */
class UrKeyed(val byKnock: Map<UnwrittenReadsTest.Knock, String>)

/** An abstract type read `as` a class that reads a write-only value the type does not declare. */
@JsonDeserialize(`as` = UrReadAsSecretImpl::class)
abstract class UrReadAsSecret

class UrReadAsSecretImpl(@param:JsonProperty(access = WRITE_ONLY) val secret: String) : UrReadAsSecret()

class UrHoldsReadAsSecret(val held: UrReadAsSecret)

/** A subtype a supertype's `@JsonSubTypes` lists, held as an abstract type between them that lists none itself. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(JsonSubTypes.Type(UrVisa::class), JsonSubTypes.Type(UrCash::class))
abstract class UrTender

abstract class UrCardTender : UrTender()

class UrVisa(@param:JsonProperty(access = WRITE_ONLY) val cvv: String) : UrCardTender()

class UrCash(val amount: Int) : UrTender()

class UrPaid(val card: UrCardTender)

/** A concrete class read `as` its subclass, which reads a write-only value the class does not declare. */
@JsonDeserialize(`as` = UrNarrowedSub::class)
open class UrNarrowed(val note: String)

class UrNarrowedSub(note: String, @param:JsonProperty(access = WRITE_ONLY) val extra: String) : UrNarrowed(note)

class UrHoldsNarrowed(val held: UrNarrowed)

/** A class built by a builder whose `@JsonAnySetter` reads entries the class never writes. */
@JsonDeserialize(builder = UrBag.Builder::class)
class UrBag(val note: String) {
    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private val rest = HashMap<String, Any?>()

        fun withNote(value: String): Builder = apply { note = value }

        @JsonAnySetter
        fun put(key: String, value: Any?) {
            rest[key] = value
        }

        fun build(): UrBag = UrBag(note + rest.size)
    }
}

/** An abstract application class with no subtype named, over a type argument whose class reads an unwritten value. */
abstract class UrTag<T>

class UrHoldsTag(val tag: UrTag<UnwrittenReadsTest.Knock>)

/** A generic value and an `Iterable` of it: the walk below the `Iterable` keeps the value's own argument. */
class UrValueBox<T>(val value: T)

class UrIterableBoxes(val knocks: Iterable<UrValueBox<UnwrittenReadsTest.Knock>>)

/** A type whose arguments grow only through a private field Jackson never reads: not growing. */
class UrPrivatelyGrowing<T>(val value: String) {
    private val cache: MutableMap<String, UrPrivatelyGrowing<List<T>>> = mutableMapOf()

    fun cached(): Int = cache.size
}

class UrHoldsPrivatelyGrowing(val box: UrPrivatelyGrowing<UnwrittenReadsTest.Knock>)

/** A type whose arguments grow only through a getter marked `@JsonIgnore`: not growing, so its reads are checked. */
class UrIgnoredDeeper<T>(val value: T, @param:JsonProperty(access = WRITE_ONLY) val secret: String) {
    @get:JsonIgnore
    val deeper: UrIgnoredDeeper<List<T>>? get() = null
}

class UrHoldsIgnoredDeeper(val box: UrIgnoredDeeper<String>)

/** A non-final class whose serializer, built apart from its holder's, holds a final growing type. */
open class UrOpenMid(val deep: WmDeep<String>?)

class UrHoldsOpenMid(val mid: UrOpenMid)

/** A value written as another object (`@JsonValue`), whose class reads an unwritten value. */
class UrValued(@get:JsonValue val inner: UrValuedInner)

class UrValuedInner(val knock: UnwrittenReadsTest.Knock)

class UrHoldsValued(val valued: UrValued)

/** A value written as another object by its getter's converter (`UcKnockNote`: a `Knock` as a map of its note). */
class UrHoldsConverted(
    val sku: String,
    @get:JsonSerialize(converter = UcKnockNote::class) val knock: UnwrittenReadsTest.Knock,
)

/** A write-only value of a growing type, whose reader Jackson cannot build. */
class UrHoldsDeepWriteOnly(val sku: String, @param:JsonProperty(access = WRITE_ONLY) val deep: WmDeep<String>?)

/** A list read with the class each element is read as named on the property (`contentAs`). */
class UrContentAs(val sku: String, @field:JsonDeserialize(contentAs = UrPlainImpl::class) val items: List<UrPlain>)

/** A list read `as` a concrete list, whose elements' class is read `as` a class inheriting a write-only field. */
class UrListAs(val sku: String, @field:JsonDeserialize(`as` = ArrayList::class) val items: List<UrField>)

/** A class read through a delegating creator beside its properties creator, which reads a write-only value. */
class UrDelegatingBeside
@JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
constructor(
    @param:JsonProperty("note") val note: String,
    @param:JsonProperty("pin", access = WRITE_ONLY) val pin: String,
) {
    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun of(note: String): UrDelegatingBeside = UrDelegatingBeside(note, "")
    }
}

/** A class literal over a class that reads an unwritten value: written and read as the class's name. */
class UrClassOf(val type: Class<UnwrittenReadsTest.Knock>)

/** A concrete class listing a subtype with no type id: Jackson writes and reads only the class itself. */
@JsonSubTypes(JsonSubTypes.Type(UrListedLeaf::class))
open class UrListedParent(val note: String)

class UrListedLeaf(note: String, val knock: UnwrittenReadsTest.Knock) : UrListedParent(note)

class UrHoldsListedParent(val held: UrListedParent)

/** An abstract class whose subtypes are named, with a write-only value of its own. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(JsonSubTypes.Type(UrNamedLeaf::class))
abstract class UrNamedParent(@param:JsonProperty(access = WRITE_ONLY) val pin: String)

class UrNamedLeaf(pin: String) : UrNamedParent(pin)

class UrHoldsNamedParent(val held: UrNamedParent)

/** A sealed type with a sealed type between it and its leaf. */
sealed class UrOuter {
    sealed class Mid : UrOuter() {
        class Leaf(val knock: UnwrittenReadsTest.Knock) : Mid()
    }
}

class UrHoldsOuter(val held: UrOuter)

/** A sealed type with one leaf and no type id. */
sealed class UrSingle {
    class Only(val knock: UnwrittenReadsTest.Knock) : UrSingle()
}

class UrHoldsSingle(val held: UrSingle)

/** A concrete class with a named subtype, both holding a value whose class reads an unwritten value. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(JsonSubTypes.Type(UrFirstSub::class))
open class UrFirstBase(val knock: UnwrittenReadsTest.Knock)

class UrFirstSub(knock: UnwrittenReadsTest.Knock) : UrFirstBase(knock)

class UrHoldsFirstBase(val held: UrFirstBase)

/** A builder whose method for a value is inherited from its parent builder. */
@JsonDeserialize(builder = UrInheritedBuilt.Builder::class)
class UrInheritedBuilt(val note: String, private val pin: String) {
    fun pinLength(): Int = pin.length

    open class BaseBuilder {
        protected var pin: String = ""

        fun withPin(value: String): BaseBuilder = apply { pin = value }
    }

    @JsonPOJOBuilder
    class Builder : BaseBuilder() {
        private var note: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun build(): UrInheritedBuilt = UrInheritedBuilt(note, pin)
    }
}

/** An abstract class written `as` a concrete class and read as none, with a write-only value of its own. */
@JsonSerialize(`as` = UrWrittenAsImpl::class)
abstract class UrWrittenAs(@param:JsonProperty(access = WRITE_ONLY) val pin: String)

class UrWrittenAsImpl(pin: String) : UrWrittenAs(pin)

class UrHoldsWrittenAs(val held: UrWrittenAs)

// The declared type's own reading, which `OWN_DECLARATIONS` asks of Jackson: not the class the type is read `as`.

/** A concrete class read `as` a subclass a builder builds, whose builder reads a value the declared type does not. */
@JsonDeserialize(`as` = UrBuiltSub::class)
open class UrBuiltBase(val note: String)

@JsonDeserialize(builder = UrBuiltSub.Builder::class)
class UrBuiltSub(note: String, val extra: String) : UrBuiltBase(note) {
    @JsonPOJOBuilder
    class Builder {
        private var note = ""
        private var extra = ""

        fun withNote(note: String): Builder = apply { this.note = note }

        fun withExtra(extra: String): Builder = apply { this.extra = extra }

        fun build(): UrBuiltSub = UrBuiltSub(note, extra)
    }
}

class UrHoldsBuiltAs(val sku: String, val held: UrBuiltBase)

/** A concrete class read `as` a subclass with an `@JsonAnySetter` of its own. */
@JsonDeserialize(`as` = UrBagSub::class)
open class UrBagBase(val note: String)

class UrBagSub(note: String) : UrBagBase(note) {
    @JsonAnySetter
    fun put(@Suppress("UNUSED_PARAMETER") key: String, @Suppress("UNUSED_PARAMETER") value: Any?) = Unit
}

class UrHoldsBagAs(val sku: String, val held: UrBagBase)

/** A concrete class read `as` a subclass that overrides the write-only property the declared type declares. */
@JsonDeserialize(`as` = UrPinSub::class)
open class UrPinBase {
    @get:JsonProperty(access = WRITE_ONLY)
    @set:JsonProperty(access = WRITE_ONLY)
    open var pin: String = ""
}

class UrPinSub : UrPinBase() {
    override var pin: String = ""
}

class UrHoldsPinAs(val sku: String, val held: UrPinBase)

/** An abstract class read `as` a class that a payload also holds itself, after it. */
@JsonDeserialize(`as` = UrSecretImpl::class)
abstract class UrSecretHeld

class UrSecretImpl(@param:JsonProperty(access = WRITE_ONLY) val secret: String) : UrSecretHeld()

class UrTwiceHeld(val a: UrSecretHeld, val b: UrSecretImpl)

/** The same, the class read as holding a value whose class reads one no getter writes. */
@JsonDeserialize(`as` = UrKnockImpl::class)
abstract class UrKnockHeld

class UrKnockImpl(val knock: UnwrittenReadsTest.Knock) : UrKnockHeld()

class UrTwiceHeldKnock(val a: UrKnockHeld, val b: UrKnockImpl)

/**
 * An interface written as itself and read `as` a class, whose getter writes a value the class's creator reads: the walk
 * below it follows the declared type's getter, as `main`'s walk of what the type writes did.
 */
@JsonDeserialize(`as` = UrKnockCard::class)
interface UrKnockFace {
    val knock: UnwrittenReadsTest.Knock
}

data class UrKnockCard(override val knock: UnwrittenReadsTest.Knock, val number: String) : UrKnockFace

class UrStaticKnock(@get:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val held: UrKnockFace)

/** Reads a parameter `pin` no getter writes, under the name of an attribute a writer appends. */
@JsonAppend(attrs = [JsonAppend.Attr(value = "pin")])
class UrAppendedPin(val sku: String, @Suppress("UNUSED_PARAMETER") pin: String?)

/** A listing that names its own supertype back: the base lists the leaf, and the leaf lists the base. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(JsonSubTypes.Type(UrLoopLeaf::class))
abstract class UrLoopBase

@JsonSubTypes(JsonSubTypes.Type(UrLoopBase::class))
class UrLoopLeaf(val sku: String, val knock: UnwrittenReadsTest.Knock) : UrLoopBase()

class UrHoldsLoop(val sku: String, val held: UrLoopBase)

/** An unwrapped value holding a value only written and a value unwrapped in its turn. */
class UrUnwrappedNested(val sku: String, @field:JsonUnwrapped val inner: UrInnerHolder)

class UrInnerHolder(val note: String, @field:JsonUnwrapped val deeper: UrDeeper) {
    val computed: String get() = "c"
}

class UrDeeper(val city: String)

/** A value whose class writes `knock`, held where its property's own `@JsonIgnoreProperties` leaves `knock` out. */
class UrIgnoredInner(val note: String, val knock: UnwrittenReadsTest.Knock? = null)

class UrHoldsIgnoredAt(val sku: String, @field:JsonIgnoreProperties("knock") val inner: UrIgnoredInner)

/** The same, of a class with a type argument: its own object is found in the model of its type, the argument bound. */
class UrIgnoredBox<T>(val note: T, val knock: UnwrittenReadsTest.Knock? = null)

class UrHoldsIgnoredBoxAt(val sku: String, @field:JsonIgnoreProperties("knock") val inner: UrIgnoredBox<String>)

/** The same, the value written `as` a superclass that writes no `knock` (the property's `@JsonSerialize(as = …)`). */
open class UrPlainCard(val number: String)

class UrKnockingCard(number: String, val knock: UnwrittenReadsTest.Knock? = null) : UrPlainCard(number)

class UrHoldsWrittenAsSuper(val sku: String, @get:JsonSerialize(`as` = UrPlainCard::class) val card: UrKnockingCard)

/** A property that lists a subtype its type does not list, whose class reads a value no getter writes. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(JsonSubTypes.Type(UrCoin::class))
abstract class UrPurse

class UrCoin(val amount: Int) : UrPurse()

class UrNote(val knock: UnwrittenReadsTest.Knock) : UrPurse()

class UrHoldsListedNote(val sku: String, @get:JsonSubTypes(JsonSubTypes.Type(UrNote::class)) val purse: UrPurse)

/** A property that lists a class that is no subtype of its type (`Knock`) before one that is. */
class UrHoldsStrayListed(
    val sku: String,
    @get:JsonSubTypes(JsonSubTypes.Type(UnwrittenReadsTest.Knock::class), JsonSubTypes.Type(UrNote::class))
    val purse: UrPurse,
)

/** The same listing on a list's property, which Jackson applies to each element. */
class UrHoldsListedNotes(
    val sku: String,
    @get:JsonSubTypes(JsonSubTypes.Type(UrNote::class)) val purses: List<UrPurse>,
)

/** An interface written as itself and read `as` a class a builder builds, whose builder reads `extra` too. */
@JsonDeserialize(`as` = UrBuiltCard::class)
interface UrBuiltFace {
    val note: String
}

@JsonDeserialize(builder = UrBuiltCard.Builder::class)
class UrBuiltCard(override val note: String, val extra: String) : UrBuiltFace {
    @JsonPOJOBuilder
    class Builder {
        private var note = ""
        private var extra = ""

        fun withNote(note: String): Builder = apply { this.note = note }

        fun withExtra(extra: String): Builder = apply { this.extra = extra }

        fun build(): UrBuiltCard = UrBuiltCard(note, extra)
    }
}

class UrStaticBuilt(@get:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val held: UrBuiltFace)
