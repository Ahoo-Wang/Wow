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

package me.ahoo.wow.runtime.admission

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.schedule.CancelSchedule
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.function.ThrowingSupplier
import org.slf4j.LoggerFactory
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Duration

/**
 * How admission reads a command's body ([CommandBodies]): a property given twice at any depth, and one the command
 * does not have, are refused with their path; a value of another kind keeps its own reason; a computed property, which
 * the schema marks `readOnly`, may be given or left out.
 */
class CommandBodiesTest {
    data class Line(val sku: String, val quantity: Int = 1)

    data class PlaceOrder(val lines: List<Line>, val meta: Map<String, String> = emptyMap(), val note: String = "")

    data class ProductRef(val id: String, val code: String, val brandName: String) {
        val searchCode: String get() = "$code|$brandName"
    }

    data class CreateOrder(val product: ProductRef, val lines: List<ProductRef> = emptyList()) {
        val label: String get() = "order of ${product.id}"
    }

    data class ChangePin(val pin: Int)

    data class SetPrice(val price: BigDecimal)

    /** Gives `note` up, which stored events hold, and reads neither `code`, a property of its own, nor `label`. */
    @JsonIgnoreProperties(value = ["note", "code", "label"], allowGetters = true)
    data class Item(val sku: String, val code: String = "") {
        val label: String get() = "item $sku"
    }

    data class AddItems(val items: List<Item>)

    /** A command that timers hold: it gives up `note`, which those stored before hold, and `label`, which it computes. */
    @JsonIgnoreProperties(value = ["note", "label"], allowGetters = true)
    data class RemindOwner(val ownerId: String) {
        val label: String get() = "remind $ownerId"
    }

    private val bodies = CommandBodies(WowJson.mapper)

    /** A command whose constructor fails with a failure whose causes loop: A caused by B caused by A (#7338). */
    class Looping(val sku: String) {
        init {
            val first = IllegalStateException("a")
            first.initCause(IllegalArgumentException("b", first))
            throw first
        }
    }

    /** A command whose property, which its class reads into its field, fails to be written. */
    class Unwritable {
        @Suppress("unused")
        val secret: String = ""
            get() = error("secret-value-12a4 $field")
    }

