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
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.util.NameTransformer
import tools.jackson.databind.util.StdConverter
import java.util.Optional

// The payloads of [UnwrappedPlacesTest]: members marked unwrapped, written and read in one place or in two (#10530).

data class UpHome(val street: String, val zip: String)

/** A type that requires nothing: read of no name at all, it is a value of nulls. */
data class UpNote(val text: String? = null, val author: String? = null)

// Written and read in one place.

data class UpMark(val sku: String, @JsonUnwrapped val home: UpHome)

data class UpField(val sku: String, @field:JsonUnwrapped(prefix = "home_") val home: UpHome)

data class UpGetter(val sku: String, @get:JsonUnwrapped val home: UpHome)

class UpVar(val sku: String) {
    @get:JsonUnwrapped
    var note: UpNote = UpNote()
}

// By a mark on the constructor's parameter alone, which Jackson takes for the reader.

data class UpParameter(val sku: String, @param:JsonUnwrapped val home: UpHome)

data class UpNullableParameter(val sku: String, @param:JsonUnwrapped val home: UpHome?)

/** Read of nothing by the constructor, and by its name into the field after it: what is written comes back. */
data class UpOptionalParameter(val sku: String, @param:JsonUnwrapped val note: UpNote)

/** The same in a class the build makes no instance of. */
data class UpUnbuiltParameter(val sku: String, @param:JsonUnwrapped val note: UpNote) {
    init {
        require(sku.startsWith("sku-"))
    }
}

/** A parameter that is no property: nothing writes what it reads. */
class UpPassedOn(val sku: String, @param:JsonUnwrapped home: UpHome) {
    val street: String = home.street
}

class UpPassedText(val sku: String, @param:JsonUnwrapped note: String) {
    val size: Int = note.length
}

/** One that is no property either, of a type that requires nothing: its word is written, and set by its own name. */
class UpPassedNote(val sku: String, @param:JsonUnwrapped note: UpNote) {
    val word: String? = note.text
}

data class UpTwoPrefixes(
    val sku: String,
    @get:JsonUnwrapped(prefix = "a_") @param:JsonUnwrapped(prefix = "b_") val home: UpHome,
)

data class UpOffForParameter(
    val sku: String,
    @get:JsonUnwrapped @param:JsonUnwrapped(enabled = false) val home: UpHome,
)

// Read through a builder, whose own marks say where.

@JsonDeserialize(builder = UpBuilt.Builder::class)
class UpBuilt(val sku: String, @get:JsonUnwrapped val home: UpHome) {
    class Builder {
        private var sku = ""
        private var home = UpHome("", "")

        fun withSku(sku: String) = apply { this.sku = sku }

        @JsonUnwrapped
        fun withHome(home: UpHome) = apply { this.home = home }

        fun build() = UpBuilt(sku, home)
    }
}

@JsonDeserialize(builder = UpBuiltByName.Builder::class)
class UpBuiltByName(val sku: String, @get:JsonUnwrapped val home: UpHome) {
    class Builder {
        private var sku = ""
        private var home = UpHome("", "")

        fun withSku(sku: String) = apply { this.sku = sku }

        fun withHome(home: UpHome) = apply { this.home = home }

        fun build() = UpBuiltByName(sku, home)
    }
}

@JsonDeserialize(builder = UpBuiltInPlace.Builder::class)
class UpBuiltInPlace(val sku: String, val home: UpHome) {
    class Builder {
        private var sku = ""
        private var home = UpHome("", "")

        fun withSku(sku: String) = apply { this.sku = sku }

        @JsonUnwrapped
        fun withHome(home: UpHome) = apply { this.home = home }

        fun build() = UpBuiltInPlace(sku, home)
    }
}

// Of a kind Jackson does not unwrap: written under its name, and given to no marked parameter.

data class UpText(val sku: String, @JsonUnwrapped val note: String)

data class UpMap(val sku: String, @JsonUnwrapped val notes: Map<String, String>)

/** Its field is set after the constructor, which takes a null. */
data class UpNullableText(val sku: String, @JsonUnwrapped val note: String?)

data class UpGetterText(val sku: String, @get:JsonUnwrapped val note: String)

data class UpOptional(val sku: String, @get:JsonUnwrapped val note: Optional<UpNote>)

data class UpHoldsOptional(val id: String, val held: UpOptional)

// By a reader or a writer of its own, which unwraps only in a form of its own.

class UpHomeReader : ValueDeserializer<UpHome>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UpHome? = homeOf(ctxt.readTree(p))
}

class UpHomeInPlaceReader : ValueDeserializer<UpHome>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UpHome? = homeOf(ctxt.readTree(p))

    override fun unwrappingDeserializer(
        ctxt: DeserializationContext,
        unwrapper: NameTransformer,
    ): ValueDeserializer<UpHome> = object : ValueDeserializer<UpHome>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UpHome? = homeOf(ctxt.readTree(p))
    }
}

private fun homeOf(tree: JsonNode): UpHome? =
    tree.get("street")?.let { UpHome(it.asString(), tree.path("zip").asString()) }

