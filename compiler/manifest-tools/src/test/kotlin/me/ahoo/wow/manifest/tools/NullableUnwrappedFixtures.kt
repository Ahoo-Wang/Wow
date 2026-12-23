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
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.util.StdConverter
import java.util.Optional

// The payloads of [UnwrappedMembersTest] with an unwrapped member that may be null (#10409), and those let through.

data class NuHome(val street: String, val zip: String)

/** A type that requires nothing: read of no name at all, it is a value of nulls. */
data class NuNote(val text: String? = null, val author: String? = null)

data class NuGetter(val sku: String, @get:JsonUnwrapped val home: NuHome?)

data class NuField(val sku: String, @field:JsonUnwrapped(prefix = "home_") val home: NuHome?)

data class NuParameter(val sku: String, @JsonUnwrapped val home: NuHome?)

data class NuOptional(val sku: String, @get:JsonUnwrapped val note: NuNote?)

/** One of a class body, set after the class is built. */
class NuBody(val sku: String) {
    @get:JsonUnwrapped
    var home: NuHome? = null
}

@Retention(AnnotationRetention.RUNTIME)
@JacksonAnnotationsInside
@JsonUnwrapped
annotation class NuFlat

/** One marked by a bundle of annotations. */
class NuBundled(val sku: String, @field:NuFlat val home: NuHome?)

/** One a command alone writes, for the node that runs it. */
class NuWriteOnly(
    val sku: String,
    @field:JsonUnwrapped
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    val home: NuHome?,
)

/** One whose member's own type unwraps one that may be null. */
class NuInner(val id: String, @get:JsonUnwrapped val inner: NuGetter)

class NuElements(val id: String, val held: List<Map<String, NuGetter>>)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(
    JsonSubTypes.Type(NuShape.Flat::class, name = "flat"),
    JsonSubTypes.Type(NuShape.Plain::class, name = "plain"),
)
sealed interface NuShape {
    data class Flat(val sku: String, @get:JsonUnwrapped val home: NuHome?) : NuShape

    data class Plain(val sku: String) : NuShape
}

class NuSubtype(val id: String, val shape: NuShape)

class NuHolder(val id: String, val held: NuGetter)

class NuInOptional(val id: String, val held: Optional<NuGetter>)

/** Held at every level of a type that holds itself. */
class NuRecursive(val id: String, val held: NuGetter, val next: List<NuRecursive>)

/** One of an interface Jackson reads as a class, which is unwrapped too. */
@JsonDeserialize(`as` = NuNamed::class)
interface NuName {
    val first: String?
}

data class NuNamed(override val first: String? = null) : NuName

data class NuReadAs(val sku: String, @get:JsonUnwrapped val name: NuName?)

/** Read by a deserializer the property names, or its elements', which can tell a missing name from a value. */
data class NuPropertyReader(val id: String, @JsonDeserialize(using = NuGetterReader::class) val held: NuGetter)

data class NuFieldReader(val id: String, @field:JsonDeserialize(using = NuGetterReader::class) val held: NuGetter)

data class NuElementReader(
    val id: String,
    @JsonDeserialize(contentUsing = NuGetterReader::class) val held: List<NuGetter>,
)

class NuGetterReader : ValueDeserializer<NuGetter>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NuGetter = getterOf(ctxt.readTree(p))
}

private fun getterOf(tree: JsonNode): NuGetter = NuGetter(
    tree.path("sku").asString(),
    tree.get("street")?.let { NuHome(it.asString(), tree.path("zip").asString()) },
)

/** Read by a reader of its class's own, which reads what it holds by hand. */
@JsonDeserialize(using = NuHolderReader::class)
data class NuHandRead(val id: String, val held: NuGetter)

class NuHolderReader : ValueDeserializer<NuHandRead>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NuHandRead {
        val tree = ctxt.readTree(p)
        return NuHandRead(tree.path("id").asString(), getterOf(tree.path("held")))
    }
}

/** Read by a deserializer the property names, whose value a converter is given then. */
data class NuReadThenConverted(
    val id: String,
    @JsonDeserialize(using = NuGetterReader::class, converter = NuGetterTidied::class) val held: NuGetter,
)

/** One of a class with a reader of its own, which reads no names from its owner's place. */
data class NuToldHolder(val sku: String, @get:JsonUnwrapped val told: NuTold?)

@JsonDeserialize(using = NuToldReader::class)
data class NuTold(val text: String)

class NuToldReader : ValueDeserializer<NuTold>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NuTold =
        NuTold(ctxt.readTree(p).path("text").asString())
}

/** One of a type its reader tells by a type id, which Jackson does not unwrap. */
data class NuKindHolder(val sku: String, @get:JsonUnwrapped val kind: NuKind?)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(JsonSubTypes.Type(NuKind.One::class, name = "one"))
sealed interface NuKind {
    data class One(val text: String) : NuKind
}

/** What a converter reads is read by the properties of the class it converts from, before the converter runs. */
class NuGetterTidied : StdConverter<NuGetter, NuGetter>() {
    override fun convert(value: NuGetter): NuGetter = value.copy(sku = value.sku.trim())
}

