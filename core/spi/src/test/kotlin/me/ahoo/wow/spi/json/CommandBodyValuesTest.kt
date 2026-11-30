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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * The contract of [CommandBodyJson] (#7534) for a body's values: an unset value is written as what it holds, its
 * `null` or its default, so a nullable property whose default is not `null` keeps a `null` code gave it; a value class
 * is written as its value; a nested object, a list's elements and a polymorphic subtype are written by the same rule
 * as the body.
 */
class CommandBodyValuesTest {
    data class Nullable(val a: String, val note: String? = null)

    data class Defaulted(
        val a: String,
        val qty: Int = 1,
        val tags: List<String> = emptyList(),
        val urgent: Boolean = false,
    )

    data class NullOverDefault(val a: String, val note: String? = "n/a")

    data class TypeDefaults(val count: Int = 5, val flag: Boolean = true, val name: String = "x")

    @JvmInline
    value class Sku(val value: String)

    data class Skus(val a: String, val sku: Sku? = null, val main: Sku = Sku("m"))

    data class Line(val sku: String, val note: String? = null) {
        val label: String get() = "$sku:$note"
    }

    data class Lines(val a: String, val first: Line, val lines: List<Line>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"), JsonSubTypes.Type(Wallet::class, name = "wallet"))
    sealed interface Payment

    data class Card(val number: String, val cvv: String? = null) : Payment {
        val masked: String get() = "****" + number.takeLast(4)
    }

    data class Wallet(val id: String) : Payment

    data class Pay(val a: String, val payment: Payment)

    /** A sealed type whose type id is a property of each subtype, which each computes. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Circle::class), JsonSubTypes.Type(Square::class), JsonSubTypes.Type(Frame::class))
    sealed interface Shape {
        val kind: String
    }

    @JsonTypeName("circle")
    data class Circle(val radius: Int) : Shape {
        override val kind: String get() = "circle"
    }

    @JsonTypeName("square")
    data class Square(val side: Int) : Shape {
        override val kind: String get() = "square"
    }

    /** A shape that reaches [Shape] twice: directly, and through [Framed]. */
    interface Framed : Shape

    @JsonTypeName("frame")
    data class Frame(val width: Int) : Shape, Framed {
        override val kind: String get() = "frame"
    }

    /** A sealed type whose type id is a computed property under the default name of its id, `@type`. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY)
    @JsonSubTypes(JsonSubTypes.Type(Dot::class))
    sealed interface Mark {
        @get:JsonProperty("@type")
        val type: String
    }

    @JsonTypeName("dot")
    data class Dot(val size: Int) : Mark {
        override val type: String get() = "dot"
    }

    data class Marked(val a: String, val mark: Mark)

    data class Draw(val a: String, val shape: Shape)

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a body is written as its class reads it and reads back equal`(row: BodyRow) = assertCarries(row)

    companion object {
        @JvmStatic
        fun rows(): List<BodyRow> = listOf(
            BodyRow("a nullable property left unset", Nullable("a"), """{"a":"a","note":null}"""),
            BodyRow("a nullable property set", Nullable("a", "gift"), """{"a":"a","note":"gift"}"""),
            BodyRow(
                "defaulted properties left unset",
                Defaulted("a"),
                """{"a":"a","qty":1,"tags":[],"urgent":false}""",
            ),
            BodyRow(
                "a nullable property whose default is not null, given null",
                NullOverDefault("a", null),
                """{"a":"a","note":null}""",
            ),
            BodyRow(
                "a number, a boolean and a string given their types' defaults over other defaults",
                TypeDefaults(0, false, ""),
                """{"count":0,"flag":false,"name":""}""",
            ),
            BodyRow("value classes left unset", Skus("a"), """{"a":"a","sku":null,"main":"m"}"""),
            BodyRow("value classes set", Skus("a", Sku("s-1"), Sku("m-2")), """{"a":"a","sku":"s-1","main":"m-2"}"""),
            BodyRow(
                "a nested object and a list's elements, each with a computed getter",
                Lines("a", Line("s-1"), listOf(Line("s-2", "two"))),
                """{"a":"a","first":{"sku":"s-1","note":null},"lines":[{"sku":"s-2","note":"two"}]}""",
            ),
            BodyRow(
                "a polymorphic value whose subtype has a computed getter",
                Pay("a", Card("4111")),
                """{"a":"a","payment":{"kind":"card","number":"4111","cvv":null}}""",
            ),
            BodyRow(
                "a polymorphic value of another subtype",
                Pay("a", Wallet("w-1")),
                """{"a":"a","payment":{"kind":"wallet","id":"w-1"}}""",
            ),
            BodyRow(
                "a polymorphic value whose type id is a computed property it reads as its type",
                Draw("a", Circle(2)),
                """{"a":"a","shape":{"kind":"circle","radius":2}}""",
            ),
            BodyRow(
                "a polymorphic value whose subtype reaches its sealed type twice",
                Draw("a", Frame(3)),
                """{"a":"a","shape":{"kind":"frame","width":3}}""",
            ),
            BodyRow(
                "a polymorphic value whose computed type id has the id's default name",
                Marked("a", Dot(1)),
                """{"a":"a","mark":{"@type":"dot","size":1}}""",
            ),
        )
    }
}
