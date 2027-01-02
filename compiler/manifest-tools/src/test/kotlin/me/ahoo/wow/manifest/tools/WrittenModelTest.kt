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

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.annotation.Nulls
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.ContractShapes.Shape
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.EnumNamingStrategies
import tools.jackson.databind.JacksonSerializable
import tools.jackson.databind.JsonNode
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.annotation.EnumNaming
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.ser.std.StdSerializer
import tools.jackson.module.kotlin.readValue
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

@Target(AnnotationTarget.FIELD)
@Retention(AnnotationRetention.RUNTIME)
@Sensitive(SensitivityLevel.CONFIDENTIAL)
annotation class WmSecret

class WmSensitive(
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val pin: String,
    @field:WmSecret val card: String,
    val plain: String,
)

class WmReadOnly(val a: String) {
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    var r: String = "kept"
}

enum class WmNamed {
    @JsonProperty("one")
    ONE,
    TWO,
}

enum class WmCoded(@JsonValue val code: Int) { A(1), B(2) }

@EnumNaming(EnumNamingStrategies.LowerCamelCaseStrategy::class)
enum class WmCamel { FOO_BAR }

class WmEnums(
    val named: WmNamed,
    val coded: WmCoded,
    val camel: WmCamel,
    @JsonFormat(shape = JsonFormat.Shape.NUMBER) val indexed: WmNamed,
    val keyed: Map<WmNamed, Int>,
)

/** A sealed type without a type id: each value is written as its own class, with nothing naming it. */
sealed interface WmPlain

data class WmPlainA(val a: String) : WmPlain

data class WmPlainB(val b: Int) : WmPlain

class WmPlainHolder(val plain: WmPlain)

/** A class Jackson writes by a serializer of its own that no row classes, and Wow's own written by one of Wow's. */
class WmOthers(val address: java.net.InetAddress, val ref: AggregateRef)

@JsonDeserialize(builder = WmBuilt.Builder::class)
class WmBuilt(val a: String) {
    @JsonPOJOBuilder(withPrefix = "")
    class Builder {
        private var a: String = ""

        fun a(value: String): Builder = apply { a = value }

        fun build(): WmBuilt = WmBuilt(a)
    }
}

class WmAnySetter(val a: String) {
    private val others = mutableMapOf<String, Any?>()

    @JsonAnySetter
    fun set(key: String, value: Any?) {
        others[key] = value
    }
}

/** A class Jackson finds no property of. */
class WmEmpty

/** An unwrapped property set by a setter, which no settable property of the reader stands for. */
class WmUnwrappedVar {
    @JsonUnwrapped
    var inner: CsBean? = null
    var own: String = ""
}

/** A collection only a getter gives, which the reader fills through the getter. */
class WmSetterless {
    private val backing = mutableListOf<String>()
    val list: MutableList<String> get() = backing
}

class WmTwo(val a: String, val b: String)

/** One class at two positions, the second written without one of its properties. */
class WmTwice(val plain: WmTwo, @get:JsonIgnoreProperties("b") val trimmed: WmTwo)

class WmMid(val x: String, @JsonUnwrapped(prefix = "i_", suffix = "_s") val inner: WmTwo)

/** An unwrapped value that unwraps one of its own. */
class WmOuter(@JsonUnwrapped(prefix = "o_") val mid: WmMid)

/** A value of an open class, which the writer finds a serializer of only as it writes it. */
open class WmOpenOne(val a: String)

open class WmOpenMid(val x: String, @JsonUnwrapped(prefix = "i_") val inner: WmOpenOne)

class WmOuterOpen(@JsonUnwrapped(prefix = "o_") val mid: WmOpenMid)

enum class WmFlag(@JsonValue val on: Boolean) { YES(true), NO(false) }

enum class WmRate(@JsonValue val rate: Double) { HALF(0.5) }

enum class WmMaybe(@JsonValue val text: String?) { SOME("s"), NONE(null) }

/** An enumeration whose `@JsonValue` is an object: a value of its own. */
enum class WmBoxed(@JsonValue val box: Map<String, Int>) { ONE(mapOf("one" to 1)) }

class WmKinds(val flag: WmFlag, val rate: WmRate, val maybe: WmMaybe, val boxed: WmBoxed)

/** A filter of a property's values, which writes none of them. */
class WmNoneFilter {
    override fun equals(other: Any?): Boolean = other is String

    override fun hashCode(): Int = 0
}

class WmIncluded(
    @get:JsonInclude(JsonInclude.Include.NON_ABSENT) val absent: Optional<String>,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val empty: List<String>,
    @get:JsonInclude(JsonInclude.Include.NON_DEFAULT) val default: Int,
    @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = WmNoneFilter::class) val custom: String,
)

/** A class that writes itself and is no tree. */
class WmSelfWritten : JacksonSerializable.Base() {
    override fun serialize(gen: JsonGenerator, context: SerializationContext) {
        gen.writeString("self")
    }

    override fun serializeWithType(gen: JsonGenerator, context: SerializationContext, typeSer: TypeSerializer) =
        serialize(gen, context)
}

/** Containers whose serializers no row classes yet: listed for step 4. */
class WmIterables(val iterable: Iterable<String>, val iterator: Iterator<String>)

