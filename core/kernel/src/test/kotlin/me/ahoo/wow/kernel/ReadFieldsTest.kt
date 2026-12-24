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
import tools.jackson.databind.DatabindContext
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonTypeIdResolver
import tools.jackson.databind.jsontype.impl.TypeIdResolverBase
import tools.jackson.databind.util.StdConverter
import java.io.Serializable
import java.time.Instant

/**
 * Whether a node goes on from a snapshot computed without a field `discount`: only when nothing it reads the event into
 * reads a field so called.
 */
class ReadFieldsTest {
    enum class Currency { EUR }

    @JvmInline
    value class Sku(val text: String)

    data class Money(val amount: Int)
    data class Knowing(val amount: Int, val discount: Int = 0)

    data class Plain(
        val at: Instant,
        val sku: Sku,
        val sum: Money?,
        val currency: Currency,
        val lines: List<List<Money>>,
    )

    @JsonIgnoreProperties("discount")
    data class GivingUp(val amount: Int, val discount: Int = 0)

    data class Ignoring(val amount: Int) {
        @JsonIgnore
        var discount: Int = 0
    }

    data class ReadOnly(val amount: Int) {
        @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        val discount: Int = 0
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"), JsonSubTypes.Type(Cash::class, name = "cash"))
    interface Payment
    data class Card(val number: String) : Payment
    data object Cash : Payment
    data class Paid(val by: List<Payment>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    @JsonSubTypes(JsonSubTypes.Type(Coupon::class, name = "coupon"))
    interface Reduction
    data class Coupon(val discount: Int) : Reduction
    data class Reduced(val by: List<Reduction>)

    interface Contact
    data class Voucher(val discount: Int) : Contact
    data class Listing(
        @param:JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
        @param:JsonSubTypes(JsonSubTypes.Type(Voucher::class, name = "voucher"))
        val by: Contact,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, defaultImpl = OtherWay::class)
    interface Way
    data class OtherWay(val discount: Int = 0) : Way

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "discount")
    @JsonSubTypes(JsonSubTypes.Type(Sale::class, name = "sale"))
    interface Kind
    data class Sale(val percent: Int) : Kind

    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
    interface Named

    data class Unwrapped(@field:JsonUnwrapped val sum: Money)
    data class Unwrapping(val amount: Int, @field:JsonUnwrapped val sum: Knowing)
    data class Renaming(val amount: Int, @param:JsonAlias("discount") val rebate: Int = 0)

    @JsonFormat(with = [JsonFormat.Feature.ACCEPT_CASE_INSENSITIVE_PROPERTIES])
    data class InAnyCase(val amount: Int, @param:JsonProperty("Discount") val rebate: Int = 0)

    /** One of its two values is read into a class that has the field by now. */
    data class TwoPlaces(val sum: Knowing, val total: Money)

    class TakingAny(val amount: Int) {
        @field:JsonAnySetter
        val rest: MutableMap<String, Any> = LinkedHashMap()
    }

    data class WithMap(val sums: Map<String, Int>)
    data class WithTree(val sum: JsonNode)
    data class Untyped(val sum: Any)

