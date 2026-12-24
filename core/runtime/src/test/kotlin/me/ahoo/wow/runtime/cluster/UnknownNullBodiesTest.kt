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

package me.ahoo.wow.runtime.cluster

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.admission.CommandBodies
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.Decoded
import me.ahoo.wow.runtime.admission.Undecodable
import org.junit.jupiter.api.Test

/**
 * #7534: a command's body read for a forward or from the command topic ([ClusterCodec.command]) takes a property its
 * command type does not have, holding `null`, as absent, at any depth: a nested object, a list's element, a polymorphic
 * subtype, but within an object whose class has an unwrapped value and is read through its constructor, where Jackson
 * refuses it. It gives nothing this node's class could keep. A property it lacks holding a value is refused as before, and
 * a port keeps refusing a `null` one too, since there it can be a client's misspelt "clear it" (D500 ②).
 */
class UnknownNullBodiesTest {
    data class Line(val sku: String)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"))
    sealed interface Payment

    data class Card(val number: String) : Payment

    data class Place(val line: Line, val lines: List<Line> = emptyList(), val payment: Payment? = null)

    data class Address(val street: String, val city: String)

    /** A command of a class read through its constructor, one of whose values is unwrapped into its object. */
    data class Move(val name: String, @JsonUnwrapped val address: Address)

    data class Placed(val sku: String)

    @JsonIncludeProperties("sku")
    data class Listed(val sku: String)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Lenient(val sku: String)

    data class HoldsLenient(@field:JsonIgnoreProperties(ignoreUnknown = true) val line: Line)

    data class Computed(val sku: String) {
        val note: String get() = "$sku!"
        val line: Line get() = Line(sku)
    }

    data class Open(val sku: String) {
        val others = mutableMapOf<String, Any?>()

        @JsonAnySetter
        fun other(name: String, value: Any?) {
            others[name] = value
        }
    }

    data class MoveListed(val name: String, @JsonUnwrapped val line: Listed)

    class Order

    private val model = aggregate<Order>("shop", "order") {
        initial { Order() }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.line.sku)) }
        decide<Move>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.name)) }
        evolve<Placed> { }
    }

    private fun wire(json: String): CommandWire = ClusterCodec.wire(
        model,
        Command("c-1", "r-1", model.type.ref("t", "o-1"), Place(Line("s"))),
    ).copyWith(body = ClusterCodec.mapper.readTree(json))

    private fun read(json: String): WireCommand = ClusterCodec.command(model, wire(json))

    private fun unknown(path: String) = Violation.of(path, "unknown-property", "Not a property of its type.")

    @Test
    fun `an unknown property holding null is absent at every depth of a body read for a forward or the topic`() {
        val json = """{"line":{"sku":"s","note":null},"lines":[{"sku":"t","note":null}],""" +
            """"payment":{"kind":"card","number":"4111","cvv":null},"giftNote":null}"""

        val read = read(json) as WireCommand.Of

        read.command.body.assert().isEqualTo(Place(Line("s"), listOf(Line("t")), Card("4111")))
    }

    @Test
    fun `an unknown property holding null beside an unwrapped value of a class read through its constructor is refused`() {
        // The one depth the rule does not reach: Jackson refuses an unknown property there without asking the handler.
        val move = Move("n", Address("s", "c"))
        val wire = ClusterCodec.wire(model, Command("c-2", "r-2", model.type.ref("t", "o-2"), move))
            .copyWith(body = ClusterCodec.mapper.readTree("""{"name":"n","street":"s","city":"c","note":null}"""))

        val read = ClusterCodec.command(model, wire) as WireCommand.Malformed

        read.error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        read.error.violations.assert().containsExactly(unknown("note"))
    }

    @Test
    fun `an unknown property holding a value is refused at every depth, an object of nulls being a value`() {
        (read("""{"line":{"sku":"s"},"giftNote":"for you"}""") as WireCommand.Malformed).error.let {
            it.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            it.violations.assert().containsExactly(unknown("giftNote"))
        }
        (read("""{"line":{"sku":"s"},"lines":[{"sku":"t","note":"x"}]}""") as WireCommand.Malformed).error.violations
            .assert().containsExactly(unknown("lines[0].note"))
        (read("""{"line":{"sku":"s"},"gift":{"note":null}}""") as WireCommand.Malformed).error.violations
            .assert().containsExactly(unknown("gift"))
    }

    /**
     * Jackson tells no one of a property such a class passes over, so its command is decided without the value a newer
     * node's command holds: `checkWowManifest` refuses a release that adds one (#10399).
     */
    @Test
    fun `a value a class passes over without telling is taken, where a plain class refuses it`() {
        val bodies = CommandBodies(ClusterCodec.mapper, unknownNullIsAbsent = true)
        val body = CommandBody.Bytes("""{"sku":"s","note":"for you"}""".toByteArray())

        (bodies.decode(body, Placed::class.java) as Undecodable).violations.assert().containsExactly(unknown("note"))
        (bodies.decode(body, Listed::class.java) as Decoded).value.assert().isEqualTo(Listed("s"))
        (bodies.decode(body, Computed::class.java) as Decoded).value.assert().isEqualTo(Computed("s"))
        val open = (bodies.decode(body, Open::class.java) as Decoded).value as Open
        open.others.assert().isEqualTo(mapOf("note" to "for you"))
        (bodies.decode(body, Lenient::class.java) as Decoded).value.assert().isEqualTo(Lenient("s"))
        val held = CommandBody.Bytes("""{"line":{"sku":"s","note":"for you"}}""".toByteArray())
        (bodies.decode(held, HoldsLenient::class.java) as Decoded).value.assert().isEqualTo(HoldsLenient(Line("s")))
        val computed = CommandBody.Bytes("""{"sku":"s","line":{"sku":"s","note":"for you"}}""".toByteArray())
        (bodies.decode(computed, Computed::class.java) as Decoded).value.assert().isEqualTo(Computed("s"))
    }

    @Test
    fun `a property beside an unwrapped member whose class lists its own is refused, null or not`() {
        val bodies = CommandBodies(ClusterCodec.mapper, unknownNullIsAbsent = true)
        listOf("null", "\"for you\"").forEach { note ->
            val body = CommandBody.Bytes("""{"name":"n","sku":"s","note":$note}""".toByteArray())
            (bodies.decode(body, MoveListed::class.java) as Undecodable).violations.assert()
                .containsExactly(unknown("note"))
        }
    }

    @Test
    fun `a port refuses an unknown property holding null, as it refuses any its command lacks`() {
        val body = CommandBody.Bytes("""{"line":{"sku":"s"},"giftNote":null}""".toByteArray())

        val read = CommandBodies(ClusterCodec.mapper).decode(body, Place::class.java) as Undecodable

        read.violations.assert().containsExactly(unknown("giftNote"))
    }
}