/** Unwrapped values read by a field and by none. */
class WmUnwrappedField {
    @JvmField
    @field:JsonUnwrapped(prefix = "f_")
    var field: WmTwo = WmTwo("a", "b")

    @get:JsonUnwrapped(prefix = "g_")
    val got: WmTwo get() = WmTwo("c", "d")

    @JvmField
    var plain: String = "p"
}

/** A recursive type whose property gives its elements a serializer of their own at each level. */
class WmTree(val name: String, @get:JsonIgnoreProperties("name") val children: List<WmTree>)

class WmLeakChild(@JsonUnwrapped(prefix = "c_") val leaf: WmOpenOne)

class WmLeakMid(val child: WmLeakChild)

/** A plain value inside an unwrapped one, which is written under its own names. */
class WmLeakOuter(@JsonUnwrapped(prefix = "o_") val mid: WmLeakMid)

@JsonFormat(shape = JsonFormat.Shape.NUMBER)
enum class WmNumbered { A, B }

class WmFormats(
    @get:JsonFormat(shape = JsonFormat.Shape.NUMBER) val coded: WmCoded,
    @get:JsonFormat(shape = JsonFormat.Shape.STRING) val named: WmNumbered,
    val numbered: WmNumbered,
)

class WmPlainWriter : StdSerializer<WmPlain>(WmPlain::class.java) {
    override fun serialize(value: WmPlain, gen: JsonGenerator, provider: SerializationContext) {
        gen.writeString("plain")
    }
}

open class WmOpenTwo(val a: String, val b: String)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
abstract class WmAnimal

class WmCat(val lives: Int) : WmAnimal()

/** Properties that give their values, elements and branches what the writer finds for them. */
class WmContexts(
    @get:JsonSerialize(using = WmPlainWriter::class) val written: WmPlain,
    @get:JsonIgnoreProperties("b") val opens: List<WmOpenTwo>,
    @get:JsonIgnoreProperties("b") val maybe: Optional<WmTwo>,
    @get:JsonIgnoreProperties("a") val plain: WmPlain,
    @get:JsonSubTypes(JsonSubTypes.Type(WmCat::class, name = "cat")) val animal: WmAnimal,
)

/** Two setters of one name, which Jackson never needs to choose between as it writes. */
class WmConflict {
    private var t: Long = 0

    fun getTime(): Long = t

    fun setTime(value: Long) {
        t = value
    }

    fun setTime(value: java.util.Date) {
        t = value.time
    }
}

class WmDelegated
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(val v: String)

class WmMaybeKeyed(val byMaybe: Map<WmMaybe, Int>)

/** A value that unwraps a value of its own class, which Jackson writes one level at a time. */
class WmChain(val x: Int, @field:JsonUnwrapped(prefix = "n_") val next: WmChain?)

/** A map keyed by a bean, which Jackson writes by its text. */
class WmBeanKeyed(val byBean: Map<CsBean, Int>)

/** A type whose arguments grow at each level, which Jackson refuses to build a serializer of. */
class WmDeep<T>(val next: WmDeep<List<T>>?)

/**
 * The model of what Wow's JSON writes and reads ([WrittenModel]) is what the mappers write and read: each fixture of
 * the contract shapes inventory and the golden fragments, written by [StateJson] and held to its model
 * ([WrittenModelJson]), its read side by what reading a body back changes, and the names it reads and writes by the
 * definitions the writer writes today.
 */
class WrittenModelTest {
    /** An instance of each fixture that a mapper writes: [CsFilter] it refuses without a filter, so it has none. */
    private val instances: List<Any> = listOf(
        CsBean("a", 1),
        CsWideBean("a", "b", "c", "d", "e", "f", "g"),
        CsRename("x", "y"),
        CsIgnoral("a", "b", "c"),
        CsInclusion(null),
        CsInclusion("v"),
        CsAccess("r", "w"),
        CsEnum(CsLetter.B),
        CsContainer(
            listOf(CsBean("a", 1)),
            listOf("n"),
            arrayListOf("i"),
            setOf("t"),
            arrayOf(CsBean("b", 2)),
            intArrayOf(1),
            mapOf("k" to 1),
        ),
        CsTags().apply { add("t") },
        CsReference(Optional.of("o"), AtomicReference("a")),
        CsHolder().apply { set("h") },
        CsUnion(
            CsByProperty("a"),
            CsByExisting("CsByExisting"),
            CsByWrapper("w"),
            CsByArray("r"),
            CsByDeduction("d"),
            CsBean("e", 1)
        ),
        CsSealedUnion(CsCircle(1)),
        CsSealedUnion(CsSquare(2)),
        CsUnwrapped(CsBean("a", 1), "o"),
        CsOpenObject("a"),
        CsTree(JsonNodeFactory.instance.objectNode().put("any", 1)),
        CsValue(CsWritten("c"), CsCode("v")),
        CsObjectIdentity("a"),
        CsView("a"),
        CsManagedReference(CsChild(null)),
        CsShapeFormat("a", 1),
        WmSensitive("1234", "4321", "p"),
        WmReadOnly("a"),
        WmEnums(WmNamed.ONE, WmCoded.B, WmCamel.FOO_BAR, WmNamed.TWO, mapOf(WmNamed.ONE to 1)),
        WmPlainHolder(WmPlainA("a")),
        WmPlainHolder(WmPlainB(1)),
        WmBuilt("a"),
        WmAnySetter("a"),
        WmTwice(WmTwo("a", "b"), WmTwo("c", "d")),
        WmOuter(WmMid("x", WmTwo("a", "b"))),
        WmOuterOpen(WmOpenMid("x", WmOpenOne("a"))),
        WmKinds(WmFlag.YES, WmRate.HALF, WmMaybe.NONE, WmBoxed.ONE),
        WmIncluded(Optional.empty(), emptyList(), 0, "c"),
        WmIncluded(Optional.of("a"), listOf("e"), 1, "c"),
        WmUnwrappedField(),
        WmTree("r", listOf(WmTree("c", listOf(WmTree("l", emptyList()))))),
        WmLeakOuter(WmLeakMid(WmLeakChild(WmOpenOne("x")))),
        WmFormats(WmCoded.B, WmNumbered.B, WmNumbered.A),
        WmContexts(WmPlainA("w"), listOf(WmOpenTwo("a", "b")), Optional.of(WmTwo("a", "b")), WmPlainA("a"), WmCat(9)),
        WmConflict(),
        WmDelegated("v"),
    )

