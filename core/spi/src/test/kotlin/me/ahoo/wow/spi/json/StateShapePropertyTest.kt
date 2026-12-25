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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.databind.util.StdConverter
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Optional

/** What a property's own annotations tell [StateJson.shape] of its value: subtypes and a type id, or a serializer. */
class StateShapePropertyTest {
    /** Says nothing of its subtypes itself. */
    interface Bare
    class Small(val a: Int) : Bare
    class Large(val b: Int) : Bare

    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k")
    @JsonSubTypes(JsonSubTypes.Type(Small::class, name = "small"), JsonSubTypes.Type(Large::class, name = "large"))
    annotation class Sized

    class OnValue(
        @get:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k")
        @get:JsonSubTypes(
            JsonSubTypes.Type(Small::class, name = "small"),
            JsonSubTypes.Type(Large::class, name = "large"),
        )
        val held: Bare,
    )

    class OnParameter(@param:Sized val held: Bare)
    class OnList(@field:Sized val held: List<Bare>)
    class OnMap(@field:Sized val held: Map<String, Bare>)
    class OnArray(@field:Sized val held: Array<Bare>)
    class OnOptional(@field:Sized val held: Optional<Bare>)
    class OnNestedList(@field:Sized val held: List<List<Bare>>)
    class OnAny(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k", defaultImpl = Small::class)
        val held: Any,
    )

    class OnAnyVoidDefault(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k", defaultImpl = Void::class)
        val held: Any?,
    )

