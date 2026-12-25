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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.DatabindContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.annotation.JsonTypeIdResolver
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsontype.impl.TypeIdResolverBase
import tools.jackson.databind.ser.std.StdSerializer
import tools.jackson.databind.util.StdConverter
import java.time.ZoneId

/**
 * How [StateJson.shape] describes a value that may be written as another class than its declared one (#10489). The
 * texts are pinned: another text for the same classes discards every snapshot of such a state, so within 10.x none may
 * change.
 */
class StateShapePolymorphicTest {
    object Release {
        class Order(val payment: Payment)

        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
        @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"), JsonSubTypes.Type(Cash::class, name = "cash"))
        interface Payment
        class Card(val number: String) : Payment
        class Cash(val currency: Currency) : Payment
        enum class Currency { EUR, USD }
    }

    /** The same JSON of classes named, placed and listed otherwise. */
    object Moved {
        class Purchase(val payment: Means)

        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
        @JsonSubTypes(JsonSubTypes.Type(Coins::class, name = "cash"), JsonSubTypes.Type(Plastic::class, name = "card"))
        interface Means
        class Plastic(val number: String) : Means
        class Coins(val currency: Money) : Means
        enum class Money { USD, EUR }
    }

    object FieldAdded {
        class Order(val payment: Payment)

        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
        @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"), JsonSubTypes.Type(Cash::class, name = "cash"))
        interface Payment
        class Card(val number: String, val coupon: String?) : Payment
        class Cash(val currency: Release.Currency) : Payment
    }

    object ConstantAdded {
        class Order(val payment: Payment)

        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
        @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"), JsonSubTypes.Type(Cash::class, name = "cash"))
        interface Payment
        class Card(val number: String) : Payment
        class Cash(val currency: Currency) : Payment
        enum class Currency { EUR, USD, CNY }
    }

    /** [Voucher] has the fields of [Card]. */
    object SubtypeAdded {
        class Order(val payment: Payment)

        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
        @JsonSubTypes(
            JsonSubTypes.Type(Card::class, name = "card"),
            JsonSubTypes.Type(Cash::class, name = "cash"),
            JsonSubTypes.Type(Voucher::class, name = "voucher"),
        )
        interface Payment
        class Card(val number: String) : Payment
        class Cash(val currency: Release.Currency) : Payment
        class Voucher(val number: String) : Payment
    }

    @Test
    fun `a polymorphic value is its subtypes, by type id, whatever their classes' names and order`() {
        val shape = "{payment:oneOf(PROPERTY type;card:{number:java.lang.String},cash:{currency:enum(EUR,USD)})}"
        StateJson.shape(Release.Order::class.java).assert().isEqualTo(shape)
        StateJson.shape(Moved.Purchase::class.java).assert().isEqualTo(shape)
        StateJson.fingerprint(Release.Order::class.java).assert().isEqualTo("55187c6e582dd30d")
    }

    @Test
    fun `a field, a constant or a subtype added behind a polymorphic value changes the fingerprint`() {
        val orders = listOf(
            Release.Order::class.java,
            FieldAdded.Order::class.java,
            ConstantAdded.Order::class.java,
            SubtypeAdded.Order::class.java,
        )
        orders.map { StateJson.fingerprint(it) }.distinct().assert().hasSize(orders.size)
        StateJson.shape(SubtypeAdded.Order::class.java).assert().isEqualTo(
            "{payment:oneOf(PROPERTY type;card:{number:java.lang.String},cash:{currency:enum(EUR,USD)}," +
                "voucher:{number:java.lang.String})}",
        )
    }

