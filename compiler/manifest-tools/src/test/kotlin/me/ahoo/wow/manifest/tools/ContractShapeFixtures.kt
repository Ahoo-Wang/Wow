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
import com.fasterxml.jackson.annotation.JsonBackReference
import com.fasterxml.jackson.annotation.JsonFilter
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonManagedReference
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonRawValue
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.annotation.JsonView
import com.fasterxml.jackson.annotation.ObjectIdGenerators
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.JacksonSerializable
import tools.jackson.databind.JsonNode
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.annotation.JsonNaming
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.EnumSet
import java.util.Optional
import java.util.OptionalDouble
import java.util.OptionalInt
import java.util.OptionalLong
import java.util.concurrent.atomic.AtomicReference

// One class per shape of the contract shapes table (ContractShapesInventoryTest), each the least that produces it.

class CsBean(val a: String, var b: Int)

/** Seven properties: Jackson unrolls a bean of up to six. */
class CsWideBean(
    val a: String,
    val b: String,
    val c: String,
    val d: String,
    val e: String,
    val f: String,
    val g: String
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
class CsRename(@JsonProperty("x") val a: String, val fooBar: String)

@JsonIgnoreProperties("b")
class CsIgnoral(val a: String, val b: String, @JsonIgnore val c: String)

class CsInclusion(@JsonInclude(JsonInclude.Include.NON_NULL) val a: String?)

class CsAccess(val r: String, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val w: String = "")

enum class CsLetter { A, B }

class CsEnum(val letter: CsLetter)

class CsContainer(
    val beans: List<CsBean>,
    val names: List<String>,
    val indexed: ArrayList<String>,
    val tags: Set<String>,
    val array: Array<CsBean>,
    val ints: IntArray,
    val counts: Map<String, Int>,
)

// Every primitive array but char[] (text), and a property declared an EnumSet: each a JSON array of its element.
class CsPrimitiveArrays(
    val booleans: BooleanArray,
    val shorts: ShortArray,
    val longs: LongArray,
    val floats: FloatArray,
    val doubles: DoubleArray,
    val letters: EnumSet<CsLetter>,
)

class CsIndexedList(val items: ArrayList<CsBean>)

class CsIterableAndStrings(val iterable: Iterable<String>, val strings: Array<String>)

class CsPrimitiveOptionals(val i: OptionalInt, val l: OptionalLong, val d: OptionalDouble)

class CsReference(val optional: Optional<String>, val atomic: AtomicReference<String>)

// An application's class of a leaf supertype, which the compiler reads by its row: a platform class it never enters.

class CsTags : ArrayList<String>()

class CsHolder : AtomicReference<String>()

class CsAmount(private val value: Long) : Number() {
    override fun toByte(): Byte = value.toByte()

    override fun toDouble(): Double = value.toDouble()

    override fun toFloat(): Float = value.toFloat()

    override fun toInt(): Int = value.toInt()

    override fun toLong(): Long = value

    override fun toShort(): Short = value.toShort()

    override fun toString(): String = value.toString()
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
open class CsByProperty(val a: String = "")

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
open class CsByExisting(val kind: String = "")

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
open class CsByWrapper(val a: String = "")

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
open class CsByArray(val a: String = "")

@JsonTypeInfo(use = JsonTypeInfo.Id.DEDUCTION)
open class CsByDeduction(val a: String = "")

class CsUnion(
    val property: CsByProperty,
    val existing: CsByExisting,
    val wrapper: CsByWrapper,
    val array: CsByArray,
    val deduction: CsByDeduction,
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXTERNAL_PROPERTY, property = "kind")
    val external: CsBean,
)

/** A union the writer describes: a sealed type, its subtypes named by a property. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface CsShape

data class CsCircle(val radius: Int) : CsShape

data class CsSquare(val side: Int) : CsShape

class CsSealedUnion(val shape: CsShape)

/** A union the writer describes as tuples: a sealed type whose type id and value are written as `[id, value]`. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface CsPiece

data class CsPawn(val file: Int) : CsPiece

data class CsRook(val rank: Int) : CsPiece

class CsTupleUnion(val piece: CsPiece)

class CsUnwrapped(@JsonUnwrapped(prefix = "p_") val inner: CsBean, val own: String)

@JsonAppend(attrs = [JsonAppend.Attr("version")])
class CsOpenObject(val a: String) {
    @JsonAnyGetter
    fun extra(): Map<String, Any?> = emptyMap()

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

class CsTree(val node: JsonNode)

/**
 * An application's tree: a path never enters Jackson's own classes by their package, so the compiler's tree rows decide
 * only for a class like this one, which also serializes itself.
 */
class CsOwnTree : ObjectNode(JsonNodeFactory.instance)

/** A class that writes itself and is no tree: a value of its own, by the compiler's row and by the judge. */
class CsSelfWritten : JacksonSerializable.Base() {
    override fun serialize(gen: JsonGenerator, context: SerializationContext) {
        gen.writeString("self")
    }

    override fun serializeWithType(gen: JsonGenerator, context: SerializationContext, typeSer: TypeSerializer) =
        serialize(gen, context)
}

class CsWritten(@JsonValue val code: String)

@JvmInline
value class CsCode(val value: String)

class CsValue(val written: CsWritten, val code: CsCode)

class CsRawValue(@get:JsonRawValue val raw: String)

@JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class)
class CsObjectIdentity(val a: String)

class CsViewed

class CsView(@JsonView(CsViewed::class) val a: String)

@JsonFilter("f")
class CsFilter(val a: String)

class CsChild(@JsonBackReference val parent: CsManagedReference?)

class CsManagedReference(@JsonManagedReference val child: CsChild?)

@JsonFormat(shape = JsonFormat.Shape.ARRAY)
class CsShapeFormat(val a: String, val b: Int)