    class Outside(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXTERNAL_PROPERTY, property = "k")
        @field:JsonSubTypes(JsonSubTypes.Type(Small::class, name = "small"))
        val held: Bare,
    )

    @Test
    fun `a property's type id and subtypes are its value's, or its content's one level down`() {
        val sized = "oneOf(PROPERTY k;large:{b:int},small:{a:int})"
        shapes(
            OnValue::class.java to "{held:$sized}",
            OnParameter::class.java to "{held:$sized}",
            OnList::class.java to "{held:java.util.List<$sized>}",
            OnMap::class.java to "{held:java.util.Map<java.lang.String,$sized>}",
            OnArray::class.java to "{held:$sized[]}",
            OnOptional::class.java to "{held:java.util.Optional<$sized>}",
            // Jackson writes the inner lists with an id, and their elements as they are.
            OnNestedList::class.java to "{held:java.util.List<java.util.List<{}>>}",
            OnAny::class.java to "{held:oneOf(PROPERTY k;*$SMALL:{a:int})}",
            OnAnyVoidDefault::class.java to "{held:java.lang.Object}",
            Outside::class.java to "{held:oneOf(EXTERNAL_PROPERTY k;small:{a:int})}",
        )
    }

    /** Polymorphic wherever it is held. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Typed {
        @JsonTypeName("one")
        class One(val x: Int) : Typed

        @JsonTypeName("two")
        class Two(val y: Int) : Typed
    }

    class Untagged(@field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE) val held: Typed)
    class Added(@field:JsonSubTypes(JsonSubTypes.Type(Typed.One::class, name = "ignored")) val held: Typed)
    class Beside(val held: Map<Typed, Int>, val again: Typed)

    class Scalar(@field:JsonSubTypes(JsonSubTypes.Type(ZoneOffset::class)) val held: ZoneId)

    @JsonAppend(attrs = [JsonAppend.Attr("extra")])
    class Appended(val held: Typed)

    @Test
    fun `a type's own type id and subtypes hold where the property declares none`() {
        val typed = "oneOf(PROPERTY type;one:{x:int},two:{y:int})"
        shapes(
            Untagged::class.java to "{held:oneOf({x:int},{y:int})}",
            // Jackson takes the names a property lists only with a type id of the property's own.
            Added::class.java to "{held:$typed}",
            // Jackson writes a map's key as a name, without a type id.
            Beside::class.java to "{again:$typed,held:java.util.Map<{},java.lang.Integer>}",
            // Without a type id, an abstract type that the mapper writes as a string is that alone.
            Scalar::class.java to "{held:java.time.ZoneId}",
            Appended::class.java to "{extra:java.lang.Object,held:$typed}",
        )
    }

    class AsText : StdConverter<Typed, String>() {
        override fun convert(value: Typed): String = value.toString()
    }

    class Serialized(@get:JsonSerialize(using = ToStringSerializer::class) val held: Typed)
    class Converted(@get:JsonSerialize(converter = AsText::class) val held: Typed)
    class SerializedMap(@get:JsonSerialize(using = ToStringSerializer::class) val held: Map<Typed, List<Typed>>)
    class SerializedContent(@get:JsonSerialize(contentUsing = ToStringSerializer::class) val held: List<Typed>)
    class ConvertedContent(@get:JsonSerialize(contentConverter = AsText::class) val held: Map<Typed, Typed>)

    @Test
    fun `a value the property writes by a serializer of its own is its declared type`() = shapes(
        Serialized::class.java to "{held:{}}",
        Converted::class.java to "{held:{}}",
        SerializedMap::class.java to "{held:java.util.Map<{},java.util.List<{}>>}",
        SerializedContent::class.java to "{held:java.util.List<{}>}",
        ConvertedContent::class.java to "{held:java.util.Map<{},{}>}",
    )

    @JvmInline
    value class Tender(val payment: Typed)

    @JvmInline
    value class Perhaps(val payment: Typed?)

    @JvmInline
    value class Wrapped(val tender: Tender)

    @JvmInline
    value class Several(val payments: List<Typed>)

    class HoldsTender(val held: Tender)
    class HoldsNullable(val held: Tender?)
    class HoldsPerhaps(val held: Perhaps)
    class HoldsWrapped(val held: Wrapped)
    class HoldsSeveral(val held: Several)
    class HoldsMany(val list: List<Tender>, val map: Map<String, Tender>)

    class TenderAsText : StdConverter<Tender, String>() {
        override fun convert(value: Tender): String = value.toString()
    }

    class SerializedTender(@get:JsonSerialize(using = ToStringSerializer::class) val held: Tender)
    class ConvertedTender(@get:JsonSerialize(converter = TenderAsText::class) val held: Tender)

    /** The getter returns the value within, and the Kotlin module boxes it again by a converter of its own. */
    @Test
    fun `a value class over a polymorphic value is that value`() {
        val typed = "oneOf(PROPERTY type;one:{x:int},two:{y:int})"
        shapes(
            HoldsTender::class.java to "{held:$typed}",
            HoldsNullable::class.java to "{held:$typed}",
            HoldsPerhaps::class.java to "{held:$typed}",
            HoldsWrapped::class.java to "{held:$typed}",
            HoldsSeveral::class.java to "{held:java.util.List<$typed>}",
            // Boxed in a container, it is written with its type id and its subtype's fields, as below, but described
            // as the type it is declared as, whose subtypes the shape does not tell.
            HoldsMany::class.java to "{list:java.util.List<{}>,map:java.util.Map<java.lang.String,{}>}",
            SerializedTender::class.java to "{held:{}}",
            // Jackson takes the Kotlin module's converter before the one a property names: the type id is written.
            ConvertedTender::class.java to "{held:$typed}",
        )
        StateJson.mapper.writeValueAsString(HoldsTender(Tender(Typed.One(1)))).assert().contains(""""type":"one"""")
        StateJson.mapper.writeValueAsString(ConvertedTender(Tender(Typed.One(1)))).assert()
            .contains(""""type":"one"""")
        StateJson.mapper.writeValueAsString(HoldsMany(listOf(Tender(Typed.One(1))), emptyMap())).assert()
            .isEqualTo("""{"list":[{"type":"one","x":1}],"map":{}}""")
    }

    class Point(val x: Int)

    @JvmInline
    value class Code(val text: String)

    @JvmInline
    value class Count(val number: Int)

    @JvmInline
    value class At(val point: Point)

    class HoldsPlain(val at: At, val atOrNull: At?, val code: Code, val count: Count, val countOrNull: Count?)
    class HoldsPlains(val ats: List<At>, val codes: Map<String, Code>)

    @Test
    fun `a value class over any other value is described as before`() = shapes(
        HoldsPlain::class.java to
            "{at:{x:int},atOrNull:{x:int},code:java.lang.String,count:int,countOrNull:${Count::class.java.name}}",
        HoldsPlains::class.java to
            "{ats:java.util.List<{x:int}>,codes:java.util.Map<java.lang.String,${Code::class.java.name}>}",
    )

    /** Says nothing of its subtypes itself, and holds its own type. */
    interface Part

    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k")
    @JsonSubTypes(JsonSubTypes.Type(Joint::class, name = "joint"))
    annotation class JointsOnly

    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k")
    @JsonSubTypes(JsonSubTypes.Type(Joint::class, name = "joint"), JsonSubTypes.Type(Bolt::class, name = "bolt"))
    annotation class AllParts

    class Joint(@field:AllParts val parts: List<Part>) : Part
    class Bolt(val size: Int) : Part
    class Machine(@field:JointsOnly val parts: List<Part>)

    class Tree(val children: List<Tree>)
    class Grove(val trees: List<Tree>)
    class SerializedGrove(@get:JsonSerialize(contentUsing = ToStringSerializer::class) val trees: List<Tree>)

    @Test
    fun `a container met within itself is a level up only where its content has the same subtypes`() = shapes(
        // The outer list holds no bolt, so a level up would not tell a bolt's fields.
        Machine::class.java to "{parts:java.util.List<oneOf(PROPERTY k;joint:{parts:" +
            "java.util.List<oneOf(PROPERTY k;bolt:{size:int},joint:^3)>})>}",
        // Of content that is no polymorphic value, a property's annotations tell nothing.
        Grove::class.java to "{trees:java.util.List<{children:^2}>}",
        SerializedGrove::class.java to "{trees:java.util.List<{children:^2}>}",
    )

    private fun shapes(vararg expected: Pair<Class<*>, String>) =
        expected.forEach { (type, shape) -> StateJson.shape(type).assert().isEqualTo(shape) }

    private companion object {
        /** The id Jackson gives a class nothing names: its own name without the package. */
        const val SMALL = "StateShapePropertyTest\$Small"
    }
}