    @TestFactory
    fun `what the state mapper writes of each fixture is what its model writes`(): List<DynamicTest> =
        instances.map { instance ->
            DynamicTest.dynamicTest(instance.javaClass.simpleName) {
                val written = if (instance is WmIncluded) {
                    // StateJson.mapper fails fast on @JsonInclude(CUSTOM); service routes write it with WowJson.mapper.
                    assertThrows<tools.jackson.core.JacksonException> {
                        StateJson.mapper.valueToTree<JsonNode>(instance)
                    }
                    WowJson.mapper.valueToTree<JsonNode>(instance)
                } else {
                    StateJson.mapper.valueToTree<JsonNode>(instance)
                }
                val check = WrittenModelJson(WrittenModel.of(instance.javaClass)).apply { check(written) }
                check.problems.assert().describedAs("$written").isEmpty()
            }
        }

    @Test
    fun `the model names what each property is written under and how it is read`() {
        props(CsRename::class.java).assert().isEqualTo(
            mapOf("x" to "written a CREATOR [RENAME]", "foo_bar" to "written fooBar CREATOR [RENAME]"),
        )
        props(CsIgnoral::class.java).keys.assert().containsExactly("a")
        props(CsInclusion::class.java).assert().isEqualTo(mapOf("a" to "written a CREATOR [INCLUSION]"))
        props(
            CsAccess::class.java
        ).assert().isEqualTo(mapOf("r" to "written r CREATOR []", "w" to "read w CREATOR [ACCESS]"))
        props(
            WmReadOnly::class.java
        ).assert().isEqualTo(mapOf("a" to "written a CREATOR []", "r" to "written r null [ACCESS]"))
        props(CsView::class.java).assert().isEqualTo(mapOf("a" to "written a CREATOR [VIEW]"))
        props(
            CsUnwrapped::class.java
        ).assert().isEqualTo(mapOf("inner" to "written inner CREATOR []", "own" to "written own CREATOR []"))
        props(
            CsManagedReference::class.java
        ).assert().isEqualTo(mapOf("child" to "written child OTHER [MANAGED_REFERENCE]"))
        val model = WrittenModel.of(CsUnwrapped::class.java)
        val inner = model.objectOf(model.root)!!.property("inner")!!
        inner.unwrapped.assert().isEqualTo(WrittenNode.Unwrapping("p_", "", takesNull = false))
        // The value's object is the one written in the owner's place, each property read as its class reads it.
        model.objectOf(inner.node)!!.properties.map { "${it.name} ${it.internalName} ${it.read} ${it.shapes}" }.assert()
            .containsExactly("p_a a CREATOR []", "p_b b CREATOR []")
        WrittenModel.of(CsAccess::class.java).let { it.objectOf(it.root)!!.property("w")!! }.let {
            it.writeOnly.assert().isTrue()
            it.writeOnlyMark.assert().isTrue()
        }
    }

    @Test
    fun `the model reads the shapes no serializer's class tells from the writer's and the reader's state`() {
        shapesOf(CsObjectIdentity::class.java).assert().containsExactly(Shape.OBJECT_IDENTITY)
        // The object id is the object's identity, written by its writer and read by its reader, no property of it.
        props(CsObjectIdentity::class.java).keys.assert().containsExactly("a")
        shapesOf(CsFilter::class.java).assert().containsExactly(Shape.FILTER)
        shapesOf(CsShapeFormat::class.java).assert().containsExactly(Shape.SHAPE_FORMAT)
        shapesOf(CsManagedReference::class.java).assert().containsExactly(Shape.MANAGED_REFERENCE)
        shapesOf(CsBean::class.java).assert().isEmpty()
        val open = WrittenModel.of(CsOpenObject::class.java).let { it.objectOf(it.root)!!.open }
        open.assert().isEqualTo(WrittenNode.Open("extra", listOf("version")))
    }