class UpHomeWriter : ValueSerializer<UpHome>() {
    override fun serialize(value: UpHome, gen: JsonGenerator, ctxt: SerializationContext) {
        gen.writeStartObject()
        gen.writeStringProperty("street", value.street)
        gen.writeStringProperty("zip", value.zip)
        gen.writeEndObject()
    }
}

class UpSameHome : StdConverter<UpHome, UpHome>() {
    override fun convert(value: UpHome): UpHome = value
}

data class UpOwnReader(
    val sku: String,
    @JsonUnwrapped @JsonDeserialize(using = UpHomeReader::class) val home: UpHome,
)

data class UpNullableOwnReader(
    val sku: String,
    @JsonUnwrapped @JsonDeserialize(using = UpHomeReader::class) val home: UpHome?,
)

class UpVarOwnReader(val sku: String) {
    @JsonUnwrapped
    @JsonDeserialize(using = UpHomeReader::class)
    var home: UpHome? = null
}

data class UpInPlaceReader(
    val sku: String,
    @JsonUnwrapped @JsonDeserialize(using = UpHomeInPlaceReader::class) val home: UpHome,
)

data class UpConvertedIn(
    val sku: String,
    @JsonUnwrapped @JsonDeserialize(converter = UpSameHome::class) val home: UpHome,
)

data class UpOwnWriter(
    val sku: String,
    @JsonUnwrapped @JsonSerialize(using = UpHomeWriter::class) val home: UpHome,
)

data class UpConvertedOut(
    val sku: String,
    @JsonUnwrapped @JsonSerialize(converter = UpSameHome::class) val home: UpHome,
)

/** Both of its own, and neither unwraps: written and read under its name, into the field after the constructor. */
data class UpOwnBoth(
    val sku: String,
    @JsonUnwrapped
    @JsonSerialize(using = UpHomeWriter::class)
    @JsonDeserialize(using = UpHomeReader::class)
    val home: UpHome?,
)

@JsonDeserialize(using = UpToldReader::class)
data class UpTold(val text: String)

class UpToldReader : ValueDeserializer<UpTold>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UpTold =
        UpTold(ctxt.readTree(p).path("text").asString())
}

data class UpHoldsTold(val sku: String, @get:JsonUnwrapped val told: UpTold?)

/** Its class's reader unwraps, and tells a missing name from a value. */
@JsonDeserialize(using = UpHeardReader::class)
data class UpHeard(val text: String)

class UpHeardReader : ValueDeserializer<UpHeard>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UpHeard? =
        ctxt.readTree(p).get("text")?.let { UpHeard(it.asString()) }

    override fun unwrappingDeserializer(
        ctxt: DeserializationContext,
        unwrapper: NameTransformer,
    ): ValueDeserializer<UpHeard> = object : ValueDeserializer<UpHeard>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UpHeard? =
            UpHeardReader().deserialize(p, ctxt)
    }
}

data class UpHoldsHeard(val sku: String, @get:JsonUnwrapped val heard: UpHeard?)

@JsonSerialize(using = UpSaidWriter::class)
data class UpSaid(val text: String)

class UpSaidWriter : ValueSerializer<UpSaid>() {
    override fun serialize(value: UpSaid, gen: JsonGenerator, ctxt: SerializationContext) {
        gen.writeStartObject()
        gen.writeStringProperty("text", value.text)
        gen.writeEndObject()
    }
}

data class UpHoldsSaid(val sku: String, @get:JsonUnwrapped val said: UpSaid)

// Of a type read as a class, told by a type id, or read by nothing.

@JsonDeserialize(`as` = UpNamed::class)
interface UpName {
    val first: String?
}

data class UpNamed(override val first: String? = null) : UpName

data class UpReadAs(val sku: String, @get:JsonUnwrapped val name: UpName)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(JsonSubTypes.Type(UpKind.One::class, name = "one"))
sealed interface UpKind {
    data class One(val text: String) : UpKind
}

/** Jackson writes no value of it, and says so as it is asked to. */
data class UpHoldsKind(val sku: String, @get:JsonUnwrapped val kind: UpKind?)

/** Written under its name with its type id, and given to no parameter. */
data class UpKindParameter(val sku: String, @param:JsonUnwrapped val kind: UpKind)

data class UpComputed(val sku: String) {
    @get:JsonUnwrapped
    val home: UpHome get() = UpHome(sku, sku)
}

// Where it is held, and what only a converter reads.

data class UpDeep(val id: String, val held: List<Map<String, UpParameter>>)

data class UpStreet(val street: String, val zip: String)

/** Read in its owner's place alone, of what another class writes there. */
class UpStreetInput(@param:JsonUnwrapped val home: UpHome)

class UpStreetFrom : StdConverter<UpStreetInput, UpStreet>() {
    override fun convert(value: UpStreetInput) = UpStreet(value.home.street, value.home.zip)
}

data class UpConvertedFrom(val id: String, @JsonDeserialize(converter = UpStreetFrom::class) val held: UpStreet)

/** One a command alone writes, for the node that runs it. */
class UpWriteOnly(
    val sku: String,
    @field:JsonUnwrapped
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    val home: UpHome,
)