    @Test
    fun `a body whose reading fails with causes that loop should be refused, the walk of its causes ending`() {
        // Bounded on the test's side alone, so a walk that does not end fails the test instead of hanging the suite.
        val read = assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            ThrowingSupplier { bodies.decode(CommandBody.Bytes("""{"sku":"a"}""".toByteArray()), Looping::class.java) },
        )
        read.assert().isInstanceOf(Undecodable::class.java)
    }

    @Test
    fun `a decimal's exponent should read as the integer it stands for, up to the digits a request may write`() {
        fun read(number: String): List<BodyRead> {
            val json = """{"price":$number}""".toByteArray()
            return listOf(CommandBody.Bytes(json), CommandBody.Tree(WowJson.mapper.readTree(json)))
                .map { bodies.decode(it, SetPrice::class.java) }
        }
        read("1e3").forEach { (it as Decoded).value.assert().isEqualTo(SetPrice(BigDecimal("1000"))) }
        // Exponents exceeding Int.MAX_VALUE must fail as Undecodable (400), never leak NumberFormatException (#11117).
        listOf("1e2147483648", "-1e2147483648", "1e-2147483648").forEach { overflow ->
            bodies.decode(CommandBody.Bytes("""{"price":$overflow}""".toByteArray()), SetPrice::class.java)
                .assert().isInstanceOf(Undecodable::class.java)
            bodies.decode(CommandBody.Bytes("""{"pin":$overflow}""".toByteArray()), ChangePin::class.java)
                .assert().isInstanceOf(Undecodable::class.java)
        }
        read("1e999").forEach { (it as Decoded).value.assert().isEqualTo(SetPrice(BigDecimal.TEN.pow(999))) }
        // As its 1,001 digits are refused: no value to name, and never written out.
        for (huge in listOf("1e1000", "1e10000", "1e2147483647")) {
            read(huge).forEach { (it as Undecodable).violations.assert().isEmpty() }
        }
    }

    @Test
    fun `a schedule command its constructor refuses should be answered as a value of its type is`() {
        // Their constructors check with requireUse (#7507): a Misuse.Argument, which reading wraps as it wraps any.
        fun read(json: String, type: Class<*>) =
            (bodies.decode(CommandBody.Bytes(json.toByteArray()), type) as Undecodable).violations
        fun invalid(path: String) =
            Violation.of(path, "invalid-format", "Not a valid value of its type, given an object.")
        val rule = """"rule":{"type":"after","millis":60000}"""
        read("""{"key":" ",$rule,"commandType":"bank.account.Close","command":{}}""", SetSchedule::class.java)
            .assert().containsExactly(invalid(""))
        read("""{"key":"k",$rule,"commandType":" ","command":{}}""", SetSchedule::class.java)
            .assert().containsExactly(invalid(""))
        read("""{"key":" "}""", CancelSchedule::class.java).assert().containsExactly(invalid(""))
        val negative = """"rule":{"type":"after","millis":-1}"""
        read("""{"key":"k",$negative,"commandType":"bank.account.Close","command":{}}""", SetSchedule::class.java)
            .assert().containsExactly(invalid("rule"))
    }

    private fun violations(json: String): List<Violation> =
        (bodies.decode(CommandBody.Bytes(json.toByteArray()), PlaceOrder::class.java) as Undecodable).violations

    private fun duplicate(path: String) =
        Violation.of(path, "duplicate-property", "Given more than once in its object.")

    @Test
    fun `a property given twice should be named by its path, at the top, in a list's element and in a map`() {
        violations("""{"lines":[],"note":"a","note":"b"}""").assert().containsExactly(duplicate("note"))
        violations("""{"lines":[{"sku":"a"},{"sku":"b","quantity":1,"sku":"c"}]}""").assert()
            .containsExactly(duplicate("lines[1].sku"))
        violations("""{"lines":[],"meta":{"k":"1","k":"2"}}""").assert().containsExactly(duplicate("meta.{key}"))
    }

    data class Tagged(val meta: Map<String, Line>, val names: List<String> = emptyList())

    /** The readers of a port's body and of one a node of the service sends. */
    private val readers = listOf(bodies, CommandBodies(WowJson.mapper, unknownNullIsAbsent = true))

    /** What each of [readers] refuses [json] with, none naming [SECRET]. */
    private fun refusals(type: Class<*>, json: String): List<List<Violation>> = readers.map { reader ->
        val refused = reader.decode(CommandBody.Bytes(json.toByteArray()), type) as Undecodable
        refused.violations.also { it.toString().assert().doesNotContain(SECRET) }
    }

    @Test
    fun `a map's key should never be named in a violation, what its value has should`() {
        refusals(Tagged::class.java, """{"meta":{"$SECRET":{"sku":"a","sku":"b"}}}""").forEach {
            it.assert().containsExactly(duplicate("meta.{key}.sku"))
        }
        refusals(Tagged::class.java, """{"meta":{"$SECRET":{"sku":"a"},"$SECRET":{"sku":"b"}}}""").forEach {
            it.assert().containsExactly(duplicate("meta.{key}"))
        }
        refusals(Tagged::class.java, """{"meta":{"$SECRET":{"sku":"a","quantity":"x"}}}""").forEach {
            it.assert().containsExactly(
                Violation.of("meta.{key}.quantity", "wrong-kind", "Expected an integer, given a string."),
            )
        }
        refusals(Tagged::class.java, """{"meta":{"$SECRET":{"sku":"a","qty":2}}}""").forEach {
            it.assert().containsExactly(
                Violation.of("meta.{key}.qty", "unknown-property", "Not a property of its type."),
            )
        }
        refusals(PlaceOrder::class.java, """{"lines":[],"meta":{"$SECRET":"1","$SECRET":"2"}}""").forEach {
            it.assert().containsExactly(duplicate("meta.{key}"))
        }
        refusals(PlaceOrder::class.java, """{"lines":[],"meta":{"$SECRET":5}}""").forEach {
            it.assert().containsExactly(
                Violation.of("meta.{key}", "wrong-kind", "Expected a string, given an integer."),
            )
        }
    }

    /** A command that takes any name it has no property of, as a [Line]. */
    class Restock(val note: String = "") {
        private val lines = mutableMapOf<String, Line>()

        @JsonAnySetter
        fun put(name: String, line: Line) = lines.set(name, line)
    }

    /** What the decoding of a body that does not read logs at debug, while [block] runs. */
    private fun debugLogOf(block: () -> Unit): String {
        val logger = LoggerFactory.getLogger("me.ahoo.wow.runtime.admission") as Logger
        val previousLevel = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }
        appender.list.forEach { it.throwableProxy.assert().isNull() }
        return appender.list.joinToString("\n") { it.formattedMessage }
    }

    @Test
    fun `a name a command's JsonAnySetter takes should be named in no violation and no log, its property in both`() {
        fun wrongKind(path: String) = Violation.of(path, "wrong-kind", "Expected an integer, given a string.")
        val misread = debugLogOf {
            refusals(Restock::class.java, """{"$SECRET":{"sku":"a","quantity":"x"}}""").forEach {
                it.assert().containsExactly(wrongKind("{key}.quantity"))
            }
        }
        misread.assert().contains("cannot read '{key}.quantity' as int").doesNotContain(SECRET)
        val unknown = debugLogOf {
            refusals(Restock::class.java, """{"$SECRET":{"sku":"a","qty":1}}""").forEach {
                it.assert().containsExactly(
                    Violation.of("{key}.qty", "unknown-property", "Not a property of its type."),
                )
            }
        }
        unknown.assert().contains("unknown property '{key}.qty'").doesNotContain(SECRET)
        val twice = debugLogOf {
            refusals(Restock::class.java, """{"$SECRET":{"sku":"a"},"$SECRET":{"sku":"b"}}""").forEach {
                it.assert().containsExactly(duplicate("{key}"))
            }
        }
        twice.assert().contains("The body is not a ${Restock::class.java.name}").doesNotContain(SECRET)
        val own = debugLogOf {
            refusals(Restock::class.java, """{"note":["a"]}""").forEach { it.single().path.assert().isEqualTo("note") }
        }
        own.assert().contains("cannot read 'note' as")
    }

    /** Which holds on every Jackson minor Wow runs on. */
    @Test
    fun `a null among a list's elements or a map's values that are not nullable should be refused at its place`() {
        fun required(path: String) = Violation.of(path, "wrong-kind", "A value is required, given null.")
        refusals(PlaceOrder::class.java, """{"lines":[null]}""").forEach {
            it.assert().containsExactly(required("lines[0]"))
        }
        refusals(Tagged::class.java, """{"meta":{},"names":["a",null]}""").forEach {
            it.assert().containsExactly(required("names[1]"))
        }
        refusals(PlaceOrder::class.java, """{"lines":[],"meta":{"$SECRET":null}}""").forEach {
            it.assert().containsExactly(required("meta.{key}"))
        }
        refusals(Tagged::class.java, """{"meta":{"$SECRET":null}}""").forEach {
            it.assert().containsExactly(required("meta.{key}"))
        }
    }

    @Test
    fun `a property the command does not have, and a value of another kind, should keep their own reasons`() {
        violations("""{"lines":[{"sku":"a","qty":2}]}""").assert()
            .containsExactly(Violation.of("lines[0].qty", "unknown-property", "Not a property of its type."))
        violations("""{"lines":[{"sku":"a","quantity":1.5}]}""").assert()
            .containsExactly(Violation.of("lines[0].quantity", "wrong-kind", "Expected an integer, given a number."))
        violations("""{"lines":[{"sku":"a","quantity":3000000000}]}""").assert()
            .containsExactly(
                Violation.of("lines[0].quantity", "out-of-range", "Out of range: -2147483648 to 2147483647."),
            )
    }

    @Test
    fun `a name a class gives up for its stored events should be refused as one it does not have, its own not`() {
        fun decode(json: String) = bodies.decode(CommandBody.Bytes(json.toByteArray()), AddItems::class.java)
        (decode("""{"items":[{"sku":"a"},{"sku":"b","note":"gift"}]}""") as Undecodable).violations.assert()
            .containsExactly(Violation.of("items[1].note", "unknown-property", "Not a property of its type."))
        (decode("""{"items":[{"sku":"a","code":"c","label":"l"}]}""") as Decoded).value.assert()
            .isEqualTo(AddItems(listOf(Item("a"))))
        // A node of the release before, whose class has the property still, writes it left unset as null.
        val between = CommandBodies(WowJson.mapper, unknownNullIsAbsent = true)
        val forwarded = """{"items":[{"sku":"a","note":null}]}""".toByteArray()
        (between.decode(CommandBody.Bytes(forwarded), AddItems::class.java) as Decoded).value.assert()
            .isEqualTo(AddItems(listOf(Item("a"))))
    }

    /** What a timer's body drops without a word (`ClusterCodec.storedCommand`), a caller is told of. */
    @Test
    fun `a name a scheduled command gives up for its timers should be refused at the port, in a text and in a tree`() {
        fun decode(json: String) = listOf(
            CommandBody.Bytes(json.toByteArray()),
            CommandBody.Tree(JsonMapper.builder().build().readTree(json)),
        ).map { bodies.decode(it, RemindOwner::class.java) }
        decode("""{"ownerId":"o","note":"gift"}""").forEach {
            (it as Undecodable).violations.assert()
                .containsExactly(Violation.of("note", "unknown-property", "Not a property of its type."))
        }
        decode("""{"ownerId":"o","label":"stale"}""").forEach {
            (it as Decoded).value.assert().isEqualTo(RemindOwner("o"))
        }
        // A timer's stored body drops the given-up field without a word, unlike the port above.
        val model = aggregate<Unit>("shop", "order") {
            initial { }
            decide<RemindOwner>(Creation.ALLOWED) { _, _ -> Decision.events() }
        }
        val wire = ClusterCodec.wire(model, Command("c-1", "r-1", model.type.ref("t", "o-1"), RemindOwner("o")))
            .copyWith(body = ClusterCodec.mapper.readTree("""{"ownerId":"o","note":"gift"}"""))
        ClusterCodec.storedCommand(model, wire)!!.body.assert().isEqualTo(RemindOwner("o"))
    }

    @Test
    fun `a tree body should read as its text does, a duplicate being already gone from a tree`() {
        val tree = JsonMapper.builder().build().readTree("""{"lines":[{"sku":"a","qty":2}]}""")
        (bodies.decode(CommandBody.Tree(tree), PlaceOrder::class.java) as Undecodable).violations.assert()
            .containsExactly(Violation.of("lines[0].qty", "unknown-property", "Not a property of its type."))
    }

    @Test
    fun `a computed property should be read into nothing, given or not, at any depth`() {
        fun decoded(json: String) =
            (bodies.decode(CommandBody.Bytes(json.toByteArray()), CreateOrder::class.java) as Decoded).value
        val expected = CreateOrder(ProductRef("p", "c", "b"), listOf(ProductRef("q", "x", "y")))
        decoded("""{"product":{"id":"p","code":"c","brandName":"b"},"lines":[{"id":"q","code":"x","brandName":"y"}]}""")
            .assert().isEqualTo(expected)
        val stale = """{"product":{"id":"p","code":"c","brandName":"b","searchCode":"stale"},""" +
            """"lines":[{"id":"q","code":"x","brandName":"y","searchCode":"stale"}],"label":"stale"}"""
        (decoded(stale) as CreateOrder).let { order ->
            order.assert().isEqualTo(expected)
            order.product.searchCode.assert().isEqualTo("c|b")
            order.lines.single().searchCode.assert().isEqualTo("x|y")
            order.label.assert().isEqualTo("order of p")
        }
        decoded(WowJson.mapper.writeValueAsString(expected)).assert().isEqualTo(expected)
    }

    @Test
    fun `a decode failure logs path and expected type, never the body's values (#8115)`() {
        val secret = "12a4-secret-pin"
        val logged = debugLogOf {
            bodies.decode(CommandBody.Bytes("""{"pin":"$secret"}""".toByteArray()), ChangePin::class.java)
                .assert().isInstanceOf(Undecodable::class.java)
        }
        logged.assert().containsOnlyOnce("The body is not a").contains("pin", "int").doesNotContain(secret)

        val problem = bodies.bodyProblem(CommandBody.Value(Unwritable()))
        problem.assert().isNotNull()
        problem!!.assert().contains("is not written as JSON").doesNotContain("secret-value-12a4")
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(DecimalCustom::class, name = "decimal"),
        JsonSubTypes.Type(NumberCustom::class, name = "number"),
        JsonSubTypes.Type(ExactCustom::class, name = "exact"),
        JsonSubTypes.Type(BigIntCustom::class, name = "bigint"),
        JsonSubTypes.Type(TreeCustom::class, name = "tree"),
        JsonSubTypes.Type(PlainDouble::class, name = "double"),
        JsonSubTypes.Type(BuggyCustom::class, name = "buggy"),
    )
    sealed interface PolyBody

    @JsonDeserialize(using = DecimalCustomDeserializer::class)
    data class DecimalCustom(val value: String) : PolyBody

    @JsonDeserialize(using = NumberCustomDeserializer::class)
    data class NumberCustom(val value: String) : PolyBody

    @JsonDeserialize(using = ExactCustomDeserializer::class)
    data class ExactCustom(val value: String) : PolyBody

    @JsonDeserialize(using = BigIntCustomDeserializer::class)
    data class BigIntCustom(val value: String) : PolyBody

    @JsonDeserialize(using = TreeCustomDeserializer::class)
    data class TreeCustom(val value: String) : PolyBody

    data class PlainDouble(val value: Double) : PolyBody

    @JsonDeserialize(using = BuggyCustomDeserializer::class)
    data class BuggyCustom(val value: Int) : PolyBody

    data class PolyHolder(val payload: PolyBody)

    abstract class FieldDeserializer<T>(
        private val read: (JsonParser, DeserializationContext) -> Any,
        private val wrap: (String) -> T,
    ) : ValueDeserializer<T>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): T {
            var seen = ""
            var token = if (p.currentToken() == JsonToken.START_OBJECT) p.nextToken() else p.currentToken()
            while (token != null && token != JsonToken.END_OBJECT) {
                val field = p.currentName()
                p.nextToken()
                if (field == "value") seen = read(p, ctxt).toString() else p.skipChildren()
                token = p.nextToken()
            }
            return wrap(seen)
        }
    }

    class DecimalCustomDeserializer : FieldDeserializer<DecimalCustom>({ p, _ -> p.decimalValue }, ::DecimalCustom)
    class NumberCustomDeserializer : FieldDeserializer<NumberCustom>({ p, _ -> p.numberValue }, ::NumberCustom)
    class ExactCustomDeserializer : FieldDeserializer<ExactCustom>({ p, _ -> p.numberValueExact }, ::ExactCustom)
    class BigIntCustomDeserializer : FieldDeserializer<BigIntCustom>({ p, _ -> p.bigIntegerValue }, ::BigIntCustom)
    class TreeCustomDeserializer : FieldDeserializer<TreeCustom>({ p, ctxt -> ctxt.readTree(p) }, ::TreeCustom)

    class BuggyCustomDeserializer : ValueDeserializer<BuggyCustom>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): BuggyCustom {
            var seen = 0
            var token = if (p.currentToken() == JsonToken.START_OBJECT) p.nextToken() else p.currentToken()
            while (token != null && token != JsonToken.END_OBJECT) {
                val field = p.currentName()
                p.nextToken()
                if (field == "value") seen = p.string.toInt() else p.skipChildren()
                token = p.nextToken()
            }
            return BuggyCustom(seen)
        }
    }

    @Test
    fun `polymorphic TokenBuffer replay with custom ValueDeserializer refuses overflowing exponents (#11151)`() {
        val literals = listOf("1e2147483648", "-1e2147483648", "1e-2147483648", "1e999999999999")
        val kinds = listOf("decimal", "number", "exact", "bigint", "tree")
        for (kind in kinds) {
            for (literal in literals) {
                val kindLast = """{"value":$literal,"kind":"$kind"}"""
                val decoded = bodies.decode(CommandBody.Bytes(kindLast.toByteArray()), PolyBody::class.java)
                decoded.assert().describedAs(kindLast).isInstanceOf(Undecodable::class.java)
                (decoded as Undecodable).violations.assert().describedAs(kindLast).isEmpty()
            }
        }
        // Controls: discriminator first, and nested inside a holder object.
        val kindFirst = """{"kind":"decimal","value":1e2147483648}"""
        bodies.decode(CommandBody.Bytes(kindFirst.toByteArray()), PolyBody::class.java)
            .assert().isInstanceOf(Undecodable::class.java)
        val nested = """{"payload":{"value":1e2147483648,"kind":"decimal"}}"""
        bodies.decode(CommandBody.Bytes(nested.toByteArray()), PolyHolder::class.java)
            .assert().isInstanceOf(Undecodable::class.java)

        // Plain Double subtype preserves documented Infinity reading even with discriminator last.
        val plainDouble = """{"value":1e2147483648,"kind":"double"}"""
        (bodies.decode(CommandBody.Bytes(plainDouble.toByteArray()), PolyBody::class.java) as Decoded)
            .value.assert().isEqualTo(PlainDouble(Double.POSITIVE_INFINITY))

        // A custom deserializer's own NumberFormatException on well-formed JSON still escapes.
        val buggy = """{"value":"abc","kind":"buggy"}"""
        assertThrows<NumberFormatException> {
            bodies.decode(CommandBody.Bytes(buggy.toByteArray()), PolyBody::class.java)
        }
    }

    private companion object {
        /** A key of a command's data, which no violation may hold. */
        const val SECRET = "secret-key-9f8e"
    }
}
