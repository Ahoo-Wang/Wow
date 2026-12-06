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
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.util.StdConverter

// The comparison corpus's axes that `UnwrittenReadsCorpusFixtures.kt` does not cross, of UnwrittenReadsCorpusAxesTest,
// on a value read `as` another class: the walk below it, by how that class holds the declared type's getter; what that
// class writes, and whether it is read whole, against the declared type; the class an any-setter is named by; the
// declared type's own object, found by its type's arguments. `Knock` reads a constructor parameter (`pin`) no getter
// writes.

// The walk below a value read `as` another class, whose declared type's getter writes a `Knock`: the declared type an
// interface, an abstract class or a concrete class; the class read as overriding the getter, inheriting it, built by a
// builder, overriding it write-only, ignoring it, narrowing its type, unwrapping its value; ignoring two getters of
// one class over two arguments, narrowing a getter's type argument; the declared type unwrapping the value itself,
// listing a subtype on its getter, writing `Knock`s as an `@JsonAnyGetter`'s entries; a write-only value only the class
// read as holds. Written as its declared type: `UrStaticKnock`. A property only the class read as writes:
// `UrTwiceHeldKnock`.

class UcHoldsKnockFace(val sku: String, val held: UrKnockFace)

@JsonDeserialize(`as` = UcKnockAbstractImpl::class)
abstract class UcKnockAbstract {
    abstract val knock: UnwrittenReadsTest.Knock
}

class UcKnockAbstractImpl(override val knock: UnwrittenReadsTest.Knock, val number: String) : UcKnockAbstract()

class UcHoldsKnockAbstract(val sku: String, val held: UcKnockAbstract)

@JsonDeserialize(`as` = UcKnockBaseImpl::class)
abstract class UcKnockBase(val knock: UnwrittenReadsTest.Knock)

class UcKnockBaseImpl(knock: UnwrittenReadsTest.Knock, val number: String) : UcKnockBase(knock)

class UcHoldsKnockBase(val sku: String, val held: UcKnockBase)

@JsonDeserialize(`as` = UcKnockBuilt::class)
abstract class UcKnockBuiltBase(val knock: UnwrittenReadsTest.Knock)

@JsonDeserialize(builder = UcKnockBuilt.Builder::class)
class UcKnockBuilt(knock: UnwrittenReadsTest.Knock, val number: String) : UcKnockBuiltBase(knock) {
    @JsonPOJOBuilder
    class Builder {
        private var knock: UnwrittenReadsTest.Knock? = null
        private var number: String = ""

        fun withKnock(value: UnwrittenReadsTest.Knock): Builder = apply { knock = value }

        fun withNumber(value: String): Builder = apply { number = value }

        fun build(): UcKnockBuilt = UcKnockBuilt(checkNotNull(knock), number)
    }
}

class UcHoldsKnockBuilt(val sku: String, val held: UcKnockBuiltBase)

@JsonDeserialize(`as` = UcKnockBuiltCard::class)
interface UcKnockBuiltFace {
    val knock: UnwrittenReadsTest.Knock
}

@JsonDeserialize(builder = UcKnockBuiltCard.Builder::class)
class UcKnockBuiltCard(override val knock: UnwrittenReadsTest.Knock, val number: String) : UcKnockBuiltFace {
    @JsonPOJOBuilder
    class Builder {
        private var knock: UnwrittenReadsTest.Knock? = null
        private var number: String = ""

        fun withKnock(value: UnwrittenReadsTest.Knock): Builder = apply { knock = value }

        fun withNumber(value: String): Builder = apply { number = value }

        fun build(): UcKnockBuiltCard = UcKnockBuiltCard(checkNotNull(knock), number)
    }
}

class UcHoldsKnockBuiltFace(val sku: String, val held: UcKnockBuiltFace)

@JsonDeserialize(`as` = UcKnockOpenSub::class)
open class UcKnockOpen(open val knock: UnwrittenReadsTest.Knock)

class UcKnockOpenSub(override val knock: UnwrittenReadsTest.Knock, val number: String) : UcKnockOpen(knock)

class UcHoldsKnockOpen(val sku: String, val held: UcKnockOpen)

/** The class read as overrides the getter write-only: Wow's JSON writes no `knock` of a value of it. */
@JsonDeserialize(`as` = UcKnockHiddenImpl::class)
abstract class UcKnockHidden {
    abstract val knock: UnwrittenReadsTest.Knock
}

class UcKnockHiddenImpl(@get:JsonProperty(access = WRITE_ONLY) override val knock: UnwrittenReadsTest.Knock) :
    UcKnockHidden()