    @Test
    fun `the model classes a value by what its serializer writes`() {
        val value = WrittenModel.of(CsValue::class.java).let { it.objectOf(it.root)!! }
        value.property("written")!!.node.assert().isInstanceOf(WrittenNode.Declared::class.java)
        // A value class is boxed by a converter at its property: a value of its own, though it is written as text.
        value.property("code")!!.node.assert().isInstanceOf(WrittenNode.Declared::class.java)
        WrittenModel.of(CsCode::class.java).root.assert().isInstanceOf(WrittenNode.Declared::class.java)
        // A converter of a scalar to a scalar is a scalar Wow describes.
        WrittenModel.of(kotlin.time.Duration::class.java).root.assert().isInstanceOf(WrittenNode.Scalar::class.java)
        WrittenModel.of(CsTree::class.java).let { it.objectOf(it.root)!!.property("node")!!.node }
            .assert().isInstanceOf(WrittenNode.Tree::class.java)
        WrittenModel.of(CsAmount::class.java).root.assert().isInstanceOf(WrittenNode.Scalar::class.java)
        WrittenModel.of(CsTags::class.java).root.assert().isInstanceOf(WrittenNode.Array::class.java)
        WrittenModel.of(CsHolder::class.java).root.assert().isInstanceOf(WrittenNode.Reference::class.java)
        val enums = WrittenModel.of(WmEnums::class.java).let { it.objectOf(it.root)!! }
        // A property's number format writes ordinals; Jackson 3.2 writes a constant's own name over its ordinal.
        val indexed = WmNamed.entries.map { constant ->
            val written = StateJson.mapper.valueToTree<JsonNode>(
                WmEnums(WmNamed.ONE, WmCoded.B, WmCamel.FOO_BAR, constant, emptyMap()),
            ).get("indexed")
            "${constant.name}=${if (written.isString) written.asString() else written} " +
                if (written.isString) "STRING" else "INTEGER"
        }
        enums.properties.associate { property ->
            property.name to (property.node as? WrittenNode.Enum)?.values?.map { "${it.constant}=${it.value} ${it.kind}" }
        }.assert().isEqualTo(
            mapOf(
                "named" to listOf("ONE=one STRING", "TWO=TWO STRING"),
                "coded" to listOf("A=1 INTEGER", "B=2 INTEGER"),
                "camel" to listOf("FOO_BAR=fooBar STRING"),
                "indexed" to indexed,
                "keyed" to null,
            ),
        )
        val keys = listOf(
            WrittenNode.EnumValue("ONE", "one", WrittenNode.JsonKind.STRING),
            WrittenNode.EnumValue("TWO", "TWO", WrittenNode.JsonKind.STRING),
        )
        (enums.property("keyed")!!.node as WrittenNode.Map).key.assert().isEqualTo(
            WrittenNode.Enum(StateJson.mapper.constructType(WmNamed::class.java), keys),
        )
    }

    @Test
    fun `the model writes each union's type id as the type serializer does, and every branch`() {
        val union = WrittenModel.of(CsUnion::class.java).let { it.objectOf(it.root)!! }
        union.properties.associate { property ->
            val node = property.node as WrittenNode.Union
            property.name to "${node.typeId} ${node.branches.map { it.name }}"
        }.assert().isEqualTo(
            mapOf(
                "property" to "TypeId(inclusion=PROPERTY, property=kind, id=NAME, visible=false) [CsByProperty]",
                "existing" to "TypeId(inclusion=EXISTING_PROPERTY, property=kind, id=NAME, visible=false) [CsByExisting]",
                "wrapper" to "TypeId(inclusion=WRAPPER_OBJECT, property=@type, id=NAME, visible=false) [CsByWrapper]",
                "array" to "TypeId(inclusion=WRAPPER_ARRAY, property=@type, id=NAME, visible=false) [CsByArray]",
                "deduction" to "TypeId(inclusion=EXISTING_PROPERTY, property=null, id=DEDUCTION, visible=false) [null]",
                "external" to "TypeId(inclusion=EXTERNAL_PROPERTY, property=kind, id=NAME, visible=false) [CsBean]",
            ),
        )
        val sealed = WrittenModel.of(CsSealedUnion::class.java).let { it.objectOf(it.root)!!.property("shape")!!.node }
        (sealed as WrittenNode.Union).branches.map { it.name }.assert().containsExactly("CsCircle", "CsSquare")
        // A branch is read by its own reader, which the root's type id reader wraps.
        WrittenModel.of(CsByProperty::class.java).objects.single().property("a")!!.read.assert()
            .isEqualTo(WrittenNode.Read.CREATOR)
    }

