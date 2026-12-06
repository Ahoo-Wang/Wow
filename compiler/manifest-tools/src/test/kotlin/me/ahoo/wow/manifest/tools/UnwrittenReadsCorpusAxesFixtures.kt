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
import com.fasterxml.jackson.annotation.JsonUnwrapped
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonNaming
import tools.jackson.databind.annotation.JsonPOJOBuilder
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.util.StdConverter

// The comparison corpus's axes that `UnwrittenReadsCorpusFixtures.kt` does not cross, of UnwrittenReadsCorpusAxesTest:
// a class-level ignoral on a built class against on its builder; a rename of a builder's property; a builder's property
// the built class does not declare; the walk below a value read `as` another class, by how that class holds the
// declared type's getter; what that class writes, and whether it is read whole, against the declared type; the declared
// type's own object, found by its type's arguments. `Knock` reads a constructor parameter (`pin`) no getter writes.

// A class-level ignoral of `code`, which only the builder reads: on the built class, whose ignorals Jackson's builder
// deserializer does not read, or on the builder, whose it does.

/** The built class ignores `code`, which its builder reads and nothing writes. */
@JsonDeserialize(builder = UcIgnoredOnBuilt.Builder::class)
@JsonIgnoreProperties("code")
class UcIgnoredOnBuilt(val note: String) {
    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private var code: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun withCode(value: String): Builder = apply { code = value }

        fun build(): UcIgnoredOnBuilt = UcIgnoredOnBuilt(note + code.length)
    }
}

/** The builder ignores `code` itself. */
@JsonDeserialize(builder = UcIgnoredOnBuilder.Builder::class)
class UcIgnoredOnBuilder(val note: String) {
    @JsonPOJOBuilder
    @JsonIgnoreProperties("code")
    class Builder {
        private var note: String = ""
        private var code: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun withCode(value: String): Builder = apply { code = value }

        fun build(): UcIgnoredOnBuilder = UcIgnoredOnBuilder(note + code.length)
    }
}

// A value no getter writes, renamed on a builder's property: by `@JsonProperty`, or by the builder's `@JsonNaming`.

@JsonDeserialize(builder = UcRenamedBuilt.Builder::class)
class UcRenamedBuilt(val note: String, private val secret: String?) {
    fun secretLength(): Int = secret?.length ?: 0

    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private var hidden: String? = null

        fun withNote(value: String): Builder = apply { note = value }

        @JsonProperty("code")
        fun withSecretCode(value: String): Builder = apply { hidden = value }

        fun build(): UcRenamedBuilt = UcRenamedBuilt(note, hidden)
    }
}

@JsonDeserialize(builder = UcSnakeBuilt.Builder::class)
class UcSnakeBuilt(val note: String, private val secret: String?) {
    fun secretLength(): Int = secret?.length ?: 0

    @JsonPOJOBuilder
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
    class Builder {
        private var note: String = ""
        private var hidden: String? = null

        fun withNote(value: String): Builder = apply { note = value }

        fun withSecretCode(value: String): Builder = apply { hidden = value }

        fun build(): UcSnakeBuilt = UcSnakeBuilt(note, hidden)
    }
}

// A builder's property the built class does not declare at all. Declared by a private constructor's property:
// `UnwrittenReadsTest.Built`; by a public constructor's private property: `UrInheritedBuilt`.

@JsonDeserialize(builder = UcBuilderOnly.Builder::class)
class UcBuilderOnly(val note: String) {
    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private var code: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun withCode(value: String): Builder = apply { code = value }

        fun build(): UcBuilderOnly = UcBuilderOnly(note + code.length)
    }
}

// The walk below a value read `as` another class, whose declared type's getter writes a `Knock`: the declared type an
// interface, an abstract class or a concrete class; the class read as overriding the getter, inheriting it, built by a
// builder, overriding it write-only, ignoring it, narrowing its type, unwrapping its value. Written as its declared
// type: `UrStaticKnock`. A property only the class read as writes: `UrTwiceHeldKnock`.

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

