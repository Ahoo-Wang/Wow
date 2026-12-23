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

package me.ahoo.wow.kernel

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize

/**
 * What a node makes of a snapshot computed without the `discount` of a class, by how it reads the event now: it goes on
 * from the snapshot only when it reads the event into that class, and the class leaves the field out.
 */
class ReadFieldsTest {
    data class Money(val amount: Int)

    @JsonIgnoreProperties("discount")
    data class Forgetting(val amount: Int)

    @JsonIgnoreProperties("discount")
    data class ForgettingItsOwn(val amount: Int, val discount: Int = 0)

    data class Ignoring(val amount: Int) {
        @JsonIgnore
        var discount: Int = 0
    }

    data class InList(val lines: List<Money>)
    data class InMap(val lines: Map<String, Money>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"))
    interface Payment
    data class Card(val number: String) : Payment
    data class InSubtype(val by: List<Payment>)

    interface Contact
    data class Mail(val address: String) : Contact
    data class InListedSubtype(
        @param:JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
        @param:JsonSubTypes(JsonSubTypes.Type(Mail::class, name = "mail"))
        val by: Contact,
    )

    class InRest(val amount: Int) {
        @field:JsonAnySetter
        val rest: MutableMap<String, Money> = LinkedHashMap()
    }

    data class Totals(val sum: Money)
    data class InUnwrapped(@field:JsonUnwrapped val totals: Totals)

    data class Knowing(val amount: Int, val discount: Int = 0)
    data class Renaming(val amount: Int, @param:JsonAlias("discount") val rebate: Int = 0)

    @JsonFormat(with = [JsonFormat.Feature.ACCEPT_CASE_INSENSITIVE_PROPERTIES])
    data class InAnyCase(val amount: Int, @param:JsonProperty("Discount") val rebate: Int = 0)

    data class Reductions(val discount: Int = 0)
    data class Unwrapping(val amount: Int, @field:JsonUnwrapped val reductions: Reductions)

    class TakingAny(val amount: Int) {
        @field:JsonAnySetter
        val rest: MutableMap<String, Any> = LinkedHashMap()
    }

    class Delegating private constructor(val amount: Int) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(read: Knowing): Delegating = Delegating(read.amount - read.discount)
        }
    }

    @JsonDeserialize(using = OwnReader::class)
    data class ReadByItself(val amount: Int)
    class OwnReader : ValueDeserializer<ReadByItself>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): ReadByItself {
            val tree: JsonNode = ctxt.readTree(p)
            return ReadByItself(tree["amount"].intValue() - tree["discount"].intValue())
        }
    }

    class Order

    /** How the node reads the event `OrderPlaced`: into [event], and whether it leaves out the discount of [owner]. */
    private class Reading(val event: Class<*>, val owner: Class<*>, val leavesOut: Boolean, val name: String = PLACED)

    @TestFactory
    fun `a node leaves a field out by the class it reads the event into`(): List<DynamicTest> =
        mapOf(
            "a class that does not know it" to Reading(Money::class.java, Money::class.java, true),
            "a class that gives it up by name" to Reading(Forgetting::class.java, Forgetting::class.java, true),
            "a class that has it and gives it up by name" to
                Reading(ForgettingItsOwn::class.java, ForgettingItsOwn::class.java, true),
            "a class that ignores its property" to Reading(Ignoring::class.java, Ignoring::class.java, true),
            "a class in a list" to Reading(InList::class.java, Money::class.java, true),
            "a class in a map" to Reading(InMap::class.java, Money::class.java, true),
            "a subtype" to Reading(InSubtype::class.java, Card::class.java, true),
            "a subtype its property lists" to Reading(InListedSubtype::class.java, Mail::class.java, true),
            "a class an any-setter takes" to Reading(InRest::class.java, Money::class.java, true),
            "a class in an unwrapped member" to Reading(InUnwrapped::class.java, Money::class.java, true),
            "an event renamed since" to
                Reading(Money::class.java, Money::class.java, true, name = "shop.order.OrderSubmitted"),
            "a class that reads it" to Reading(Knowing::class.java, Knowing::class.java, false),
            "a class that reads it by a former name" to Reading(Renaming::class.java, Renaming::class.java, false),
            "a class that reads it in any case" to Reading(InAnyCase::class.java, InAnyCase::class.java, false),
            "a class that reads it into an unwrapped member" to
                Reading(Unwrapping::class.java, Unwrapping::class.java, false),
            "a class that takes any field" to Reading(TakingAny::class.java, TakingAny::class.java, false),
            "a class read from another" to Reading(Delegating::class.java, Delegating::class.java, false),
            "a class with a reader of its own" to Reading(ReadByItself::class.java, ReadByItself::class.java, false),
            // It gives the field up, and the event is read into another class, which reads it.
            "a class the event is not read into" to Reading(Knowing::class.java, Forgetting::class.java, false),
        ).map { (kind, reading) ->
            dynamicTest(kind) {
                val model = aggregate<Order>("shop", "order") {
                    initial { Order() }
                    addEvolver(reading.event, reading.name, 1) { state, _ -> state }
                    if (reading.name != PLACED) addAlias(reading.event, PLACED)
                }
                val fields = LeftOutFields(StateJson.mapper)
                val name = LeftOutFields.nameOf("OrderPlaced", reading.owner, "discount")
                fields.leavesOut(model, name).assert().isEqualTo(reading.leavesOut)
                // Of an event there is none of, or a name that is none, nothing is known.
                fields.leavesOut(model, name.replace("OrderPlaced", "OrderGone")).assert().isFalse()
                fields.leavesOut(model, "*").assert().isFalse()
            }
        }

    /** Nothing in the class of the event shows what its value is read into. */
    data class Shown(@param:JsonDeserialize(`as` = Money::class) val sum: Any)

    @Test
    fun `a node that left the field out itself needs no class to show it`() {
        val (model, other) = listOf("order", "return").map { aggregate ->
            aggregate<Order>("shop", aggregate) {
                initial { Order() }
                addEvolver(Shown::class.java, "shop.$aggregate.OrderPlaced", 1) { state, _ -> state }
            }
        }
        val fields = LeftOutFields(StateJson.mapper)
        val name = LeftOutFields.nameOf("OrderPlaced", Money::class.java, "discount")
        fields.leavesOut(model, name).assert().isFalse()
        val read = fields.read(model, model.eventType(PLACED), """{"sum":{"amount":1,"discount":2}}""")
        (read as PartlyRead).leftOut.assert().containsExactly(name)
        fields.leavesOut(model, name).assert().isTrue()
        // The other aggregate's event is another one, whatever its name.
        fields.leavesOut(other, name).assert().isFalse()
    }

    private companion object {
        const val PLACED = "shop.order.OrderPlaced"
    }
}