    @Test
    fun `the model gives each enumeration value its JSON kind, each inclusion its values, and each container its elements`() {
        val kinds = WrittenModel.of(WmKinds::class.java).let { it.objectOf(it.root)!! }
        kinds.properties.associate { property ->
            property.name to (
                (property.node as? WrittenNode.Enum)?.values?.map {
                    "${it.value} ${it.kind}"
                } ?: property.node::class.simpleName
                )
        }.assert().isEqualTo(
            mapOf(
                "flag" to listOf("true BOOLEAN", "false BOOLEAN"),
                "rate" to listOf("0.5 NUMBER"),
                "maybe" to listOf("s STRING", "null NULL"),
                "boxed" to "Declared",
            ),
        )
        WrittenModel.of(WmIncluded::class.java).let { it.objectOf(it.root)!! }.properties
            .associate { "${it.name} ${it.shapes}" to it.suppressed }.assert().isEqualTo(
                mapOf(
                    "absent [INCLUSION]" to WrittenNode.Suppressed.ABSENT,
                    "empty [INCLUSION]" to WrittenNode.Suppressed.EMPTY,
                    "default [INCLUSION]" to WrittenNode.Suppressed.DEFAULT,
                    "custom [INCLUSION]" to WrittenNode.Suppressed.CUSTOM,
                ),
            )
        WrittenModel.of(WmIterables::class.java).let { it.objectOf(it.root)!! }.properties.map {
            (it.node as? WrittenNode.Array)?.element?.type?.rawClass ?: (it.node as WrittenNode.Unknown).reason
        }.assert().containsExactly(String::class.java, "no row classes its serializer")
        (WrittenModel.of(WmSelfWritten::class.java).root as WrittenNode.Declared).why.assert()
            .isEqualTo("it serializes itself (JacksonSerializable)")
        props(WmUnwrappedField::class.java).assert()
            .isEqualTo(
                mapOf(
                    "field" to "written field FIELD []",
                    "got" to "written got null [ACCESS]",
                    "plain" to "written plain FIELD []",
                )
            )
        val model = WrittenModel.of(WmUnwrappedField::class.java)
        val root = model.objectOf(model.root)!!
        model.objectOf(root as WrittenNode).assert().isSameAs(root)
        model.objectOf(
            root.property("field")!!.node.let { model.objectOf(it)!!.property("f_a")!!.node }
        ).assert().isNull()
        root.property("got")!!.writeOnly.assert().isFalse()
    }

    @Test
    fun `each value is what the writer finds for it at its position, its property's annotations applied`() {
        val tree = WrittenModel.of(WmTree::class.java)
        val element = (tree.objectOf(tree.root)!!.property("children")!!.node as WrittenNode.Array).element
        tree.objectOf(element)!!.properties.filter { it.written }.map { it.name }.assert().containsExactly("children")
        val formats = WrittenModel.of(WmFormats::class.java).let { it.objectOf(it.root)!! }
        formats.properties.associate { property ->
            property.name to (property.node as WrittenNode.Enum).values.map { "${it.value} ${it.kind}" }
        }.assert().isEqualTo(
            mapOf(
                "coded" to listOf("1 INTEGER", "2 INTEGER"),
                "named" to listOf("A STRING", "B STRING"),
                "numbered" to listOf("0 INTEGER", "1 INTEGER"),
            ),
        )
        val contexts = WrittenModel.of(WmContexts::class.java)
        val owner = contexts.objectOf(contexts.root)!!
        owner.property("written")!!.node.assert().isInstanceOf(WrittenNode.Declared::class.java)
        val opened = (owner.property("opens")!!.node as WrittenNode.Array).element
        contexts.objectOf(opened)!!.properties.filter { it.written }.map { it.name }.assert().containsExactly("a")
        val maybe = (owner.property("maybe")!!.node as WrittenNode.Reference).content
        contexts.objectOf(maybe)!!.properties.filter { it.written }.map { it.name }.assert().containsExactly("a")
        val plain = owner.property("plain")!!.node as WrittenNode.Union
        contexts.objectOf(plain.branches.first().node)!!.properties.filter { it.written }.assert().isEmpty()
        // A subtype only the property lists is a branch, under the id the writer writes it with.
        val animal = StateJson.mapper.valueToTree<JsonNode>(
            WmContexts(WmPlainA("w"), emptyList(), Optional.empty(), WmPlainA("a"), WmCat(9)),
        ).get("animal").get("@type").asString()
        (owner.property("animal")!!.node as WrittenNode.Union).branches.map { it.name }.assert().containsExactly(animal)
        WrittenModel.of(WmDelegated::class.java).let { it.objectOf(it.root)!!.readsProperties }.assert().isFalse()
        // The first level is unwrapped as written; the one below it is unknown, where the walk would never end.
        val chain = WrittenModel.of(WmChain::class.java)
        chain.writtenOf(chain.objectOf(chain.root)!!).map { it.name }.assert().containsExactly("x", "n_x", "n_next")
        chain.objects.flatMap { it.properties }.mapNotNull { (it.node as? WrittenNode.Unknown)?.reason }.assert()
            .containsExactly("a value that unwraps a value of its own class")
        WrittenModel.of(WmMaybeKeyed::class.java).let { it.objectOf(it.root)!!.property("byMaybe")!!.node }
            .let { (it as WrittenNode.Map).key }.assert().isInstanceOf(WrittenNode.Scalar::class.java)
    }

    @Test
    fun `one class written otherwise at two positions is two objects, each as written there`() {
        val model = WrittenModel.of(WmTwice::class.java)
        val owner = model.objectOf(model.root)!!
        listOf("plain", "trimmed").associateWith { name ->
            model.objectOf(owner.property(name)!!.node)!!.properties.filter { it.written }.map { it.name }
        }.assert().isEqualTo(mapOf("plain" to listOf("a", "b"), "trimmed" to listOf("a")))
        model.objects.filter { it.type.rawClass == WmTwo::class.java }.assert().hasSize(2)
    }