class UcHoldsKnockHidden(val sku: String, val held: UcKnockHidden)

/** The class read as ignores the getter: it reads and writes no `knock` at all. */
@JsonDeserialize(`as` = UcKnockIgnoredImpl::class)
abstract class UcKnockIgnored {
    abstract val knock: UnwrittenReadsTest.Knock
}

@JsonIgnoreProperties("knock")
class UcKnockIgnoredImpl(val number: String) : UcKnockIgnored() {
    override val knock: UnwrittenReadsTest.Knock get() = UnwrittenReadsTest.Knock(number, null)
}

class UcHoldsKnockIgnored(val sku: String, val held: UcKnockIgnored)

/** A box of a value of its type's argument. */
class UcPlainBox<T>(val value: T)

/**
 * The class read as ignores the declared type's two getters, which write one class over two arguments: each walked in
 * the model of its own type, arguments bound, the second as well as the first.
 */
@JsonDeserialize(`as` = UcBoxesIgnoredImpl::class)
abstract class UcBoxesIgnored {
    abstract val first: UcPlainBox<UnwrittenReadsTest.Knock>
    abstract val second: UcPlainBox<UnwrittenReadsTest.Plain>
}

@JsonIgnoreProperties("first", "second")
class UcBoxesIgnoredImpl(val number: String) : UcBoxesIgnored() {
    override val first: UcPlainBox<UnwrittenReadsTest.Knock> get() = UcPlainBox(UnwrittenReadsTest.Knock(number, null))
    override val second: UcPlainBox<UnwrittenReadsTest.Plain> get() = UcPlainBox(UnwrittenReadsTest.Plain(number, "p"))
}

class UcHoldsBoxesIgnored(val sku: String, val held: UcBoxesIgnored)

/** The class read as narrows the getter's type: the declared type writes a value of no class this check walks. */
@JsonDeserialize(`as` = UcKnockNarrowImpl::class)
abstract class UcKnockNarrow {
    abstract val knock: Any
}

class UcKnockNarrowImpl(override val knock: UnwrittenReadsTest.Knock) : UcKnockNarrow()

class UcHoldsKnockNarrow(val sku: String, val held: UcKnockNarrow)

/** The class read as narrows the getter's type argument: the declared type writes a box of a value no walk follows. */
@JsonDeserialize(`as` = UcBoxNarrowImpl::class)
abstract class UcBoxNarrow {
    abstract val box: UcPlainBox<*>
}

class UcBoxNarrowImpl(override val box: UcPlainBox<UnwrittenReadsTest.Knock>) : UcBoxNarrow()

class UcHoldsBoxNarrow(val sku: String, val held: UcBoxNarrow)

/** The class read as unwraps the getter's value, which the declared type writes as an object of its own. */
@JsonDeserialize(`as` = UcKnockUnwrappedImpl::class)
abstract class UcKnockUnwrapped {
    abstract val knock: UnwrittenReadsTest.Knock
}

class UcKnockUnwrappedImpl(@get:JsonUnwrapped @param:JsonUnwrapped override val knock: UnwrittenReadsTest.Knock) :
    UcKnockUnwrapped()

class UcHoldsKnockUnwrapped(val sku: String, val held: UcKnockUnwrapped)

/** The declared type unwraps the getter's value itself: what it writes of it are properties of its own, in place. */
@JsonDeserialize(`as` = UcKnockFlatImpl::class)
abstract class UcKnockFlat {
    @get:JsonUnwrapped
    abstract val knock: UnwrittenReadsTest.Knock
}

class UcKnockFlatImpl(@get:JsonUnwrapped @param:JsonUnwrapped override val knock: UnwrittenReadsTest.Knock) :
    UcKnockFlat()

class UcHoldsKnockFlat(val sku: String, val held: UcKnockFlat)

/** The declared type's getter lists a subtype its type does not list, which the class read as's override inherits. */
@JsonDeserialize(`as` = UcPurseListedImpl::class)
abstract class UcPurseListed {
    @get:JsonSubTypes(JsonSubTypes.Type(UrNote::class))
    abstract val purse: UrPurse
}

class UcPurseListedImpl(override val purse: UrPurse) : UcPurseListed()

class UcHoldsPurseListed(val sku: String, val held: UcPurseListed)

/** The declared type writes an `@JsonAnyGetter`'s entries of `Knock` values, which no property of it names. */
@JsonDeserialize(`as` = UcKnockExtrasImpl::class)
abstract class UcKnockExtras {
    @JsonAnyGetter
    abstract fun extras(): Map<String, UnwrittenReadsTest.Knock>
}

