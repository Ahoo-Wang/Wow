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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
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

/** One of a type that requires nothing: an instance reads without an error, and its text is not there. */
class UpPassedNote(val sku: String, @param:JsonUnwrapped note: UpNote) {
    private val text = note.text

    override fun equals(other: Any?) = other is UpPassedNote && sku == other.sku && text == other.text

    override fun hashCode() = sku.hashCode()
}

/** One whose word is written under a name of its own, and set by it. */
class UpPassedWord(val sku: String, @param:JsonUnwrapped note: UpNote) {
    val word: String? = note.text
}

/** One whose names another member writes. */
class UpPassedElsewhere(val sku: String, @param:JsonUnwrapped home: UpHome) {
    @get:JsonUnwrapped
    val place: UpHome = home
}

data class UpPrivate(val sku: String, @param:JsonUnwrapped private val note: UpNote)

/** The value comes back after the constructor, and what the constructor made of it does not. */
class UpDerived(val sku: String, @param:JsonUnwrapped val note: UpNote) {
    private val urgent = note.text == "t"

    override fun equals(other: Any?) = other is UpDerived && note == other.note && urgent == other.urgent

    override fun hashCode() = note.hashCode()
}

data class UpTwoPrefixes(
    val sku: String,
    @get:JsonUnwrapped(prefix = "a_") @param:JsonUnwrapped(prefix = "b_") val home: UpHome,
)

data class UpOffForParameter(
    val sku: String,
    @get:JsonUnwrapped @param:JsonUnwrapped(enabled = false) val home: UpHome,
)

/** What the constructor made of it is written, and set by nothing: the class says that it is only written. */
class UpDerivedReadOnly(val sku: String, @param:JsonUnwrapped val note: UpNote) {
    @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
    val urgent: Boolean = note.text == "t"

    override fun equals(other: Any?) = other is UpDerivedReadOnly && note == other.note && urgent == other.urgent

    override fun hashCode() = note.hashCode()
}

@JsonIgnoreProperties(value = ["urgent"], allowGetters = true)
class UpDerivedIgnored(val sku: String, @param:JsonUnwrapped val note: UpNote) {
    val urgent: Boolean = note.text == "t"

    override fun equals(other: Any?) = other is UpDerivedIgnored && note == other.note && urgent == other.urgent

    override fun hashCode() = note.hashCode()
}

/** The same, written and set by its own name. */
class UpDerivedWritten(val sku: String, @param:JsonUnwrapped val note: UpNote) {
    val urgent: Boolean = note.text == "t"

    override fun equals(other: Any?) = other is UpDerivedWritten && note == other.note && urgent == other.urgent

    override fun hashCode() = note.hashCode()
}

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

/** By the parameter's own reader, which a node that sends a command on does not see. */
data class UpParameterReader(
    val sku: String,
    @JsonUnwrapped @param:JsonDeserialize(using = UpHomeInPlaceReader::class) val home: UpHome,
)

data class UpConvertedIn(
    val sku: String,
    @JsonUnwrapped @JsonDeserialize(converter = UpSameHome::class) val home: UpHome,
)

data class UpOwnWriter(
    val sku: String,
    @JsonUnwrapped @JsonSerialize(using = UpHomeWriter::class) val home: UpHome,
)

/** It has an unwrapping form, which Jackson does not ask one the property names for. */
class UpHomeInPlaceWriter : ValueSerializer<UpHome>() {
    override fun serialize(value: UpHome, gen: JsonGenerator, ctxt: SerializationContext) =
        UpHomeWriter().serialize(value, gen, ctxt)

    override fun unwrappingSerializer(unwrapper: NameTransformer): ValueSerializer<UpHome> =
        object : ValueSerializer<UpHome>() {
            override fun isUnwrappingSerializer() = true

            override fun serialize(value: UpHome, gen: JsonGenerator, ctxt: SerializationContext) {
                gen.writeStringProperty("street", value.street)
                gen.writeStringProperty("zip", value.zip)
            }
        }
}

data class UpInPlaceWriter(
    val sku: String,
    @JsonUnwrapped
    @JsonSerialize(using = UpHomeInPlaceWriter::class)
    @JsonDeserialize(using = UpHomeInPlaceReader::class)
    val home: UpHome,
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

/** A class of a hierarchy: Jackson's reader of it as a root is one that reads the type id. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(
    JsonSubTypes.Type(UpStep.Marked::class, name = "marked"),
    JsonSubTypes.Type(UpStep.Parameter::class, name = "parameter"),
    JsonSubTypes.Type(UpStep.OwnReader::class, name = "own"),
)
sealed interface UpStep {
    data class Marked(val sku: String, @JsonUnwrapped val home: UpHome) : UpStep

    data class Parameter(val sku: String, @param:JsonUnwrapped val home: UpHome) : UpStep

    data class OwnReader(
        val sku: String,
        @JsonUnwrapped @JsonDeserialize(using = UpHomeReader::class) val home: UpHome,
    ) : UpStep
}

data class UpHoldsStep(val id: String, val held: UpStep)

data class UpHoldsMarkedStep(val id: String, val held: UpStep.Marked)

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

// Written by a command alone, for the node that runs it.

data class UpWriteOnly(
    val sku: String,
    @JsonUnwrapped @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val home: UpHome,
)

data class UpPrivateWriteOnly(
    val sku: String,
    @JsonUnwrapped @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) private val home: UpHome,
)

/** Its field says neither, so nothing writes it. */
data class UpWriteOnlyParameter(
    val sku: String,
    @param:JsonUnwrapped @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) private val note: UpNote,
)

/** Marked on the field, where another rule sees that a state and an event leave it out. */
data class UpWriteOnlyField(
    val sku: String,
    @field:JsonUnwrapped @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val home: UpHome,
)

data class UpWriteOnlyGetter(
    val sku: String,
    @get:JsonUnwrapped @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val home: UpHome,
)

/** Holds a static companion field beside its settable properties; still reads back cleanly. */
data class UpOptionalWithCompanion(val sku: String, @param:JsonUnwrapped val note: UpNote) {
    companion object {
        const val TAG: String = "v1"
    }
}

/** A non-property parameter whose type has a class-level unwrapping reader (not a bean deserializer). */
class UpPassedHeard(val sku: String, @param:JsonUnwrapped heard: UpHeard, @JsonUnwrapped val home: UpHome) {
    private val kept = heard.text

    fun kept() = kept
}

/** A write-only member whose own deserializer reads under its name; refused on states and events. */
data class UpWriteOnlyOwnReader(
    val sku: String,
    @JsonUnwrapped
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @JsonDeserialize(using = UpHomeReader::class)
    val home: UpHome,
)
