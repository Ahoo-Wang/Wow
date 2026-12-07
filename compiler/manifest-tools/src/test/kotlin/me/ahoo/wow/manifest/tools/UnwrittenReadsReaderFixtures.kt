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
import com.fasterxml.jackson.annotation.JsonRawValue
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.databind.util.Converter
import tools.jackson.databind.util.StdConverter
import java.util.concurrent.CompletableFuture

// Regression fixtures for the independent review findings on #8035: F6 termination through `unknownAt`, non-bean
// `readAs` branches, prefixed unwrapped `@JsonSubTypes`, `@JsonRawValue`, platform `Node.Object` type arguments,
// concrete `@JsonSubTypes` on a `@JsonValue` class, subtype-before-property order, generic platform `Node.Declared`,
// and a class-level deserialization converter cleared on the class read `as`.

/** Reads any value back as itself (for `isReadWhole` in F6 termination counterexamples). */
class UpFromAny : StdConverter<Any, Any>() {
    override fun convert(value: Any): Any = value
}

/** F6 termination counterexample 1: `@JsonRawValue` + read-whole on an `Iterable` whose argument grows. */
class UpGrowRaw<T>(val value: T) {
    @get:JsonRawValue
    @get:JsonDeserialize(converter = UpFromAny::class)
    val next: Iterable<UpGrowRaw<List<T>>>?
        get() = null
}

class UpHoldsGrowRaw(val sku: String, val held: UpGrowRaw<UnwrittenReadsTest.Knock>)

/** F6 termination counterexample 2: `contentConverter` (write & read) on an `ArrayList` whose argument grows. */
class UpGrowArrayList<T>(val value: T) {
    @get:JsonSerialize(contentConverter = UpToText::class)
    @get:JsonDeserialize(contentConverter = UpFromAny::class)
    val next: ArrayList<UpGrowArrayList<List<T>>>?
        get() = null
}

class UpHoldsGrowArrayList(val sku: String, val held: UpGrowArrayList<UnwrittenReadsTest.Knock>)

/** An abstract bean read `as` a class whose own serializer writes a scalar (non-bean branch of a `readAs` union). */
@JsonDeserialize(`as` = UpFaceImplStringed::class)
abstract class UpFaceBean {
    abstract val knock: UnwrittenReadsTest.Knock
}

@JsonSerialize(using = ToStringSerializer::class)
class UpFaceImplStringed(override val knock: UnwrittenReadsTest.Knock) : UpFaceBean()

class UpHoldsFaceBean(val sku: String, val held: UpFaceBean)

/** An abstract bean holding `Knock`, read `as` a class whose `@JsonValue` writes a bean holding `Plain`. */
@JsonDeserialize(`as` = UpFaceImplValued::class)
abstract class UpFaceValued {
    abstract val knock: UnwrittenReadsTest.Knock
}

class UpPlainBox(val plain: UnwrittenReadsTest.Plain)

class UpFaceImplValued(override val knock: UnwrittenReadsTest.Knock) : UpFaceValued() {
    @JsonValue
    fun plain(): UpPlainBox = UpPlainBox(UnwrittenReadsTest.Plain("n", "p"))
}

class UpHoldsFaceValued(val sku: String, val held: UpFaceValued)

/** A concrete property listing `@JsonSubTypes` inside a prefixed `@JsonUnwrapped` bean. */
class UpInnerListed(
    @get:JsonSubTypes(JsonSubTypes.Type(UcSub::class))
    val base: UcBase,
)

class UpPrefixedListed(val sku: String, @get:JsonUnwrapped(prefix = "p_") val wrap: UpInnerListed)

/** A `Knock` written by `@JsonRawValue` (`RawSerializer` -> `Node.Unknown` while `Knock` itself is a `Node.Bean`). */
class UpHoldsRaw(val sku: String, @get:JsonRawValue val raw: UnwrittenReadsTest.Knock)