    @Test
    fun `an object's names in its own place are its unwrapped values' as the writer writes them there`() {
        val model = WrittenModel.of(WmOuter::class.java)
        // A final type's unwrapped value keeps its own prefix and suffix only: Jackson gave it them before the outer.
        model.writtenOf(model.objectOf(model.root)!!).map { "${it.name} ${it.through.map { p -> p.name }}" }
            .assert().containsExactly("o_x [mid]", "i_a_s [mid, o_inner]", "i_b_s [mid, o_inner]")
        // An open class's is unwrapped as it is written, under both: the outer renames what the inner gave.
        val open = WrittenModel.of(WmOuterOpen::class.java)
        open.writtenOf(open.objectOf(open.root)!!).map { it.name }.assert().containsExactly("o_x", "o_i_a")
    }

    @Test
    fun `a run walks each root and pair of mappers once, and mappers configured otherwise apart`() {
        val models = WrittenModels()
        models.of(WmTwo::class.java).assert().isSameAs(models.of(WmTwo::class.java))
        val other = JsonMapper.builder().build()
        models.of(WmTwo::class.java, other).assert().isNotSameAs(models.of(WmTwo::class.java))
        WrittenModels().of(WmTwo::class.java).assert().isNotSameAs(models.of(WmTwo::class.java))
    }

    @Test
    fun `a sealed type without a type id is a union of its subclasses with no id`() {
        val plain = WrittenModel.of(WmPlainHolder::class.java).let { it.objectOf(it.root)!!.property("plain")!!.node }
        (plain as WrittenNode.Union).typeId.assert().isNull()
        plain.branches.map { it.node.type.rawClass }.assert().containsExactly(
            WmPlainA::class.java,
            WmPlainB::class.java
        )
    }

    @Test
    fun `a serializer no row classes is unknown, one of an application or of Wow is its own value`() {
        val others = WrittenModel.of(WmOthers::class.java).let { it.objectOf(it.root)!! }
        (
            others.property(
                "address"
            )!!.node as WrittenNode.Unknown
            ).reason.assert().isEqualTo("no row classes its serializer")
        (
            others.property(
                "ref"
            )!!.node as WrittenNode.Declared
            ).why.assert().startsWith("its own serializer me.ahoo.wow.")
        val keyed = WrittenModel.of(WmBeanKeyed::class.java).let { it.objectOf(it.root)!!.property("byBean")!!.node }
        (keyed as WrittenNode.Map).key.assert().isInstanceOf(WrittenNode.Scalar::class.java)
    }

    @Test
    fun `the model reads a builder's properties and an any-setter, and a type the writer refuses is unknown`() {
        WrittenModel.of(WmBuilt::class.java).let { it.objectOf(it.root)!!.property("a")!!.read }
            .assert().isEqualTo(WrittenNode.Read.BUILDER)
        WrittenModel.of(WmAnySetter::class.java).let { it.objectOf(it.root)!!.anySetter }.assert()
            .isEqualTo(WmAnySetter::class.java)
        (WrittenModel.of(WmDeep::class.java).root as WrittenNode.Unknown).reason.assert()
            .isEqualTo("a type whose arguments grow at each level")
        // A class without properties is an empty object; `Any` is what the writer finds no property of until it writes.
        WrittenModel.of(WmEmpty::class.java).let { it.objectOf(it.root)!!.properties }.assert().isEmpty()
        (WrittenModel.of(Any::class.java).root as WrittenNode.Unknown).reason.assert()
            .isEqualTo("its serializer's row is UNKNOWN")
        props(WmUnwrappedVar::class.java).assert()
            .isEqualTo(mapOf("inner" to "written inner SETTER []", "own" to "written own SETTER []"))
        // Wow's reader does not read a collection through its getter; a reader that uses getters as setters does.
        WrittenModel.of(
            WmSetterless::class.java
        ).let { it.objectOf(it.root)!!.property("list")!!.read }.assert().isNull()
        val getters = JsonMapper.builder().enable(MapperFeature.USE_GETTERS_AS_SETTERS).build()
        WrittenModel.of(WmSetterless::class.java, StateJson.mapper, getters)
            .let { it.objectOf(it.root)!!.property("list")!!.read }.assert().isEqualTo(WrittenNode.Read.SETTERLESS)
    }

    @Test
    fun `the model finds a sensitive mark where Jackson merges it, a bundle's among them`() {
        val model = WrittenModel.of(WmSensitive::class.java)
        model.objectOf(model.root)!!.properties.associate { it.name to it.sensitive }.assert()
            .isEqualTo(mapOf("pin" to true, "card" to true, "plain" to false))
    }