    // Where the type id is written, and how it names a class.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(ByKind.One::class, name = "one"))
    interface ByKind {
        class One(val kind: String, val type: String) : ByKind
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type")
    @JsonSubTypes(JsonSubTypes.Type(ByType.One::class, name = "one"))
    interface ByType {
        class One(val kind: String, val type: String) : ByType
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY)
    @JsonSubTypes(JsonSubTypes.Type(ByDefaultExisting.One::class, name = "one"))
    interface ByDefaultExisting {
        class One(@get:JsonProperty("@type") val type: String) : ByDefaultExisting
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(JsonSubTypes.Type(InObject.One::class, name = "one"))
    interface InObject {
        class One(val x: Int) : InObject
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @JsonSubTypes(JsonSubTypes.Type(InArray.One::class, name = "one"))
    interface InArray {
        class One(val x: Int) : InArray
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
    @JsonSubTypes(JsonSubTypes.Type(ByClass.One::class))
    interface ByClass {
        class One(val x: Int) : ByClass
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.MINIMAL_CLASS)
    @JsonSubTypes(JsonSubTypes.Type(ByMinimalClass.One::class))
    interface ByMinimalClass {
        class One(val x: Int) : ByMinimalClass
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME)
    @JsonSubTypes(JsonSubTypes.Type(BySimpleName.One::class))
    interface BySimpleName {
        class One(val x: Int) : BySimpleName
    }