/** A platform `Node.Object` (`CompletableFuture`) whose Jackson bean properties do not expose its type argument. */
class UpHoldsFuture(val sku: String, val future: CompletableFuture<UnwrittenReadsTest.Knock>)

/** A concrete class with `@JsonSubTypes` (no `@JsonTypeInfo`) written via `@JsonValue`, disabled on its subtype. */
@JsonSubTypes(JsonSubTypes.Type(UpListedValuedSub::class))
open class UpListedValued(@get:JsonValue open val code: String)

class UpListedValuedSub(
    @get:JsonValue(false) override val code: String,
    val knock: UnwrittenReadsTest.Knock,
) : UpListedValued(code)

class UpHoldsListedValued(val sku: String, val held: UpListedValued)

/** A concrete base and subtype both holding `Knock`: `main` walks the property's listed subtype before base's fields. */
open class UpOrderedBase(val knock: UnwrittenReadsTest.Knock)

class UpOrderedSub(knock: UnwrittenReadsTest.Knock) : UpOrderedBase(knock)

class UpHoldsOrderedListed(
    val sku: String,
    @get:JsonSubTypes(JsonSubTypes.Type(UpOrderedSub::class))
    val base: UpOrderedBase,
)

/** A generic platform `Node.Declared` (boxed nullable `kotlin.Result<Knock>`). */
class UpHoldsResult(val sku: String, val held: Result<UnwrittenReadsTest.Knock>?)

/** A declared abstract type with a class-level deserialization converter that its `readAs` subclass clears. */
class UpTextToCleared : StdConverter<String, UpClearedConverter>() {
    override fun convert(value: String): UpClearedConverter = UpClearedConverterSub(value)
}

@JsonDeserialize(`as` = UpClearedConverterSub::class, converter = UpTextToCleared::class)
abstract class UpClearedConverter {
    abstract val note: String

    abstract fun setPin(value: String)
}

@JsonDeserialize(converter = Converter.None::class)
class UpClearedConverterSub(override val note: String) : UpClearedConverter() {
    private var pin: String = ""

    override fun setPin(value: String) {
        pin = value
    }

    fun pinLength(): Int = pin.length
}

class UpHoldsClearedConverter(val sku: String, val held: UpClearedConverter)

/** A deserializer reading [UpClearedDeserializer] whole from text. */
class UpClearedDeserializerReader : ValueDeserializer<UpClearedDeserializer>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UpClearedDeserializer =
        UpClearedDeserializerSub(p.string)
}

/** A declared abstract type with a class-level deserializer that its `readAs` subclass clears. */
@JsonDeserialize(`as` = UpClearedDeserializerSub::class, using = UpClearedDeserializerReader::class)
abstract class UpClearedDeserializer {
    abstract val note: String

    abstract fun setPin(value: String)
}

@JsonDeserialize(using = ValueDeserializer.None::class)
class UpClearedDeserializerSub(override val note: String) : UpClearedDeserializer() {
    private var pin: String = ""

    override fun setPin(value: String) {
        pin = value
    }

    fun pinLength(): Int = pin.length
}

class UpHoldsClearedDeserializer(val sku: String, val held: UpClearedDeserializer)

/** An unwrapped object with an `@JsonAnyGetter` and an unwritten setter: passes `unwrittenInPlace` in step 4. */
class UpAnyGetterInner(val note: String) {
    private var pin: String = ""

    fun setPin(value: String) {
        pin = value
    }

    fun pinLength(): Int = pin.length

    @JsonAnyGetter
    fun extra(): Map<String, Any> = emptyMap()
}

class UpHoldsUnwrappedAnyGetter(val sku: String, @get:JsonUnwrapped val inner: UpAnyGetterInner)

/** An unwrapped object with a delegating creator and an unwritten setter: passes `unwrittenInPlace` in step 4. */
class UpHoldsUnwrappedDelegating(val sku: String, @get:JsonUnwrapped val inner: UrDelegating)
