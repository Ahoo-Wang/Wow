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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.Arguments.arguments
import org.junit.jupiter.params.provider.MethodSource
import org.slf4j.LoggerFactory
import tools.jackson.core.JsonParser
import tools.jackson.databind.DatabindException
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import java.lang.management.ManagementFactory

/** Which fields of an event a node hears that it leaves out, and that hearing them changes nothing of what it reads. */
class LeftOutFieldTest {
    data class Money(val amount: Int, val currency: String = "USD")

    data class Computed(val price: Int, val count: Int) {
        val total: Int get() = price * count
    }

    @JsonIgnoreProperties("note")
    data class Named(val price: Int)

    @JsonIgnoreProperties("note", ignoreUnknown = true)
    data class Lenient(val price: Int)

    data class Holding(val price: Money, val lines: List<Money> = emptyList(), val by: Map<String, Money> = emptyMap())

    data class HoldingLenient(val held: Lenient, @field:JsonIgnoreProperties(ignoreUnknown = true) val price: Money)

    data class Untyped(val attributes: Map<String, Any?>)

    data class Unwrapping(@get:JsonUnwrapped val price: Money, val by: String)

    class MutableUnwrapping {
        @JsonUnwrapped
        var price: MutableMoney? = null
        var by: String = ""
    }

    class MutableMoney {
        var amount: Int = 0
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"))
    sealed interface Payment
    data class Card(val number: String) : Payment
    data class Paid(val payment: Payment)

    /** Read in one of two shapes: the second only when the first does not read. */
    @JsonDeserialize(using = EitherShape::class)
    data class Either(val amount: Int, val shape: String)
    data class First(val amount: Int)
    class EitherShape : ValueDeserializer<Either>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Either {
            val tree: JsonNode = ctxt.readTree(p)
            return try {
                Either(ctxt.readTreeAsValue(tree, First::class.java).amount, "first")
            } catch (_: DatabindException) {
                Either(-1, "second")
            }
        }
    }