    @Test
    fun `the shape says where the type id is written`() = shapes(
        // Which of the bean's own properties the reader takes the subtype from is not told by the properties.
        ByKind::class.java to "oneOf(EXISTING_PROPERTY kind;one:{kind:java.lang.String,type:java.lang.String})",
        ByType::class.java to "oneOf(EXISTING_PROPERTY type;one:{kind:java.lang.String,type:java.lang.String})",
        ByDefaultExisting::class.java to "oneOf(EXISTING_PROPERTY @type;one:{@type:java.lang.String})",
        InObject::class.java to "oneOf(WRAPPER_OBJECT;one:{x:int})",
        InArray::class.java to "oneOf(WRAPPER_ARRAY;one:{x:int})",
        ByClass::class.java to "oneOf(PROPERTY @class;${ByClass.One::class.java.name}:{x:int})",
        ByMinimalClass::class.java to
            "oneOf(PROPERTY @c;.StateShapePolymorphicTest\$ByMinimalClass\$One:{x:int})",
        BySimpleName::class.java to "oneOf(PROPERTY @type;One:{x:int})",
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type", defaultImpl = MarkedDefault.Fallback::class)
    @JsonSubTypes(
        JsonSubTypes.Type(MarkedDefault.Fallback::class, name = "x"),
        JsonSubTypes.Type(MarkedDefault.Other::class, name = "y"),
    )
    interface MarkedDefault {
        class Fallback(val a: Int) : MarkedDefault
        class Other(val a: Int) : MarkedDefault
    }

    /** No default: one of its ids begins as the mark of one does. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes(
        JsonSubTypes.Type(MarkedName.Starred::class, name = "*x"),
        JsonSubTypes.Type(MarkedName.Other::class, name = "y"),
    )
    interface MarkedName {
        class Starred(val a: Int) : MarkedName
        class Other(val a: Int) : MarkedName
    }

    /** One id that would read as the ids of two alternatives, `x` and `y`. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes(JsonSubTypes.Type(JoinedName.Other::class, name = "x:{a:int},y"))
    interface JoinedName {
        class Other(val a: Int) : JoinedName
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "a;b\\c")
    @JsonSubTypes(JsonSubTypes.Type(Punctuated.One::class, name = "a-b.c_d*e/f"))
    interface Punctuated {
        class One(val x: Int) : Punctuated
    }

    @Test
    fun `a delimiter within a type id or its property's name is told from the text's own`() = shapes(
        MarkedDefault::class.java to "oneOf(PROPERTY type;*x:{a:int},y:{a:int})",
        MarkedName::class.java to """oneOf(PROPERTY type;\*x:{a:int},y:{a:int})""",
        JoinedName::class.java to """oneOf(PROPERTY type;x\:{a\:int}\,y:{a:int})""",
        Punctuated::class.java to """oneOf(PROPERTY a\;b\\c;a-b.c_d*e/f:{x:int})""",
    )

    // Which classes a value is written as.

    /** Sealed types list no subtypes: a sealed one between is none, an object has no property. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Animal {
        sealed class Bird : Animal

        @JsonTypeName("sparrow")
        class Sparrow(val wingspan: Int) : Bird()

        @JsonTypeName("dog")
        class Dog(val name: String) : Animal

        @JsonTypeName("none")
        data object None : Animal

        @JsonTypeName("tag")
        class Tag(@get:JsonValue val text: String) : Animal
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type", defaultImpl = Unknown::class)
    @JsonSubTypes(JsonSubTypes.Type(Known::class, name = "known"))
    interface Defaulted
    class Known(val x: Int) : Defaulted

    @JsonTypeName("unknown")
    class Unknown(val raw: String) : Defaulted

    /** Nothing is written as the default, which is abstract: it is no alternative, and marks none. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type", defaultImpl = AbstractDefault.Base::class)
    @JsonSubTypes(JsonSubTypes.Type(AbstractDefault.One::class, name = "one"))
    interface AbstractDefault {
        abstract class Base : AbstractDefault
        class One(val x: Int) : Base()
    }

    /** An id only a value tells: asking for a class alone fails. */
    class ValueIds : TypeIdResolverBase() {
        override fun idFromValue(ctxt: DatabindContext, value: Any): String = value.javaClass.simpleName
        override fun idFromValueAndType(ctxt: DatabindContext, value: Any?, type: Class<*>): String =
            idFromValue(ctxt, requireNotNull(value))
        override fun getMechanism(): JsonTypeInfo.Id = JsonTypeInfo.Id.CUSTOM
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.CUSTOM, property = "type")
    @JsonTypeIdResolver(ValueIds::class)
    @JsonSubTypes(JsonSubTypes.Type(Custom.One::class), JsonSubTypes.Type(Custom.Same::class))
    interface Custom {
        class One(val x: Int) : Custom
        class Same(val x: Int) : Custom
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.DEDUCTION)
    @JsonSubTypes(JsonSubTypes.Type(Deduced.ByName::class), JsonSubTypes.Type(Deduced.ByCode::class))
    interface Deduced {
        class ByName(val name: String) : Deduced
        class ByCode(val code: Int) : Deduced
    }

    sealed interface Untyped {
        class Wide(val width: Int) : Untyped
        class High(val height: Int) : Untyped
    }

    @Test
    fun `the shape names the concrete classes Jackson knows, by an id where one is written`() = shapes(
        Animal::class.java to "oneOf(PROPERTY type;dog:{name:java.lang.String},none:{}," +
            "sparrow:{wingspan:int},tag:${Animal.Tag::class.java.name})",
        JavaTransport::class.java to "oneOf(PROPERTY type;bike:enum(CARGO,CITY),letter:{stamp:java.lang.String}," +
            "van:{seats:int})",
        // Written and read back whole, though nothing but the default names it.
        Defaulted::class.java to "oneOf(PROPERTY type;known:{x:int},*unknown:{raw:java.lang.String})",
        AbstractDefault::class.java to "oneOf(PROPERTY type;one:{x:int})",
        Custom::class.java to "oneOf(PROPERTY type;{x:int},{x:int})",
        Deduced::class.java to "oneOf({code:int},{name:java.lang.String})",
        Untyped::class.java to "oneOf({height:int},{width:int})",
    )

    // Values within values.

    /** An open class that lists itself, and holds its own type. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Node::class, name = "node"), JsonSubTypes.Type(Labeled::class, name = "labeled"))
    open class Node(val parent: Node?)
    class Labeled(parent: Node?, val label: String) : Node(parent)

    class Plan(val step: Step)

    /** A polymorphic value is one level of `^n`. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Step {
        @JsonTypeName("sub")
        class Sub(val plan: Plan, val next: Sub?) : Step
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k")
    sealed interface Left {
        val rights: List<Right>

        @JsonTypeName("a")
        class A(override val rights: List<Right>) : Left

        @JsonTypeName("b")
        class B(override val rights: List<Right>, val others: List<Other>) : Left
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k")
    sealed interface Right {
        @JsonTypeName("c")
        class C(val left: Left, val other: Other) : Right

        @JsonTypeName("d")
        class D(val left: Left, val right: Right) : Right
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k")
    sealed interface Other {
        @JsonTypeName("e")
        class E(val left: Left, val right: Right, val other: Other) : Other
    }

    class Forest(val left: Left, val right: Right, val other: Other)

    /** Without ids: each alternative counts from where the value began, whichever comes first. */
    sealed interface Loose {
        class Leaf(val size: Int) : Loose
        class Branch(val at: Left, val loose: Loose) : Loose
        class Twig(val at: Other) : Loose
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Box<T> {
        @JsonTypeName("plain")
        class Plain<T>(val value: T) : Box<T>

        @JsonTypeName("tagged")
        class Tagged<T>(val value: List<T>, val tag: String) : Box<T>
    }

    class Shelf(val count: Box<Int>, val label: Box<String>, val spare: Box<Int>?)

    @Test
    fun `a polymorphic value met again is its number`() = shapes(
        Node::class.java to
            "oneOf(PROPERTY kind;labeled:{label:java.lang.String,parent:#1},node:{parent:#1})",
        Plan::class.java to "{step:oneOf(PROPERTY kind;sub:{next:oneOf(PROPERTY kind;sub:^2),plan:^3})}",
        // Each family once, however they hold each other.
        Forest::class.java to "{left:oneOf(PROPERTY k;" +
            "a:{rights:java.util.List<oneOf(PROPERTY k;" +
            "c:{left:#1,other:oneOf(PROPERTY k;e:{left:#1,other:#3,right:#2})},d:{left:#1,right:#2})>}," +
            "b:{others:java.util.List<#3>,rights:java.util.List<#2>}),other:#3,right:#2}",
        // Types that differ by an argument are two.
        Shelf::class.java to "{count:oneOf(PROPERTY kind;plain:{value:java.lang.Integer}," +
            "tagged:{tag:java.lang.String,value:java.util.List<java.lang.Integer>})," +
            "label:oneOf(PROPERTY kind;plain:{value:java.lang.String}," +
            "tagged:{tag:java.lang.String,value:java.util.List<java.lang.String>}),spare:#1}",
    )

    @Test
    fun `alternatives without ids are described each on its own`() {
        val shape = StateJson.shape(Loose::class.java)
        shape.assert().startsWith("oneOf({at:oneOf(PROPERTY k;").endsWith(",{size:int})").contains("loose:#1")
        // `Left` holds `Other`, and is described within each alternative that does.
        shape.split("b:{others:").assert().hasSize(3)
    }

    sealed interface Loosest {
        class Holding(val at: Animal) : Loosest
        class Leading(val by: Animal) : Loosest
    }

    /** [loose] comes first and holds an [Animal] in each of its alternatives. */
    class LooseFirst(val loose: Loosest, val then: Animal, val thenAgain: Animal)

    /** Two alternatives of one id, each of which holds a [Coin]. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes(
        JsonSubTypes.Type(SameId.One::class, name = "same"),
        JsonSubTypes.Type(SameId.Two::class, name = "same"),
    )
    interface SameId {
        class One(val coin: Coin, val x: Int) : SameId
        class Two(val coin: Coin, val a: Int) : SameId
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Coin {
        @JsonTypeName("cent")
        class Cent(val count: Int) : Coin
    }

    @Test
    fun `no number counts from within alternatives that no id tells apart`() {
        val animal = "oneOf(PROPERTY type;dog:{name:java.lang.String},none:{}," +
            "sparrow:{wingspan:int},tag:${Animal.Tag::class.java.name})"
        val coin = "oneOf(PROPERTY kind;cent:{count:int})"
        shapes(
            // `then` is described in full, as the second value begun, though each alternative before it held an animal.
            LooseFirst::class.java to "{loose:oneOf({at:$animal},{by:$animal}),then:$animal,thenAgain:#2}",
            SameId::class.java to "oneOf(PROPERTY type;same:{a:int,coin:$coin},same:{coin:$coin,x:int})",
        )
    }

    // What is no polymorphic value: described as before #10489.

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    interface Unlisted {
        val amount: Int
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    open class OpenUnlisted(val amount: Int)

    @JsonSubTypes(JsonSubTypes.Type(Listing.Listed::class))
    open class Listing(val amount: Int) {
        class Listed(amount: Int, val extra: Int) : Listing(amount)
    }

    sealed interface Text {
        @get:JsonValue
        val text: String

        class Short(override val text: String) : Text
        class Long(override val text: String) : Text
    }

    /** Whatever it is, one object of another class is written for it: by a converter, a serializer or `@JsonValue`. */
    @JsonSerialize(converter = AsWritten::class)
    sealed interface Converted {
        class One(val x: Int) : Converted
        class Two(val y: Int) : Converted
    }

    @JsonSerialize(using = WrittenSerializer::class)
    sealed interface Serialized {
        class One(val x: Int) : Serialized
        class Two(val y: Int) : Serialized
    }

    sealed interface Valued {
        @get:JsonValue
        val written: Written

        class One(override val written: Written) : Valued
        class Two(override val written: Written) : Valued
    }

    class Written(val text: String)
    class AsWritten : StdConverter<Converted, Written>() {
        override fun convert(value: Converted): Written = Written(value.toString())
    }

    class WrittenSerializer : StdSerializer<Serialized>(Serialized::class.java) {
        override fun serialize(value: Serialized, gen: JsonGenerator, provider: SerializationContext) {
            gen.writePOJO(Written(value.toString()))
        }

        override fun acceptJsonFormatVisitor(visitor: JsonFormatVisitorWrapper, typeHint: JavaType) = visitor.context
            .findValueSerializer(Written::class.java).acceptJsonFormatVisitor(visitor, typeHint)
    }

    class Lines : ArrayList<Animal>()

    @Test
    fun `a concrete class with a type id of its own or from a supertype carries that id`() = shapes(
        // A final class, its type id inherited from its supertype (#11249).
        Animal.Dog::class.java to "oneOf(PROPERTY type;dog:{name:java.lang.String})",
        // An open class with a type id of its own, unlisted: Jackson still writes its default id.
        OpenUnlisted::class.java to
            "oneOf(PROPERTY kind;${OpenUnlisted::class.java.name.substringAfterLast('.')}:{amount:int})",
        // An enum subtype of a polymorphic supertype.
        JavaTransport.Bike::class.java to "oneOf(PROPERTY type;bike:enum(CARGO,CITY))",
    )

    @Test
    fun `a value written as its declared type alone is described as that type`() = shapes(
        // Nothing lists what a value is written as: the build refuses such a type.
        Unlisted::class.java to "{amount:int}",
        // Without a type id a value is read back as its declared class.
        Listing::class.java to "{amount:int}",
        // Written as a scalar.
        Text::class.java to Text::class.java.name,
        // Written as one object.
        Converted::class.java to "{text:java.lang.String}",
        Serialized::class.java to "{text:java.lang.String}",
        Valued::class.java to "{text:java.lang.String}",
        // Sealed, and the platform's.
        ZoneId::class.java to "java.time.ZoneId",
        // A container without type arguments still describes its element type (#11050).
        Lines::class.java to "${Lines::class.java.name}<oneOf(PROPERTY type;" +
            "dog:{name:java.lang.String},none:{},sparrow:{wingspan:int},tag:${Animal.Tag::class.java.name})>",
    )

    private fun shapes(vararg expected: Pair<Class<*>, String>) =
        expected.forEach { (type, shape) -> StateJson.shape(type).assert().isEqualTo(shape) }
}
