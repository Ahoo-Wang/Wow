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

/** Held by a computed property, which nothing reads back. */
data class NuComputedHolder(val id: String) {
    val held: NuGetter get() = NuGetter(id, null)
}

/** Marked members Jackson does not unwrap: it writes and reads each under its own name. */
data class NuMap(val sku: String, @get:JsonUnwrapped val notes: Map<String, String>?)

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