data class NuPropertyConverted(val id: String, @JsonDeserialize(converter = NuGetterTidied::class) val held: NuGetter)

data class NuElementConverted(
    val id: String,
    @JsonDeserialize(contentConverter = NuGetterTidied::class) val held: List<NuGetter>,
)

/** Of a class whose converter's input holds one. */
@JsonDeserialize(converter = NuHolderFrom::class)
data class NuHolderConverted(val id: String, val held: NuGetter)

data class NuHolderInput(val id: String, val held: NuGetter)

class NuHolderFrom : StdConverter<NuHolderInput, NuHolderConverted>() {
    override fun convert(value: NuHolderInput) = NuHolderConverted(value.id, value.held)
}

/** Of a class whose converter's input has one itself. */
@JsonDeserialize(converter = NuSelfFrom::class)
data class NuSelfConverted(val sku: String, @get:JsonUnwrapped val home: NuHome?)

class NuSelfFrom : StdConverter<NuGetter, NuSelfConverted>() {
    override fun convert(value: NuGetter) = NuSelfConverted(value.sku, value.home)
}

/** One whose own class a converter reads, a value of nulls when it is given nothing. */
data class NuPlaceHolder(val sku: String, @get:JsonUnwrapped val place: NuPlace?)

@JsonDeserialize(converter = NuPlaceFrom::class)
data class NuPlace(val text: String?, val author: String?)

class NuPlaceFrom : StdConverter<NuNote, NuPlace>() {
    override fun convert(value: NuNote) = NuPlace(value.text, value.author)
}

/** One with a converter of its own beside the mark. */
data class NuMemberConverted(
    val sku: String,
    @JsonUnwrapped @JsonDeserialize(converter = NuHomeTidied::class) val home: NuHome?,
)

class NuHomeTidied : StdConverter<NuHome, NuHome>() {
    override fun convert(value: NuHome): NuHome = value.copy(street = value.street.trim())
}

/** Converters that lose none: one reads the names flat and nullable, one is given a value that is never null. */
@JsonDeserialize(converter = NuFlatFrom::class)
data class NuFlatConverted(val sku: String, @get:JsonUnwrapped val home: NuHome?)

data class NuFlatInput(val sku: String, val street: String?, val zip: String?)

class NuFlatFrom : StdConverter<NuFlatInput, NuFlatConverted>() {
    override fun convert(value: NuFlatInput) =
        NuFlatConverted(value.sku, value.street?.let { NuHome(it, value.zip.orEmpty()) })
}

@JsonDeserialize(converter = NuGivenFrom::class)
data class NuGivenConverted(val sku: String, @get:JsonUnwrapped val home: NuHome)

class NuGivenFrom : StdConverter<NuGetter, NuGivenConverted>() {
    override fun convert(value: NuGetter) = NuGivenConverted(value.sku, value.home ?: NuHome("", ""))
}

/** Held by a computed property, which nothing reads back. */
data class NuComputedHolder(val id: String) {
    val held: NuGetter get() = NuGetter(id, null)
}

/** Marked members Jackson does not unwrap: it writes and reads each under its own name. */
data class NuMap(val sku: String, @get:JsonUnwrapped val notes: Map<String, String>?)

data class NuMapConverted(
    val sku: String,
    @JsonUnwrapped @JsonDeserialize(contentConverter = NuHomeTidied::class) val homes: Map<String, NuHome>?,
)

data class NuText(val sku: String, @get:JsonUnwrapped val note: String?)

data class NuList(val sku: String, @get:JsonUnwrapped val notes: List<String>?)

data class NuNumber(val sku: String, @get:JsonUnwrapped val number: Int?)

data class NuTree(val sku: String, @get:JsonUnwrapped val tree: JsonNode?)

/** One a disabled mark leaves a property of its own. */
class NuDisabled(val sku: String, @get:JsonUnwrapped(enabled = false) val home: NuHome?)

/** One of a type parameter, given a type that takes no null. */
class NuGeneric<T>(val sku: String, @get:JsonUnwrapped val value: T)

class NuOfNonNull(val id: String, val held: NuGeneric<NuHome>)

/** A Java class's field that a Kotlin class's constructor gives, whose parameter takes no null. */
class NuOfJava(sku: String, home: NuHome) : JavaUnwrappedHome(sku, home)

/** One of a computed property, which nothing reads back. */
class NuComputed(val sku: String) {
    @get:JsonUnwrapped
    val home: NuHome? get() = null
}

/** One a reader of the class's own reads, which can tell a missing name from a value. */
@JsonDeserialize(using = NuOwnReader::class)
data class NuOwnRead(val sku: String, @get:JsonUnwrapped val home: NuHome?)

class NuOwnReader : ValueDeserializer<NuOwnRead>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NuOwnRead {
        val read = getterOf(ctxt.readTree(p))
        return NuOwnRead(read.sku, read.home)
    }
}