    /**
     * Each property a root object writes is read, by the model, exactly when replacing its value in what was written
     * changes what reading it back and writing it again gives; a write-only property, by the value read into it.
     */
    @Test
    fun `the model reads a property exactly where reading a body back takes its value`() {
        val pairs = listOf(
            CsBean("a", 1) to CsBean("b", 2),
            CsRename("x", "y") to CsRename("x2", "y2"),
            CsEnum(CsLetter.A) to CsEnum(CsLetter.B),
            CsUnwrapped(CsBean("a", 1), "o") to CsUnwrapped(CsBean("b", 2), "o2"),
            WmReadOnly("a") to WmReadOnly("b").apply { r = "other" },
        )
        val mismatches = pairs.flatMap { (first, second) ->
            val model = WrittenModel.of(first.javaClass)
            val one = StateJson.mapper.valueToTree<ObjectNode>(first)
            val other = StateJson.mapper.valueToTree<ObjectNode>(second)
            model.objectOf(
                model.root
            )!!.properties.filter { it.written && it.unwrapped == null }.mapNotNull { property ->
                val body = one.deepCopy().also { it.set(property.name, other.get(property.name)) }
                val again = StateJson.mapper.valueToTree<ObjectNode>(
                    WowJson.mapper.readValue(body.toString(), first.javaClass)
                )
                val taken = again.get(property.name) == other.get(property.name) && one.get(property.name) != other.get(property.name)
                "${first.javaClass.simpleName}.${property.name}".takeIf { taken != (property.read != null) }
            }
        }
        mismatches.assert().isEmpty()
        val access: CsAccess = WowJson.mapper.readValue("""{"r":"r","w":"read"}""")
        access.w.assert().isEqualTo("read")
        WrittenNode.TypeId(WrittenNode.TypeIdInclusion.PROPERTY, "kind", WrittenNode.TypeIdKind.NAME)
            .visible.assert().isFalse()
    }

    /**
     * The definitions the writer writes today ([SchemaDialectTest]'s golden fragments) name what the model writes or
     * reads of each object they define, and mark write-only what it reads and writes none of, but the differences
     * listed here, which the schema consistency check (step 4) decides.
     */
    @Test
    fun `the golden fragments name the properties the model writes or reads, but the listed differences`() {
        val differences = goldens.flatMap { type ->
            val text = requireNotNull(javaClass.getResource("/dialect/golden/${type.simpleName}.json")).readText()
            val definitions: Map<String, Map<String, Any?>> = WowJson.mapper.readValue(text)
            val model = WrittenModel.of(type)
            val byClass = definitions.values
                .mapNotNull { def -> (def["x-wow-class"] as? String)?.let { it to def } }
                .toMap()
            model.objects.mapNotNull { owner -> byClass[owner.type.rawClass.name]?.let { owner to it } }
                .flatMap { (owner, definition) -> differencesOf(model, owner, definition) }
        }
        differences.assert().isEqualTo(knownDifferences)
    }

    private val goldens = listOf(
        CsBean::class.java, CsRename::class.java, CsIgnoral::class.java, CsInclusion::class.java, CsAccess::class.java,
        CsEnum::class.java, CsContainer::class.java, CsReference::class.java, CsSealedUnion::class.java,
        CsUnwrapped::class.java, CsOpenObject::class.java, CsTree::class.java,
        CsWords::class.java, CsBounds::class.java, CsComputed::class.java, CsKeyed::class.java,
        CsReading::class.java, CsSearched::class.java, CsDeclared::class.java, CsMasked::class.java,
    )

    /**
     * What a golden definition and the model of its object say differently: names, and write-only marks. A
     * `@JsonAppend` attribute is written beside the properties of an object the any-getter opens, which its definition
     * describes as more properties of any name, not by its name.
     */
    private val knownDifferences = listOf("CsOpenObject.version: written or read, not described")

    @Suppress("UNCHECKED_CAST")
    private fun differencesOf(
        model: WrittenModel,
        owner: WrittenNode.Object,
        definition: Map<String, Any?>
    ): List<String> {
        if (definition["type"] != "object") return emptyList()
        val parts = listOf(definition) + (definition["allOf"] as? List<Map<String, Any?>>).orEmpty()
        val described = parts.flatMap { (it["properties"] as? Map<String, Map<String, Any?>>).orEmpty().entries }
            .filterNot { it.value.keys == setOf("const") }
            .associate { it.key to (it.value["writeOnly"] == true) }
        val modelled = owner.properties.filter { !it.written }.associate { it.name to it.writeOnly } +
            model.writtenOf(owner).filter { it.kind != WrittenNode.Placed.Kind.ANY_GETTER }
                .associate { it.name to false }
        val name = owner.type.rawClass.simpleName
        return (described.keys + modelled.keys).sorted().mapNotNull { key ->
            when {
                key !in modelled -> "$name.$key: described, neither written nor read"
                key !in described -> "$name.$key: written or read, not described"
                described[key] != modelled[key] -> "$name.$key: writeOnly ${described[key]} described, ${modelled[key]} modelled"
                else -> null
            }
        }
    }

    private fun shapesOf(type: Class<*>): Set<Shape> = WrittenModel.of(type).let { it.objectOf(it.root)!!.shapes }

    class ContentConstraintsModel(
        @get:JsonInclude(content = JsonInclude.Include.NON_NULL)
        val nonNullMap: Map<String, String?> = emptyMap(),
        @get:JsonInclude(content = JsonInclude.Include.NON_EMPTY)
        val nonEmptyMap: Map<String, String> = emptyMap(),
        @param:JsonSetter(contentNulls = Nulls.SKIP)
        val skippedList: List<String?> = emptyList(),
        @param:JsonSetter(contentNulls = Nulls.AS_EMPTY)
        val emptiedMap: Map<String, String?> = emptyMap(),
    )