/** The class read as narrows the getter's type: the declared type writes a value of no class this check walks. */
@JsonDeserialize(`as` = UcKnockNarrowImpl::class)
abstract class UcKnockNarrow {
    abstract val knock: Any
}

class UcKnockNarrowImpl(override val knock: UnwrittenReadsTest.Knock) : UcKnockNarrow()

class UcHoldsKnockNarrow(val sku: String, val held: UcKnockNarrow)

/** The class read as unwraps the getter's value, which the declared type writes as an object of its own. */
@JsonDeserialize(`as` = UcKnockUnwrappedImpl::class)
abstract class UcKnockUnwrapped {
    abstract val knock: UnwrittenReadsTest.Knock
}

class UcKnockUnwrappedImpl(@get:JsonUnwrapped @param:JsonUnwrapped override val knock: UnwrittenReadsTest.Knock) :
    UcKnockUnwrapped()

class UcHoldsKnockUnwrapped(val sku: String, val held: UcKnockUnwrapped)

// What the class read as writes, and whether it is read whole, against the declared type, an abstract class (a value
// written as its own class) or a concrete one: it writes less (its override of the getter is write-only), it has an
// `@JsonAnyGetter`, the declared type is read whole by a delegating creator or by a converter of its own, the class read
// as is. It writes more: `UrReadable`. The declared type has a deserializer of its own: Jackson reads it by that, and no
// class is read as it.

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
open class UcWholeOpen @JsonCreator(mode = JsonCreator.Mode.DELEGATING) constructor(val note: String) {
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length
}

class UcWholeOpenImpl : UcWholeOpen("")

class UcHoldsWholeOpen(val sku: String, val held: UcWholeOpen)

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

class UcPartsHeldImpl @JsonCreator(mode = JsonCreator.Mode.DELEGATING) constructor(val note: String) : UcPartsHeld()

class UcHoldsPartsHeld(val sku: String, val held: UcPartsHeld)

@JsonDeserialize(`as` = UcPartsOpenImpl::class)
open class UcPartsOpen {
    private var secret: String = ""

    fun setPin(value: String) {
        secret = value
    }

    fun pinLength(): Int = secret.length
}

class UcPartsOpenImpl @JsonCreator(mode = JsonCreator.Mode.DELEGATING) constructor(val note: String) : UcPartsOpen()

class UcHoldsPartsOpen(val sku: String, val held: UcPartsOpen)

// A builder-built class's `@JsonAnySetter`: on the class only, which Jackson's builder deserializer never hands an
// entry, on both. On the builder only: `UrBag`.

@JsonDeserialize(builder = UcBuiltOwnBag.Builder::class)
class UcBuiltOwnBag(val note: String) {
    private val rest = HashMap<String, Any?>()

    @JsonAnySetter
    fun put(key: String, value: Any?) {
        rest[key] = value
    }

    fun restSize(): Int = rest.size

    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""

        fun withNote(value: String): Builder = apply { note = value }

        fun build(): UcBuiltOwnBag = UcBuiltOwnBag(note)
    }
}

@JsonDeserialize(builder = UcBuiltBothBags.Builder::class)
class UcBuiltBothBags(val note: String) {
    @JsonAnySetter
    fun put(@Suppress("UNUSED_PARAMETER") key: String, @Suppress("UNUSED_PARAMETER") value: Any?) = Unit

    @JsonPOJOBuilder
    class Builder {
        private var note: String = ""
        private val rest = HashMap<String, Any?>()

        fun withNote(value: String): Builder = apply { note = value }

        @JsonAnySetter
        fun put(key: String, value: Any?) {
            rest[key] = value
        }

        fun build(): UcBuiltBothBags = UcBuiltBothBags(note + rest.size)
    }
}

// The class an any-setter is named by, where the class read as inherits the declared type's: a concrete declared type, an
// abstract one. The class read as's own: `UrHoldsBagAs` (concrete), `UcHoldsBagPlain` (abstract). And a write-only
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

// The class's own object in its own model, found by its type: a generic interface written as itself, whose class read as
// writes the interface over another argument as itself too, an object of the same raw class.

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