class UcKnockExtrasImpl(val number: String) : UcKnockExtras() {
    override fun extras(): Map<String, UnwrittenReadsTest.Knock> = emptyMap()
}

class UcHoldsKnockExtras(val sku: String, val held: UcKnockExtras)

/** The class read as holds a write-only `Knock` the declared type does not declare, whose body writes none of it. */
@JsonDeserialize(`as` = UcSoloImpl::class)
abstract class UcSoloHeld {
    abstract val note: String
}

class UcSoloImpl(
    override val note: String,
    @get:JsonProperty(access = WRITE_ONLY) val knock: UnwrittenReadsTest.Knock,
) : UcSoloHeld()

class UcHoldsSoloHeld(val sku: String, val held: UcSoloHeld)

// What the class read as writes, and whether it is read whole, against the declared type, an abstract class (a value
// written as its own class) or a concrete one: it writes less (its override of the getter is write-only), it has an
// `@JsonAnyGetter`, the declared type is read whole by a delegating creator (read `as` the class by its own annotation
// or by its property's only) or by a converter of its own, has a delegating creator beside a creator of properties, is
// written as a value of its own the class read as turns off, the class read as is read whole. It writes more:
// `UrReadable`. The declared type has a deserializer of its own: Jackson reads it by that, and no class is read as it.

@JsonDeserialize(`as` = UcPassImpl::class)
abstract class UcPassHeld(open val password: String)

class UcPassImpl(@get:JsonProperty(access = WRITE_ONLY) override val password: String) : UcPassHeld(password)

class UcHoldsPassHeld(val sku: String, val held: UcPassHeld)

@JsonDeserialize(`as` = UcPassOpenImpl::class)
open class UcPassOpen(open val password: String)

class UcPassOpenImpl(@get:JsonProperty(access = WRITE_ONLY) override val password: String) : UcPassOpen(password)

class UcHoldsPassOpen(val sku: String, val held: UcPassOpen)

@JsonDeserialize(`as` = UcGetterAnyImpl::class)
abstract class UcGetterAnyHeld {
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length
}

class UcGetterAnyImpl : UcGetterAnyHeld() {
    @JsonAnyGetter
    fun extras(): Map<String, Any?> = emptyMap()
}

class UcHoldsGetterAny(val sku: String, val held: UcGetterAnyHeld)

@JsonDeserialize(`as` = UcGetterAnyOpenImpl::class)
open class UcGetterAnyOpen {
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length
}

class UcGetterAnyOpenImpl : UcGetterAnyOpen() {
    @JsonAnyGetter
    fun extras(): Map<String, Any?> = emptyMap()
}

class UcHoldsGetterAnyOpen(val sku: String, val held: UcGetterAnyOpen)

@JsonDeserialize(`as` = UcWholeHeldImpl::class)
abstract class UcWholeHeld {
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length

    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun of(pin: String): UcWholeHeld = UcWholeHeldImpl().also { it.setPin(pin) }
    }
}

class UcWholeHeldImpl : UcWholeHeld()

class UcHoldsWholeHeld(val sku: String, val held: UcWholeHeld)

@JsonDeserialize(`as` = UcWholeOpenImpl::class)
open class UcWholeOpen
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(val note: String) {
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length
}

class UcWholeOpenImpl : UcWholeOpen("")

class UcHoldsWholeOpen(val sku: String, val held: UcWholeOpen)

/** The declared type is read whole by a delegating creator, and read `as` a class of its own where a property says. */
abstract class UcWholeAt {
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length

    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun of(pin: String): UcWholeAt = UcWholeAtImpl().also { it.setPin(pin) }
    }
}

class UcWholeAtImpl : UcWholeAt()

class UcHoldsWholeAt(val sku: String, @field:JsonDeserialize(`as` = UcWholeAtImpl::class) val held: UcWholeAt)

/** The declared type has a delegating creator beside a creator of properties: it is read property by property. */
@JsonDeserialize(`as` = UcTwoCreatorsImpl::class)
abstract class UcTwoCreators {
    abstract val note: String
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length

    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun of(note: String): UcTwoCreators = UcTwoCreatorsImpl(note)

        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
        fun make(@JsonProperty("note") note: String): UcTwoCreators = UcTwoCreatorsImpl(note)
    }
}

class UcTwoCreatorsImpl(override val note: String) : UcTwoCreators()

class UcHoldsTwoCreators(val sku: String, val held: UcTwoCreators)

/** The declared type's converter, which Jackson does not apply where it reads the class the type names `as`. */
@JsonDeserialize(`as` = UcConvertedImpl::class, converter = UcConvertedHeld.Same::class)
abstract class UcConvertedHeld {
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length