    class Delegating private constructor(val amount: Int) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(read: Knowing): Delegating = Delegating(read.amount - read.discount)
        }
    }

    class Reader : ValueDeserializer<Money>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Money {
            val tree: JsonNode = ctxt.readTree(p)
            return Money(tree["amount"].intValue() - tree["discount"].intValue())
        }
    }

    class Converter : StdConverter<Knowing, Money>() {
        override fun convert(value: Knowing): Money = Money(value.amount - value.discount)
    }

    @JsonDeserialize(using = OwnReader::class)
    data class ReadByItself(val amount: Int)
    class OwnReader : ValueDeserializer<ReadByItself>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): ReadByItself =
            ReadByItself(ctxt.readValue(p, Knowing::class.java).amount)
    }

    /** Reads its value by itself, whatever the value is made of. */
    class ByItself : ValueDeserializer<Any>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Any = ctxt.readTree(p)
    }

    @JsonDeserialize(using = ByItself::class)
    class Lines : ArrayList<Money>()

    @JsonDeserialize(using = ByItself::class)
    enum class Level { LOW }

    @JvmInline
    @JsonDeserialize(using = ByItself::class)
    value class Code(val text: String)
    data class Coded(val code: Code)

    class WayIds : TypeIdResolverBase() {
        override fun idFromValue(ctxt: DatabindContext, value: Any?): String = "way"
        override fun idFromValueAndType(ctxt: DatabindContext, value: Any?, suggestedType: Class<*>?): String = "way"
        override fun typeFromId(ctxt: DatabindContext, id: String?): JavaType = ctxt.constructType(Knowing::class.java)
        override fun getMechanism(): JsonTypeInfo.Id = JsonTypeInfo.Id.NAME
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.CUSTOM)
    @JsonTypeIdResolver(WayIds::class)
    interface Resolved

    data class AsSerializable(val sum: Serializable)
    data class WithEntry(val sum: Map.Entry<String, Knowing>)

    data class WithReader(@param:JsonDeserialize(using = Reader::class) val sum: Money)
    data class WithReaders(@param:JsonDeserialize(contentUsing = Reader::class) val sums: List<Money>)
    data class WithConverter(@param:JsonDeserialize(converter = Converter::class) val sum: Money)
    data class WithConverters(@param:JsonDeserialize(contentConverter = Converter::class) val sums: List<Money>)

    open class Wide(val amount: Int)
    class Narrow(amount: Int, val discount: Int = 0) : Wide(amount)
    data class Refined(@param:JsonDeserialize(`as` = Narrow::class) val sum: Wide)

    @TestFactory
    fun `a node leaves a field out when nothing it reads the event into reads it`(): List<DynamicTest> = listOf(
        "a class without it" to Money::class.java to true,
        "values of every kind without it" to Plain::class.java to true,
        "a class that gives it up by name" to GivingUp::class.java to true,
        "a class that ignores its property" to Ignoring::class.java to true,
        "a class with a read-only property" to ReadOnly::class.java to true,
        "subtypes without it, an object among them" to Paid::class.java to true,
        "an unwrapped member without it" to Unwrapped::class.java to true,
        "a class that reads it" to Knowing::class.java to false,
        "another value that reads it" to TwoPlaces::class.java to false,
        "a former name" to Renaming::class.java to false,
        "a name in any case" to InAnyCase::class.java to false,
        "an unwrapped member" to Unwrapping::class.java to false,
        "a subtype" to Reduced::class.java to false,
        "a subtype its property lists" to Listing::class.java to false,
        "a default subtype" to Way::class.java to false,
        "a type id" to Kind::class.java to false,
        "a type named by its class" to Named::class.java to false,
        "a type its property names" to Refined::class.java to false,
        "an any-setter" to TakingAny::class.java to false,
        "a map" to WithMap::class.java to false,
        "a tree" to WithTree::class.java to false,
        "an untyped value" to Untyped::class.java to false,
        "the value of a delegating creator" to Delegating::class.java to false,
        "a class with a reader of its own" to ReadByItself::class.java to false,
        "a collection with a reader of its own" to Lines::class.java to false,
        "an enum with a reader of its own" to Level::class.java to false,
        "a value class with a reader of its own" to Coded::class.java to false,
        "a type id the domain resolves" to Resolved::class.java to false,
        "a value of any serializable type" to AsSerializable::class.java to false,
        "an entry of a map" to WithEntry::class.java to false,
        "a property with a reader of its own" to WithReader::class.java to false,
        "a property with a reader of its elements" to WithReaders::class.java to false,
        "a property with a converter" to WithConverter::class.java to false,
        "a property with a converter of its elements" to WithConverters::class.java to false,
    ).map { (reading, leavesOut) ->
        val (kind, event) = reading
        dynamicTest(kind) {
            ReadFields(StateJson.mapper).leavesOut(event, "discount").assert().isEqualTo(leavesOut)
        }
    }

    class Order

    private inline fun <reified E : Any> model(aggregate: String, event: String, vararg formerly: String) =
        aggregate<Order>("shop", aggregate) {
            initial { Order() }
            addEvolver(E::class.java, "shop.$aggregate.$event", 1) { state, _ -> state }
            formerly.forEach { alias<E>("shop.$aggregate.$it") }
        }

    @Test
    fun `an event is known by a former name too, and a class that is gone needs no other`() {
        val fields = LeftOutFields(StateJson.mapper)
        val name = "OrderPlaced:com.shop.Gone.discount"
        fields.leavesOut(model<Money>("order", "OrderPlaced"), name).assert().isTrue()
        fields.leavesOut(model<Money>("order", "OrderSubmitted", "OrderPlaced"), name).assert().isTrue()
        fields.leavesOut(model<Money>("order", "OrderSubmitted"), name).assert().isFalse()
        fields.leavesOut(model<Money>("order", "OrderPlaced"), "*").assert().isFalse()
    }

    /** The model has no answer: any key of a map may be the field. */
    @Test
    fun `where the model does not tell, a node must have left out the field itself`() {
        val order = model<MoneyAndMap>("order", "OrderPlaced")
        val fields = LeftOutFields(StateJson.mapper)
        val name = LeftOutFields.nameOf("OrderPlaced", Money::class.java, "discount")
        fields.leavesOut(order, name).assert().isFalse()
        val body = """{"sum":{"amount":1,"discount":2},"notes":{}}"""
        val read = fields.read(order, order.eventType("shop.order.OrderPlaced"), body)
        (read as PartlyRead).leftOut.assert().containsExactly(name)
        fields.leavesOut(order, name).assert().isTrue()
        // An event of another aggregate is another one, though it has the name and the class.
        fields.leavesOut(model<MoneyAndMap>("return", "OrderPlaced"), name).assert().isFalse()
    }

    data class MoneyAndMap(val sum: Money, val notes: Map<String, String>)

    @JsonIgnoreProperties("discount")
    data class Voided(val amount: Int)
    data class Voiding(val sum: Voided, val total: Money)
    data class VoidingAny(val sum: Voided, val notes: Map<String, String>)

    @JsonIgnoreProperties("discount", allowGetters = true)
    data class Computing(val amount: Int) {
        val discount: Int get() = amount / 10
    }

    @JsonIgnoreProperties("discount", allowSetters = true)
    data class LettingIn(val amount: Int)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Lenient(val amount: Int)
    data class HoldingGivenUp(@field:JsonIgnoreProperties("discount") val sum: Money, val total: Money)

    private fun carriedOn(event: Class<*>, vararg names: String): Set<String> {
        val order = aggregate<Order>("shop", "order") {
            initial { Order() }
            addEvolver(event, "shop.order.OrderPlaced", 1) { state, _ -> state }
        }
        return LeftOutFields(StateJson.mapper).carriedOn(order, names.toSet())
    }

    /** What is dropped here no later snapshot tells of: only what a replay on this node would not tell of either. */
    @TestFactory
    fun `a state carries on each field its snapshot lacks but those the class that lacked it gives up`():
        List<DynamicTest> = listOf(
        Triple("the event's class gives it up", Voided::class.java, Voided::class.java) to false,
        Triple("a class of the event's values gives it up", Voiding::class.java, Voided::class.java) to false,
        Triple("the class gives it up and computes it now", Computing::class.java, Computing::class.java) to false,
        Triple("the class does not know it", Money::class.java, Money::class.java) to true,
        Triple("another class of the event gives it up", Voiding::class.java, Money::class.java) to true,
        Triple("the class says it ignores what it does not know", Lenient::class.java, Lenient::class.java) to true,
        Triple("the class has the name given up set", LettingIn::class.java, LettingIn::class.java) to true,
        Triple("a property gives it up, not the class", HoldingGivenUp::class.java, Money::class.java) to true,
        Triple("the event is read into another class now", Money::class.java, Voided::class.java) to true,
        Triple("the model does not tell what is read", VoidingAny::class.java, Voided::class.java) to true,
    ).map { (case, carried) ->
        val (kind, event, owner) = case
        dynamicTest(kind) {
            val name = LeftOutFields.nameOf("OrderPlaced", owner, "discount")
            carriedOn(event, name).assert().isEqualTo(if (carried) setOf(name) else emptySet<String>())
        }
    }

    @Test
    fun `a state carries on what names no field its model finds the class of`() {
        val kept = arrayOf(
            "*",
            "OrderPlaced",
            "OrderPlaced:discount",
            "OrderShipped:${Voided::class.java.name}.discount",
            "OrderPlaced:com.shop.Gone.discount",
            "OrderPlaced:${Voided::class.java.name}.Discount",
            "OrderPlaced:${Voided::class.java.name}.%zz",
            "OrderPlaced:%zz.discount",
            "%zz:${Voided::class.java.name}.discount",
        )
        val given = "OrderPlaced:${Voided::class.java.name}.discount"
        carriedOn(Voided::class.java, given, *kept).assert().isEqualTo(kept.toSet())
        carriedOn(Voided::class.java).assert().isEmpty()
    }
}