    class WriteOnlyContentNullsModel {
        @set:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @set:JsonSetter(contentNulls = Nulls.SKIP)
        var onlyRead: List<String?> = emptyList()
    }

    @Test
    fun `WrittenModel records contentSuppressed and contentNullHandling on written and read-only properties (#9320)`() {
        val model = WrittenModel.of(ContentConstraintsModel::class.java).let { it.objectOf(it.root)!! }
        model.property("nonNullMap")!!.let { prop ->
            prop.suppressed.assert().isEqualTo(WrittenNode.Suppressed.NEVER)
            prop.contentSuppressed.assert().isEqualTo(WrittenNode.Suppressed.NULL)
            prop.shapes.assert().contains(Shape.INCLUSION)
        }
        model.property("nonEmptyMap")!!.contentSuppressed.assert().isEqualTo(WrittenNode.Suppressed.EMPTY)
        model.property("skippedList")!!.contentNullHandling.assert().isEqualTo(WrittenNode.NullHandling.SKIP)
        model.property("emptiedMap")!!.contentNullHandling.assert().isEqualTo(WrittenNode.NullHandling.AS_EMPTY)

        val readOnly = WrittenModel.of(WriteOnlyContentNullsModel::class.java).let { it.objectOf(it.root)!! }
        readOnly.property("onlyRead")!!.contentNullHandling.assert().isEqualTo(WrittenNode.NullHandling.SKIP)
    }

    class WmShelf(val label: String = "s") {
        var seen: Int = 0
    }

    class WmHoldsShelfAllowGetters(
        @field:JsonIgnoreProperties(value = ["seen"], allowGetters = true) val shelf: WmShelf = WmShelf(),
    )

    class WmHoldsShelfTwice(
        val plain: WmShelf = WmShelf(),
        @field:JsonIgnoreProperties(value = ["seen"], allowGetters = true) val trimmed: WmShelf = WmShelf(),
    )

    class WmHoldsShelfContainers(
        @field:JsonIgnoreProperties(value = ["seen"], allowGetters = true) val list: List<WmShelf> = emptyList(),
        @field:JsonIgnoreProperties(
            value = ["seen"],
            allowGetters = true
        ) val maybe: Optional<WmShelf> = Optional.empty(),
        @field:JsonIncludeProperties("label") val included: WmShelf = WmShelf(),
    )

    class WmHoldsJavaRecord(
        @field:JsonIgnoreProperties(value = ["code"], allowGetters = true) val item: JavaNullsRecord.Item,
    )

    @Test
    fun `WrittenModel reads held values through the holder's contextual deserializer (#9195)`() {
        val model = WrittenModel.of(WmHoldsShelfAllowGetters::class.java)
        val shelf = model.objectOf(model.objectOf(model.root)!!.property("shelf")!!.node)!!
        shelf.property("label")!!.let {
            it.written.assert().isTrue()
            it.read.assert().isEqualTo(WrittenNode.Read.CREATOR)
        }
        shelf.property("seen")!!.let {
            it.written.assert().isTrue()
            it.read.assert().isNull()
        }
        shelf.holderReadIgnored.assert().containsExactly("seen")
        shelf.holderWriteIgnored.assert().isEmpty()

        // Same class held plain and with allowGetters = true shares its serializer but gets two distinct objects.
        val twice = WrittenModel.of(WmHoldsShelfTwice::class.java)
        val twiceRoot = twice.objectOf(twice.root)!!
        twice.objectOf(twiceRoot.property("plain")!!.node)!!.property("seen")!!.read.assert()
            .isEqualTo(WrittenNode.Read.SETTER)
        twice.objectOf(twiceRoot.property("trimmed")!!.node)!!.property("seen")!!.read.assert().isNull()
        twice.objects.filter { it.type.rawClass == WmShelf::class.java }.assert().hasSize(2)

        // Contextual reading applies through containers, references, and @JsonIncludeProperties too.
        val containers = WrittenModel.of(WmHoldsShelfContainers::class.java)
        val cRoot = containers.objectOf(containers.root)!!
        val listElem = containers.objectOf((cRoot.property("list")!!.node as WrittenNode.Array).element)!!
        listElem.property("seen")!!.read.assert().isNull()
        val refElem = containers.objectOf((cRoot.property("maybe")!!.node as WrittenNode.Reference).content)!!
        refElem.property("seen")!!.read.assert().isNull()
        val included = containers.objectOf(cRoot.property("included")!!.node)!!
        included.property("seen").assert().isNull()
        included.holderIncluded.assert().containsExactly("label")

        // For a Java record, contextual @JsonIgnoreProperties drops the record's creator parameter on read too.
        val recordModel = WrittenModel.of(WmHoldsJavaRecord::class.java)
        val item = recordModel.objectOf(recordModel.objectOf(recordModel.root)!!.property("item")!!.node)!!
        item.property("code")!!.let {
            it.written.assert().isTrue()
            it.read.assert().isNull()
        }
    }

    /** Each property of [type]'s root object: written or read, its internal name, how it is read, its shapes. */
    private fun props(type: Class<*>): Map<String, String> = WrittenModel.of(type).let { model ->
        model.objectOf(model.root)!!.properties.associate {
            it.name to "${if (it.written) "written" else "read"} ${it.internalName} ${it.read} ${it.shapes.sorted()}"
        }
    }
}
