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

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer

// An abstract class held by a concrete payload, with no subtype named: Jackson reads it as no class, anywhere.

class UrHoldsKept(val sku: String, val kept: AttrKept)

class UrListOfKept(val sku: String, val kept: List<AttrKept>)

class UrHoldsPinPlaced(val sku: String, val placed: PinPlaced)

class UrHoldsPlacedValue(val sku: String, val placed: PlacedValue<String>)

class UrHoldsSealed(val sku: String, val sealed: AttrSealed)

// An abstract class read `as` a concrete class: Jackson reads that class, wherever the abstract one is held.

/** Write-only on its own constructor's parameter only: the class it is read as writes and reads `pin`. */
@JsonDeserialize(`as` = UrReadableImpl::class)
abstract class UrReadable(@param:JsonProperty(access = WRITE_ONLY) val pin: String)

class UrReadableImpl(pin: String) : UrReadable(pin)

class UrHoldsReadable(val sku: String, val readable: UrReadable)

/** Read `as` a class by its property, not by its own declaration. */
abstract class UrPlain(@param:JsonProperty(access = WRITE_ONLY) val pin: String)

class UrPlainImpl(pin: String) : UrPlain(pin)

class UrHoldsPlainAs(val sku: String, @field:JsonDeserialize(`as` = UrPlainImpl::class) val plain: UrPlain)

/** A write-only field its subclass inherits: the class it is read as reads `kept` and writes none of it. */
@JsonDeserialize(`as` = UrFieldImpl::class)
abstract class UrField {
    @field:JsonProperty(access = WRITE_ONLY)
    var kept: String = ""
}

class UrFieldImpl : UrField()

class UrHoldsField(val sku: String, val field: UrField)

/** The same field, the class it is read as named by the property. */
abstract class UrBareField {
    @field:JsonProperty(access = WRITE_ONLY)
    var kept: String = ""
}

class UrBareFieldImpl : UrBareField()

class UrHoldsBareFieldAs(val sku: String, @field:JsonDeserialize(`as` = UrBareFieldImpl::class) val field: UrBareField)

// Read `as` a class Jackson cannot read it as: an abstract one, or one that is no subtype.

@JsonDeserialize(`as` = UrAbstractTarget::class)
abstract class UrAsAbstract {
    @field:JsonProperty(access = WRITE_ONLY)
    var kept: String = ""
}

abstract class UrAbstractTarget : UrAsAbstract()

class UrAbstractTargetImpl : UrAbstractTarget()

class UrHoldsAsAbstract(val sku: String, val held: UrAsAbstract)

class UrUnrelatedTarget(val other: String = "")

@JsonDeserialize(`as` = UrUnrelatedTarget::class)
abstract class UrAsUnrelated {
    @field:JsonProperty(access = WRITE_ONLY)
    var kept: String = ""
}

class UrAsUnrelatedImpl : UrAsUnrelated()

class UrHoldsAsUnrelated(val sku: String, val held: UrAsUnrelated)

class UrHoldsPropertyUnrelated(
    val sku: String,
    @field:JsonDeserialize(
        `as` = UrUnrelatedTarget::class
    ) val held: UrBareField
)

/** A reference whose content is read as the class its property's `contentAs` names. */
class UrOptionalContentAs(
    val sku: String,
    @field:JsonDeserialize(contentAs = UrPlainImpl::class) val item: java.util.Optional<UrPlain>,
)

/** An abstract type whose own serializer Jackson cannot build: its getter returns a final growing type. */
abstract class UrAbstractDeep {
    abstract val deep: WmDeep<String>?
}

/** A holder that writes one with a serializer of its own, which Jackson builds. */
class UrHoldsSerializedDeep(@get:JsonSerialize(using = ToStringSerializer::class) val held: UrAbstractDeep?)