    /** Tells Jackson of a field it does not take, and names no object it would be of. */
    @JsonDeserialize(using = TellingReader::class)
    data class Told(val amount: Int)
    class TellingReader : ValueDeserializer<Told>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Told {
            val tree: JsonNode = ctxt.readTree(p)
            ctxt.handleUnknownProperty(p, this, null, "note")
            return Told(tree["amount"].intValue())
        }
    }

    class Order

    private fun modelOf(type: Class<*>, revision: Int = 1) = aggregate<Order>("shop", "order") {
        initial { Order() }
        addEvolver(type, "shop.order.Happened", revision) { state, _ -> state }
        if (revision > 1) addUpgrade(type, 1) { it }
    }

    private fun heard(codec: EventCodec, model: AggregateModel<*>, record: EventRecord): Set<String> {
        val read = codec.read(model, record)
        return if (read is PartlyRead) read.leftOut else emptySet()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `hears each field its class does not know`(name: String, type: Class<*>, body: String, leftOut: Set<String>) {
        val record = EventRecord("shop.order.Happened", 1, body)
        heard(EventCodec(), modelOf(type), record).assert().describedAs(name)
            .isEqualTo(leftOut.mapTo(HashSet()) { "Happened:${LeftOutFieldTest::class.java.name}$$it" })
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `reads an event as it does with no one listening`(
        name: String,
        type: Class<*>,
        body: String,
        leftOut: Set<String>,
    ) {
        val codec = EventCodec()
        val record = EventRecord("shop.order.Happened", 1, body)
        val heard = codec.decode(modelOf(type), record)
        val unheard = codec.mapper.readerFor(type).readValue<Any>(body)
        codec.stateText(heard).assert().describedAs("$name $leftOut").isEqualTo(codec.stateText(unheard))
    }

    /** A strict read would fail on the unknown field, and the reader would take its other shape without a word. */
    @Test
    fun `a reader of the domain with a fallback takes the shape it takes today`() {
        val record = EventRecord("shop.order.Happened", 1, """{"amount":1,"discount":3}""")
        EventCodec().decode(modelOf(Either::class.java), record).assert().isEqualTo(Either(1, "first"))
    }

    /** A node of an earlier release wrote it: a field left over is the old name of a renamed one, say. */
    @Test
    fun `what an upgrade leaves over in an older record is not heard`() {
        val model = modelOf(Money::class.java, revision = 2)
        val body = """{"amount":1,"sum":1}"""
        heard(EventCodec(), model, EventRecord("shop.order.Happened", 1, body)).assert().isEmpty()
        heard(EventCodec(), model, EventRecord("shop.order.Happened", 2, body)).assert().hasSize(1)
    }

    private fun unread(model: AggregateModel<*>, revision: Int, body: String, name: String = "Happened"): List<String> =
        EventCodec().unreadFields(model, EventRecord("shop.order.$name", revision, body))
            .map { "${it.owner.name}.${it.name}" }

    /** What a tool lists before an import (#10338) is what a node leaves out. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a tool should get the fields a read leaves out, each with the class that lacks it`(
        name: String,
        type: Class<*>,
        body: String,
        leftOut: Set<String>,
    ) {
        unread(modelOf(type), 1, body).assert().describedAs(name)
            .containsExactlyInAnyOrderElementsOf(leftOut.map { "${LeftOutFieldTest::class.java.name}$$it" })
    }

    @Test
    fun `a tool should get what an upgrade leaves over in an older record too`() {
        val model = modelOf(Money::class.java, revision = 2)
        listOf(1, 2).forEach {
            unread(model, it, """{"amount":1,"sum":1}""").assert().containsExactly("${Money::class.java.name}.sum")
        }
    }

    /** Where [EventCodec.decode] fails it fails, so the tool reads each record once. */
    @Test
    fun `a record that does not read should fail a tool as it fails a node, and one retired leave nothing out`() {
        val model = aggregate<Order>("shop", "order") {
            initial { Order() }
            addEvolver(Money::class.java, "shop.order.Happened", 1) { state, _ -> state }
            retired("shop.order.Gone")
        }
        val codec = EventCodec()
        listOf(
            EventRecord("shop.order.Happened", 1, """{"amount":"x"}"""),
            EventRecord("shop.order.Happened", 2, """{"amount":1}"""),
            EventRecord("shop.order.Unknown", 1, "{}"),
        ).forEach { record ->
            val failure = assertThrows<RuntimeException> { codec.decode(model, record) }
            assertThrows<RuntimeException> { codec.unreadFields(model, record) }.message.assert()
                .isEqualTo(failure.message)
        }
        val nullRecord = EventRecord("shop.order.Happened", 1, "null")
        assertThrows<NullPointerException> { codec.decode(model, nullRecord) }
        assertThrows<NullPointerException> { codec.unreadFields(model, nullRecord) }
        unread(model, 1, """{"amount":1,"sum":1}""", name = "Gone").assert().isEmpty()
    }

    /** A tool reads what no node of this release has yet, so it is no field this node left out of a state. */
    @Test
    fun `a node should not take a field a tool asked for as one it left out`() {
        val model = modelOf(Money::class.java, revision = 2)
        val body = """{"amount":1,"sum":1}"""
        val codec = EventCodec()
        val mark = LeftOutFields.mark("f", setOf("Happened:${Money::class.java.name}.sum"))
        val asked = SnapshotRecord(model.type.ref("t", "1"), 1, mark, "{}", firstEventTime = 0, lastEventTime = 0)
        codec.unreadFields(model, EventRecord("shop.order.Happened", 2, body)).assert().hasSize(1)
        codec.lacksFields(model, asked).assert().isTrue()
        codec.read(model, EventRecord("shop.order.Happened", 2, body))
        codec.lacksFields(model, asked).assert().isFalse()
    }

    /** Every load and every subscription reads events, so listening costs an event read whole nothing. */
    @Test
    fun `an event read whole allocates no more than Jackson's own read of it`() {
        val codec = EventCodec()
        val model = modelOf(Computed::class.java)
        val record = EventRecord("shop.order.Happened", 1, """{"price":1,"count":2,"total":2}""")
        val jackson = codec.mapper.readerFor(Computed::class.java)
        val plain = allocatedBy { jackson.readValue<Any>(record.body) }
        val listened = allocatedBy { codec.read(model, record) }
        // One object a read would be 16 bytes each at least.
        (listened - plain).assert().isLessThan(READS * 8L)
    }

    /** The least of a few rounds: until the compiler is done with a read, a round allocates what later ones do not. */
    private fun allocatedBy(read: () -> Any): Long {
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        return (1..ROUNDS).minOf {
            val before = threads.currentThreadAllocatedBytes
            repeat(READS) { read() }
            threads.currentThreadAllocatedBytes - before
        }
    }

    @Test
    fun `a node warns of a field once, with both ways out`() {
        val logger = LoggerFactory.getLogger("me.ahoo.wow.kernel") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val codec = EventCodec()
            val model = modelOf(Holding::class.java)
            repeat(2) {
                heard(codec, model, EventRecord("shop.order.Happened", 1, """{"price":{"amount":77,"tax":88}}"""))
            }
        } finally {
            logger.detachAppender(appender)
        }
        val warning = appender.list.single { it.level == Level.WARN }.formattedMessage
        warning.assert().contains("shop.order.Happened", "the field tax", Money::class.java.name)
            .contains("Finish the upgrade", "@JsonIgnoreProperties")
            .doesNotContain("88")
    }

    @Test
    fun `a mark holds sorted names, and more than fields come to are any`() {
        val names = (1..LeftOutFields.MAX_NAMES).map { "E:C.f$it" }.shuffled()
        val most = names.fold(emptySet<String>(), LeftOutFields::plus)
        LeftOutFields.mark("0123456789abcdef", emptySet()).assert().isEqualTo("0123456789abcdef")
        val marked = LeftOutFields.mark("0123456789abcdef", most)
        marked.assert().isEqualTo("0123456789abcdef without ${names.sorted().joinToString(", ")}")
        LeftOutFields.fingerprintOf(marked).assert().isEqualTo("0123456789abcdef")
        LeftOutFields.namesOf(marked).assert().isEqualTo(most)
        LeftOutFields.plus(most, "E:C.f1").assert().isEqualTo(most)
        val more = LeftOutFields.plus(LeftOutFields.plus(most, "E:C.one more"), "E:C.f1")
        LeftOutFields.mark("0123456789abcdef", more).assert().isEqualTo("0123456789abcdef without *")
    }

    @Test
    fun `a state lacks less than another when what it lacks is a proper part of what the other does`() {
        val any = LeftOutFields.MANY
        listOf(
            Triple(emptySet(), setOf("E:C.a"), true),
            Triple(emptySet(), any, true),
            Triple(setOf("E:C.b"), setOf("E:C.a", "E:C.b"), true),
            Triple(setOf("E:C.a", "E:C.b"), any, true),
            Triple(emptySet(), emptySet(), false),
            Triple(setOf("E:C.a"), setOf("E:C.a"), false),
            Triple(any, any, false),
            Triple(any, setOf("E:C.a"), false),
            Triple(setOf("E:C.a"), emptySet(), false),
            Triple(setOf("E:C.a", "E:C.b"), setOf("E:C.b"), false),
            // Each lacks what the other has, or calls it by another class.
            Triple(setOf("E:C.a"), setOf("E:C.b"), false),
            Triple(setOf("E:new.C.a"), setOf("E:old.C.a"), false),
            Triple(setOf("E:new.C.a"), setOf("E:old.C.a", "E:C.b"), false),
        ).forEach { (names, others, fewer) ->
            LeftOutFields.fewer(names, others).assert().describedAs("$names, $others").isEqualTo(fewer)
        }
    }

    /** The form's own characters are escaped in a name, so a field may be called anything. */
    @Test
    fun `a mark reads back whatever its names hold`() {
        val fields = listOf("discount", "a, b", "a:b", "a.b", "*", "100%", " without ", "tab\there", "价格")
        val names = fields.mapTo(LinkedHashSet()) { LeftOutFields.nameOf("Happened", Money::class.java, it) }
        val marked = LeftOutFields.mark("0123456789abcdef", names)
        LeftOutFields.fingerprintOf(marked).assert().isEqualTo("0123456789abcdef")
        LeftOutFields.namesOf(marked).assert().isEqualTo(names)
        val owner = Money::class.java.name
        names.assert().contains(
            "Happened:$owner.discount",
            "Happened:$owner.a%2C%20b",
            "Happened:$owner.a%2Eb",
            "Happened:$owner.%2A",
            "Happened:$owner.100%25",
            "Happened:$owner.价格",
        )
        // Each is read as the field it is of: this class has none of them, and `amount`, of the same class, it has.
        val model = modelOf(Money::class.java)
        names.assert().allMatch { LeftOutFields(StateJson.mapper).leavesOut(model, it) }
    }

    companion object {
        private const val READS = 20_000
        private const val ROUNDS = 6

        private fun row(name: String, type: Class<*>, body: String, vararg leftOut: String): Arguments =
            arguments(name, type, body, setOf(*leftOut))

        @JvmStatic
        fun rows(): List<Arguments> = listOf(
            row("all known", Money::class.java, """{"amount":1,"currency":"USD"}"""),
            row("an absent field with a default", Money::class.java, """{"amount":1}"""),
            row("a new field", Money::class.java, """{"amount":1,"discount":3}""", "Money.discount"),
            row("two new fields", Money::class.java, """{"a":1,"amount":1,"b":{"c":3}}""", "Money.a", "Money.b"),
            row("a computed property", Computed::class.java, """{"price":1,"count":2,"total":2}"""),
            row("a field the class names", Named::class.java, """{"price":1,"note":"x"}"""),
            row(
                "ignoreUnknown on the class, beside a field it names",
                Lenient::class.java,
                """{"price":1,"note":"x","tax":2}""",
                "Lenient.tax",
            ),
            row(
                "ignoreUnknown on a class it holds and on a property",
                HoldingLenient::class.java,
                """{"held":{"price":1,"note":"x","tax":2},"price":{"amount":1,"tax":2}}""",
                "Lenient.tax",
                "Money.tax",
            ),
            row("in an object it holds", Holding::class.java, """{"price":{"amount":1,"tax":2}}""", "Money.tax"),
            row(
                "in a list",
                Holding::class.java,
                """{"price":{"amount":1},"lines":[{"amount":1,"tax":2}]}""",
                "Money.tax",
            ),
            row(
                "in a map",
                Holding::class.java,
                """{"price":{"amount":1},"by":{"a":{"amount":1,"tax":2}}}""",
                "Money.tax",
            ),
            row("under any key of an untyped map", Untyped::class.java, """{"attributes":{"a":{"b":1}}}"""),
            row(
                "in a subtype",
                Paid::class.java,
                """{"payment":{"type":"card","number":"1","coupon":"C"}}""",
                "Card.coupon",
            ),
            row("told by a reader of the domain", Told::class.java, """{"amount":1,"note":"x"}""", "Told.note"),
            row("a subtype whole", Paid::class.java, """{"payment":{"type":"card","number":"1"}}"""),
            row("an unwrapped member whole", Unwrapping::class.java, """{"amount":1,"currency":"USD","by":"x"}"""),
            row(
                "beside an unwrapped member of a class with setters",
                MutableUnwrapping::class.java,
                """{"amount":1,"by":"x","tax":1}""",
                "MutableUnwrapping.tax",
            ),
            // Jackson asks no one there; the guide says to raise the event's revision instead.
            row(
                "beside an unwrapped member of a class read through its constructor",
                Unwrapping::class.java,
                """{"amount":1,"currency":"USD","by":"x","tax":1}""",
            ),
        )
    }
}