    class Same : StdConverter<UcConvertedHeld, UcConvertedHeld>() {
        override fun convert(value: UcConvertedHeld): UcConvertedHeld = value
    }
}

class UcConvertedImpl : UcConvertedHeld()

class UcHoldsConvertedHeld(val sku: String, val held: UcConvertedHeld)

@JsonDeserialize(`as` = UcConvertedOpenImpl::class, converter = UcConvertedOpen.Same::class)
open class UcConvertedOpen {
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length

    class Same : StdConverter<UcConvertedOpen, UcConvertedOpen>() {
        override fun convert(value: UcConvertedOpen): UcConvertedOpen = value
    }
}

class UcConvertedOpenImpl : UcConvertedOpen()

class UcHoldsConvertedOpen(val sku: String, val held: UcConvertedOpen)

@JsonDeserialize(`as` = UcPartsHeldImpl::class)
abstract class UcPartsHeld {
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length
}

class UcPartsHeldImpl
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(val note: String) : UcPartsHeld()

class UcHoldsPartsHeld(val sku: String, val held: UcPartsHeld)

@JsonDeserialize(`as` = UcPartsOpenImpl::class)
open class UcPartsOpen {
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length
}

class UcPartsOpenImpl
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(val note: String) : UcPartsOpen()

class UcHoldsPartsOpen(val sku: String, val held: UcPartsOpen)

/**
 * The declared type is written as a value of its own (`@JsonValue`), which the class read as turns off: the type's
 * writer cannot say its properties, the class read as's can.
 */
@JsonDeserialize(`as` = UcValuedImpl::class)
abstract class UcValued {
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length

    @JsonValue
    open fun text(): String = "t"
}

class UcValuedImpl(val note: String) : UcValued() {
    @JsonValue(false)
    override fun text(): String = "t"
}

class UcHoldsValued(val sku: String, val held: UcValued)

// The class an any-setter is named by, where the class read as inherits the declared type's: a concrete declared type,
// an abstract one. The class read as's own: `UrHoldsBagAs` (concrete), `UcHoldsBagPlain` (abstract). And a write-only
// property the abstract declared type declares, which the class read as overrides (`UrHoldsPinAs`, concrete).

@JsonDeserialize(`as` = UcBagOpenSub::class)
open class UcBagOpen(val note: String) {
    @JsonAnySetter
    fun put(@Suppress("UNUSED_PARAMETER") key: String, @Suppress("UNUSED_PARAMETER") value: Any?) = Unit
}

class UcBagOpenSub(note: String) : UcBagOpen(note)

class UcHoldsBagOpen(val sku: String, val held: UcBagOpen)

@JsonDeserialize(`as` = UcBagHeldImpl::class)
abstract class UcBagHeld(val note: String) {
    @JsonAnySetter
    fun put(@Suppress("UNUSED_PARAMETER") key: String, @Suppress("UNUSED_PARAMETER") value: Any?) = Unit
}

class UcBagHeldImpl(note: String) : UcBagHeld(note)

class UcHoldsBagHeld(val sku: String, val held: UcBagHeld)

@JsonDeserialize(`as` = UcBagPlainImpl::class)
abstract class UcBagPlain(val note: String)

class UcBagPlainImpl(note: String) : UcBagPlain(note) {
    @JsonAnySetter
    fun put(@Suppress("UNUSED_PARAMETER") key: String, @Suppress("UNUSED_PARAMETER") value: Any?) = Unit
}

class UcHoldsBagPlain(val sku: String, val held: UcBagPlain)

@JsonDeserialize(`as` = UcPinHeldImpl::class)
abstract class UcPinHeld {
    @get:JsonProperty(access = WRITE_ONLY)
    @set:JsonProperty(access = WRITE_ONLY)
    open var pin: String = ""
}

class UcPinHeldImpl : UcPinHeld() {
    override var pin: String = ""
}

class UcHoldsPinHeld(val sku: String, val held: UcPinHeld)

// The class's own object in its own model, found by its type: a generic interface written as itself, whose class read
// as writes the interface over another argument as itself too, an object of the same raw class.

@JsonDeserialize(`as` = UcBoxCard::class)
interface UcBoxFace<T> {
    val value: T
}

class UcBoxCard<T>(
    override val value: T,
    @get:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val other: UcBoxFace<String>?,
) : UcBoxFace<T>

class UcHoldsStaticBox(
    @get:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val held: UcBoxFace<UnwrittenReadsTest.Knock>,
)

/** The same interface written as its own class, read as its class over the same argument. */
class UcHoldsBox(val held: UcBoxFace<UnwrittenReadsTest.Knock>)
