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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.AUTO
import com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY
import com.fasterxml.jackson.annotation.JsonProperty.Access.READ_WRITE
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY

// The Kotlin classes of [WriteOnlySitesTest]: each holds a `sku` and a PIN whose `@JsonProperty(access = …)` stands at
// one site, or at several, as the class's name says.

/** A bundle of a write-only mark (`@JacksonAnnotationsInside`). */
@JacksonAnnotationsInside
@JsonProperty(access = WRITE_ONLY)
@Target(AnnotationTarget.FIELD, AnnotationTarget.ANNOTATION_CLASS)
annotation class SecretPin

/** A bundle of a bundle of a write-only mark. */
@JacksonAnnotationsInside
@SecretPin
@Target(AnnotationTarget.FIELD)
annotation class VaultedPin

/** No mark. */
class PlainPin(val sku: String) {
    var pin: String = ""
}

/** Write-only on the field (`@field:`). */
class FieldPin(val sku: String) {
    @field:JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

/** Write-only on the getter (`@get:`). */
class GetterPin(val sku: String) {
    @get:JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

/** Write-only on the setter (`@set:`). */
class SetterPin(val sku: String) {
    @set:JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

/** Write-only on the constructor's parameter (`@param:`). */
class ParamPin(val sku: String, @param:JsonProperty(access = WRITE_ONLY) val pin: String = "")

/** Write-only on a constructor's property with no target, which Kotlin puts on the parameter. */
class UntargetedParamPin(val sku: String, @JsonProperty(access = WRITE_ONLY) val pin: String = "")

/** Write-only on a property of the class body with no target. */
class UntargetedBodyPin(val sku: String) {
    @JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

/** Write-only by a bundle on the field. */
class BundledPin(val sku: String) {
    @field:SecretPin
    var pin: String = ""
}

/** Write-only by a bundle of a bundle on the field. */
class DeepBundledPin(val sku: String) {
    @field:VaultedPin
    var pin: String = ""
}

/** A rename declared before a write-only bundle, which Jackson lets override it. */
class RenameBeforeBundlePin(val sku: String) {
    @field:JsonProperty("pinCode")
    @field:SecretPin
    var pin: String = ""
}

/** A write-only bundle declared before a rename, which Jackson lets override it. */
class BundleBeforeRenamePin(val sku: String) {
    @field:SecretPin
    @field:JsonProperty("pinCode")
    var pin: String = ""
}

/** An interface whose PIN's getter is write-only. */
interface PinVault {
    @get:JsonProperty(access = WRITE_ONLY)
    val pin: String
}

/** A PIN overriding an interface's write-only getter. */
class InterfaceGetterPin(val sku: String, override val pin: String = "") : PinVault

/** An abstract class whose PIN's getter is write-only. */
abstract class PinSafe {
    @get:JsonProperty(access = WRITE_ONLY)
    abstract val pin: String
}

/** A PIN overriding an abstract superclass's write-only getter. */
class SuperclassGetterPin(val sku: String, override val pin: String = "") : PinSafe()

/** A superclass whose PIN's field is write-only. */
open class PinShelf {
    @field:JsonProperty(access = WRITE_ONLY)
    open var pin: String = ""
}

/** A PIN inherited with its superclass's write-only field. */
class InheritedFieldPin(val sku: String) : PinShelf()

/** A PIN declared anew over a superclass's write-only field: the new field hides the marked one. */
class RedeclaredFieldPin(val sku: String) : PinShelf() {
    override var pin: String = ""
}

/** A superclass declaring the PIN on its constructor, unmarked. */
abstract class PinLocated(val pin: String)

/** A PIN inherited, marked write-only on the state's own constructor's parameter, Jackson's creator of it. */
class OwnCreatorPin(val sku: String, @param:JsonProperty(access = WRITE_ONLY) pin: String = "") : PinLocated(pin)

/** A superclass declaring the PIN on its constructor, marked write-only there. */
abstract class PinPlaced(@param:JsonProperty(access = WRITE_ONLY) val pin: String)

/** A PIN inherited, marked write-only on the declaring class's constructor's parameter, not Jackson's creator. */
class DeclaringCreatorPin(val sku: String, pin: String) : PinPlaced(pin)

/** `READ_WRITE` on the getter, `WRITE_ONLY` on the field. */
class ReadWriteGetterPin(val sku: String) {
    @get:JsonProperty(access = READ_WRITE)
    @field:JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

/** `READ_WRITE` on the getter, `WRITE_ONLY` on the setter. */
class ReadWriteGetterSetterPin(val sku: String) {
    @get:JsonProperty(access = READ_WRITE)
    @set:JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

/** `READ_WRITE` on the field, `WRITE_ONLY` on the constructor's parameter. */
class ReadWriteFieldPin(
    val sku: String,
    @param:JsonProperty(access = WRITE_ONLY) @field:JsonProperty(access = READ_WRITE) val pin: String,
)

/** `READ_ONLY` on the getter, `WRITE_ONLY` on the field. */
class ReadOnlyGetterPin(val sku: String) {
    @get:JsonProperty(access = READ_ONLY)
    @field:JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

/** `AUTO` on the getter, `WRITE_ONLY` on the field. */
class AutoGetterPin(val sku: String) {
    @get:JsonProperty(access = AUTO)
    @field:JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

/** `WRITE_ONLY` on the getter, `READ_ONLY` on the field. */
class ReadOnlyFieldPin(val sku: String) {
    @get:JsonProperty(access = WRITE_ONLY)
    @field:JsonProperty(access = READ_ONLY)
    var pin: String = ""
}

/** `READ_ONLY` on the field alone. */
class ReadOnlyPin(val sku: String) {
    @field:JsonProperty(access = READ_ONLY)
    var pin: String = ""
}

/** An ignored getter and a named setter: Jackson reads the PIN and writes none of it. */
class SplitIgnoredPin(val sku: String) {
    @get:JsonIgnore
    @set:JsonProperty
    var pin: String = ""
}

/** A private constructor property: Jackson reads it by its creator and has no getter to write it by. */
class PrivatePin(val sku: String, private val pin: String = "") {
    override fun toString(): String = "$sku:${pin.length}"
}

/** Write-only on the constructor's parameter, beside a field Jackson ignores. */
class IgnoredPin(val sku: String, @param:JsonProperty(access = WRITE_ONLY) val pin: String = "") {
    @field:JsonIgnore
    val trace: String = ""
}

/** Write-only on the getter of a `val` of the class body, which has no setter. */
class GetterValPin(val sku: String) {
    @get:JsonProperty(access = WRITE_ONLY)
    val pin: String = ""
}

/** The getter and the setter named apart, which Jackson splits into two properties: written as one, read as the other. */
class SplitNamesPin(val sku: String) {
    @get:JsonProperty("pinCode")
    @set:JsonProperty("pin")
    var pin: String = ""
}

/** `READ_WRITE` on the getter, `WRITE_ONLY` on a `lateinit` field. */
class LateinitPin(val sku: String) {
    @get:JsonProperty(access = READ_WRITE)
    @field:JsonProperty(access = WRITE_ONLY)
    lateinit var pin: String
}

/** An interface whose PIN's getter is `READ_WRITE`. */
interface ReadWritePinVault {
    @get:JsonProperty(access = READ_WRITE)
    val pin: String
}

/** `WRITE_ONLY` on the field of a PIN overriding an interface's `READ_WRITE` getter. */
class InterfaceReadWritePin(val sku: String) : ReadWritePinVault {
    @field:JsonProperty(access = WRITE_ONLY)
    override var pin: String = ""
}

/** A generic superclass declaring its value on its constructor, marked write-only there. */
abstract class PlacedValue<T>(@param:JsonProperty(access = WRITE_ONLY) val pin: T)

/** A PIN inherited from a generic superclass, marked write-only on that superclass's constructor's parameter. */
class GenericDeclaringCreatorPin(val sku: String, pin: String) : PlacedValue<String>(pin)

/** An interface whose PIN's getter is write-only. */
interface WriteOnlyPinVault {
    @get:JsonProperty(access = WRITE_ONLY)
    val pin: String
}

/** A PIN overriding an interface's write-only getter with a `READ_WRITE` one. */
class ReadWriteOverInterfacePin(val sku: String) : WriteOnlyPinVault {
    @get:JsonProperty(access = READ_WRITE)
    override var pin: String = ""
}

/** A superclass whose PIN's getter is `READ_WRITE` over a `WRITE_ONLY` field: Jackson writes it there. */
open class MixedShelf {
    @get:JsonProperty(access = READ_WRITE)
    @field:JsonProperty(access = WRITE_ONLY)
    open var pin: String = ""
}

/** A PIN declared anew over such a superclass's, which neither class takes as write-only. */
class RedeclaredMixedPin(val sku: String) : MixedShelf() {
    override var pin: String = ""
}

/** A superclass whose PIN Jackson neither reads nor writes: a `WRITE_ONLY` getter over a `READ_ONLY` field. */
open class NeitherShelf {
    @get:JsonProperty(access = WRITE_ONLY)
    @field:JsonProperty(access = READ_ONLY)
    open var pin: String = ""
}

/** A PIN declared anew over such a superclass's, its getter `READ_WRITE`: the superclass takes it as no write-only. */
class ReadWriteOverNeitherPin(val sku: String) : NeitherShelf() {
    @get:JsonProperty(access = READ_WRITE)
    override var pin: String = ""
}

/** `READ_ONLY` on the getter, `WRITE_ONLY` on the setter, which Jackson's description for reading alone holds. */
class ReadOnlyGetterSetterPin(val sku: String) {
    @get:JsonProperty(access = READ_ONLY)
    @set:JsonProperty(access = WRITE_ONLY)
    var pin: String = ""
}

/** A superclass whose PIN's setter is write-only. */
open class SetterShelf {
    @set:JsonProperty(access = WRITE_ONLY)
    open var pin: String = ""
}

/** A PIN overriding a superclass's write-only setter under its own `READ_WRITE` getter: Jackson merges the marks. */
class MergedSetterPin(val sku: String) : SetterShelf() {
    @get:JsonProperty(access = READ_WRITE)
    override var pin: String = ""
}

/** `WRITE_ONLY` on the field, `READ_ONLY` on the setter: Jackson neither reads the PIN nor writes it. */
class WriteOnlyFieldReadOnlySetterPin(val sku: String) {
    @field:JsonProperty(access = WRITE_ONLY)
    @set:JsonProperty(access = READ_ONLY)
    var pin: String = ""
}
