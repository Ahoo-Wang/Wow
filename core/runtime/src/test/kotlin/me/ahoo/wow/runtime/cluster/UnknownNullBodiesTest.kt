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

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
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
import tools.jackson.databind.JsonNode
import java.math.BigDecimal

/**
 * #7534 & #10484: a command's body read for a forward or from the command topic ([ClusterCodec.command]) takes a
 * property its command type does not have, holding `null`, as absent, at every depth: a nested object, a list's
 * element, a polymorphic subtype, and beside a `@JsonUnwrapped` member of a class read through its constructor. It
 * gives nothing this node's class could keep. A property it lacks holding a value is refused as before, and a port
 * keeps refusing a `null` one too, since there it can be a client's misspelt "clear it" (D500 ②).
 */
class UnknownNullBodiesTest {
    data class Line(val sku: String)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(Card::class, name = "card"),
        JsonSubTypes.Type(UnwrappedCard::class, name = "unwrapped"),
    )
    sealed interface Payment

    data class Card(val number: String) : Payment

    data class UnwrappedCard(
        val number: String,
        @get:JsonUnwrapped(prefix = "addr_") val address: Address,
    ) : Payment

    data class Place(val line: Line, val lines: List<Line> = emptyList(), val payment: Payment? = null)

    data class Address(
        @JsonAlias("road") val street: String,
        val city: String,
        @JsonAlias("memo") val note: String? = "default-note",
    )

    /** A command of a class read through its constructor, one of whose values is unwrapped into its object. */
    data class Move(
        val name: String,
        @JsonUnwrapped val address: Address,
        val tag: String? = "default-tag",
        val extras: Map<String, String?> = emptyMap(),
        val tree: JsonNode? = null,
    )

    data class PrefixedMove(
        val name: String,
        @get:JsonUnwrapped(prefix = "home_") val address: Address,
        val moves: List<Move> = emptyList(),
        val payment: Payment? = null,
    )

    data class NestedWrap(val label: String, @JsonUnwrapped val inner: Address)

    data class OuterWrap(val id: String, @JsonUnwrapped val mid: NestedWrap)

    @JsonIgnoreProperties("oldNote")
    data class MoveGivenUp(val name: String, @JsonUnwrapped val address: Address)

    class OpenAddress {
        var street: String = ""
        val entries: MutableMap<String, Any?> = LinkedHashMap()

        @JsonAnySetter
        fun put(key: String, value: Any?) {
            entries[key] = value
        }
    }

    data class MoveOpen(val name: String, @JsonUnwrapped val address: OpenAddress)

    class MoveSelfOpen(val name: String, @JsonUnwrapped val address: Address) {
        val entries: MutableMap<String, Any?> = LinkedHashMap()

        @JsonAnySetter
        fun put(key: String, value: Any?) {
            entries[key] = value
        }
    }

    data class MoveWithCount(val count: Int, @JsonUnwrapped val address: Address)

    data class HolderWithContextualIgnore(@JsonIgnoreProperties("tag") val move: Move)

    @JsonFormat(with = [JsonFormat.Feature.ACCEPT_CASE_INSENSITIVE_PROPERTIES])
    data class CaseInsensitiveMove(
        val name: String,
        @JsonUnwrapped val address: Address,
        val tag: String? = "default-tag",
    )

    class MoveWithBodyVar(val name: String, @JsonUnwrapped val address: Address) {
        var tag: String? = "default-tag"
    }

    data class CaseInsensitiveHolder(
        @JsonFormat(with = [JsonFormat.Feature.ACCEPT_CASE_INSENSITIVE_PROPERTIES])
        val move: MoveWithBodyVar,
    )

    data class MoveWithDynamicAmount(val amount: Any, @JsonUnwrapped val address: Address)

    data class Placed(val sku: String)

    class Order

    private val model = aggregate<Order>("shop", "order") {
        initial { Order() }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.line.sku)) }
        decide<Move>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.name)) }
        decide<PrefixedMove>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.name)) }
        decide<OuterWrap>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.id)) }
        decide<MoveGivenUp>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.name)) }
        decide<MoveOpen>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.name)) }
        decide<MoveWithDynamicAmount>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.address.street)) }
        evolve<Placed> { }
    }

    private fun wire(json: String): CommandWire = ClusterCodec.wire(
        model,
        Command("c-1", "r-1", model.type.ref("t", "o-1"), Place(Line("s"))),
    ).copyWith(body = ClusterCodec.mapper.readTree(json))

    private fun <T : Any> wireOf(command: T, json: String): CommandWire = ClusterCodec.wire(
        model,
        Command("c-2", "r-2", model.type.ref("t", "o-2"), command),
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
    fun `an unknown property holding null beside an unwrapped value of a class read through its constructor is absent`() {
        val move = Move("n", Address("s", "c"))
        // Unknown null last, first, and in both Tree and Bytes decodes.
        listOf(
            """{"name":"n","street":"s","city":"c","future":null}""",
            """{"future":null,"name":"n","street":"s","city":"c"}""",
        ).forEach { json ->
            val treeRead = ClusterCodec.command(model, wireOf(move, json)) as WireCommand.Of
            treeRead.command.body.assert().isEqualTo(move)

            val bytesRead = CommandBodies(ClusterCodec.mapper, unknownNullIsAbsent = true)
                .decode(CommandBody.Bytes(json.toByteArray()), Move::class.java) as Decoded
            bytesRead.value.assert().isEqualTo(move)
        }

        // Prefixed unwrapped, nested list of unwrapped, and polymorphic subtype with unwrapped.
        val prefixed = PrefixedMove(
            name = "n",
            address = Address("s", "c"),
            moves = listOf(Move("m", Address("a", "b"))),
            payment = UnwrappedCard("4111", Address("p", "q")),
        )
        val nestedJson = """{"future":null,"name":"n","home_street":"s","home_city":"c","home_future":null,""" +
            """"moves":[{"name":"m","street":"a","city":"b","extra":null}],""" +
            """"payment":{"kind":"unwrapped","number":"4111","addr_street":"p","addr_city":"q","cvv":null}}"""
        val prefixedRead = ClusterCodec.command(model, wireOf(prefixed, nestedJson)) as WireCommand.Of
        prefixedRead.command.body.assert().isEqualTo(prefixed)

        // Nested @JsonUnwrapped (OuterWrap -> NestedWrap -> Address).
        val outer = OuterWrap("o-1", NestedWrap("lbl", Address("s", "c")))
        val outerJson = """{"id":"o-1","label":"lbl","street":"s","city":"c","future":null}"""
        val outerRead = ClusterCodec.command(model, wireOf(outer, outerJson)) as WireCommand.Of
        outerRead.command.body.assert().isEqualTo(outer)
    }

    private fun <T : Any> malformed(command: T, json: String): List<Violation> =
        (ClusterCodec.command(model, wireOf(command, json)) as WireCommand.Malformed).error.violations

    private fun <T : Any> accepted(command: T, json: String): Any =
        (ClusterCodec.command(model, wireOf(command, json)) as WireCommand.Of).command.body

    @Test
    fun `beside an unwrapped value, non-null unknowns, null for required fields, and duplicates are refused`() {
        val move = Move("n", Address("s", "c"))
        val between = CommandBodies(ClusterCodec.mapper, unknownNullIsAbsent = true)
        fun undecodable(json: String): List<Violation> =
            (between.decode(CommandBody.Bytes(json.toByteArray()), Move::class.java) as Undecodable).violations

        // Unknown non-null (primitive, object of nulls, array of nulls) is still refused with exact path.
        malformed(move, """{"name":"n","street":"s","city":"c","future":"v"}""")
            .assert().containsExactly(unknown("future"))
        malformed(move, """{"name":"n","street":"s","city":"c","gift":{"a":null}}""")
            .assert().containsExactly(unknown("gift"))
        malformed(move, """{"name":"n","street":"s","city":"c","tags":[null]}""")
            .assert().containsExactly(unknown("tags"))

        val prefixed = PrefixedMove("n", Address("s", "c"))
        val badNestedJson = """{"name":"n","home_street":"s","home_city":"c",""" +
            """"moves":[{"name":"m","street":"a","city":"b","bad":"x"}]}"""
        malformed(prefixed, badNestedJson).assert().containsExactly(unknown("moves[0].bad"))

        // Known non-null own or unwrapped property (including @JsonAlias) given null is still refused as wrong-kind.
        val requiredNull = Violation.of("name", "wrong-kind", "A value is required, given null.")
        undecodable("""{"name":null,"street":"s","city":"c"}""").assert().containsExactly(requiredNull)
        undecodable("""{"name":"n","street":null,"city":"c"}""").assert()
            .containsExactly(Violation.of("street", "wrong-kind", "A value is required, given null."))
        val aliasJson = """{"name":"n","road":"s","city":"c","future":null}"""
        val aliasRead = between.decode(CommandBody.Bytes(aliasJson.toByteArray()), Move::class.java) as Decoded
        aliasRead.value.assert().isEqualTo(move)
        // Port and inter-node decode agree on null sent via @JsonAlias on an unwrapped non-null creator property.
        val aliasNullBytes = CommandBody.Bytes("""{"name":"n","road":null,"city":"c"}""".toByteArray())
        val portAliasNull = (CommandBodies(ClusterCodec.mapper).decode(aliasNullBytes, Move::class.java) as Undecodable)
            .violations
        undecodable("""{"name":"n","road":null,"city":"c"}""").assert().isEqualTo(portAliasNull)

        // Duplicate unknown null in Bytes is still refused as duplicate-property.
        undecodable("""{"name":"n","street":"s","city":"c","future":null,"future":null}""").assert()
            .containsExactly(Violation.of("future", "duplicate-property", "Given more than once in its object."))
    }

    @Test
    fun `beside an unwrapped value, nullable defaults, aliases, maps, given-up names, and any-setters keep their rules`() {
        val move = Move("n", Address("s", "c"))
        val between = CommandBodies(ClusterCodec.mapper, unknownNullIsAbsent = true)

        // Nullable unwrapped property with @JsonAlias given explicit null still clears default (not dropped as unknown).
        val aliasNoteBytes = CommandBody.Bytes("""{"name":"n","street":"s","city":"c","memo":null}""".toByteArray())
        val aliasNote = (between.decode(aliasNoteBytes, Move::class.java) as Decoded).value as Move
        aliasNote.address.note.assert().isNull()

        // Known nullable defaulted properties, Map entries, and JsonNode keep explicit null values.
        val explicitNullJson = """{"name":"n","street":"s","city":"c","tag":null,"note":null,""" +
            """"extras":{"k":null},"tree":{"a":null},"future":null}"""
        val decoded = accepted(move, explicitNullJson) as Move
        decoded.tag.assert().isNull()
        decoded.address.note.assert().isNull()
        decoded.extras.assert().isEqualTo(mapOf("k" to null))
        decoded.tree!!.get("a").isNull.assert().isTrue()

        // @JsonIgnoreProperties given-up name beside @JsonUnwrapped: null accepted, non-null refused.
        val givenUp = MoveGivenUp("n", Address("s", "c"))
        accepted(givenUp, """{"name":"n","street":"s","city":"c","oldNote":null,"extra":null}""")
            .assert().isEqualTo(givenUp)
        malformed(givenUp, """{"name":"n","street":"s","city":"c","oldNote":"gift"}""")
            .assert().containsExactly(unknown("oldNote"))

        // Unwrapped member with @JsonAnySetter still receives null entries.
        val open = MoveOpen("n", OpenAddress())
        val openRead = accepted(open, """{"name":"n","street":"s","other":null}""") as MoveOpen
        openRead.address.street.assert().isEqualTo("s")
        openRead.address.entries.assert().isEqualTo(mapOf("other" to null))

        // Enclosing class with @JsonAnySetter beside @JsonUnwrapped still receives null entries.
        val selfOpenBytes = CommandBody.Bytes("""{"name":"n","street":"s","city":"c","other":null}""".toByteArray())
        val selfOpen = (between.decode(selfOpenBytes, MoveSelfOpen::class.java) as Decoded).value as MoveSelfOpen
        selfOpen.entries.assert().isEqualTo(mapOf("other" to null))
    }

    @Test
    fun `contextual property ignoral, non-object JSON, and out-of-range relocation work beside an unwrapped value`() {
        val move = Move("n", Address("s", "c"))
        val between = CommandBodies(ClusterCodec.mapper, unknownNullIsAbsent = true)

        val holderBytes = CommandBody.Bytes(
            """{"move":{"name":"n","street":"s","city":"c","future":null}}""".toByteArray(),
        )
        val holder = (between.decode(holderBytes, HolderWithContextualIgnore::class.java) as Decoded)
            .value as HolderWithContextualIgnore
        holder.move.assert().isEqualTo(move)

        (between.decode(CommandBody.Bytes("\"not-an-object\"".toByteArray()), Move::class.java) as Undecodable)
            .violations.assert().isNotEmpty()

        val overflowBytes = CommandBody.Bytes(
            """{"count":3000000000,"street":"s","city":"c","future":null}""".toByteArray(),
        )
        (between.decode(overflowBytes, MoveWithCount::class.java) as Undecodable)
            .violations.assert().containsExactly(
                Violation.of("count", "out-of-range", "Out of range: -2147483648 to 2147483647."),
            )
    }

    @Test
    fun `case-insensitive unwrapped classes keep explicit null and tree decodes preserve scale-0 decimals`() {
        val port = CommandBodies(ClusterCodec.mapper)
        val between = CommandBodies(ClusterCodec.mapper, unknownNullIsAbsent = true)

        // Class-level @JsonFormat(ACCEPT_CASE_INSENSITIVE_PROPERTIES): "TAG": null clears default, "FUTURE": null absent.
        val classCiBytes = CommandBody.Bytes("""{"NAME":"n","street":"s","city":"c","TAG":null}""".toByteArray())
        val portCi = (port.decode(classCiBytes, CaseInsensitiveMove::class.java) as Decoded)
            .value as CaseInsensitiveMove
        portCi.tag.assert().isNull()

        val fwdCiBytes = CommandBody.Bytes(
            """{"NAME":"n","street":"s","city":"c","TAG":null,"FUTURE":null}""".toByteArray(),
        )
        val fwdCi = (between.decode(fwdCiBytes, CaseInsensitiveMove::class.java) as Decoded)
            .value as CaseInsensitiveMove
        fwdCi.assert().isEqualTo(portCi)

        // Property-level @JsonFormat(ACCEPT_CASE_INSENSITIVE_PROPERTIES) on a holder of a class with body var.
        val propCiPortBytes = CommandBody.Bytes(
            """{"move":{"name":"n","street":"s","city":"c","TAG":null}}""".toByteArray(),
        )
        val propCiPort = (port.decode(propCiPortBytes, CaseInsensitiveHolder::class.java) as Decoded)
            .value as CaseInsensitiveHolder
        propCiPort.move.tag.assert().isNull()

        val propCiBytes = CommandBody.Bytes(
            """{"move":{"name":"n","street":"s","city":"c","TAG":null,"FUTURE":null}}""".toByteArray(),
        )
        val propCi = (between.decode(propCiBytes, CaseInsensitiveHolder::class.java) as Decoded)
            .value as CaseInsensitiveHolder
        propCi.move.tag.assert().isNull()

        // Tree-decoded forward preserves WholeDecimals scale-0 BigDecimal on Any/Number properties beside @JsonUnwrapped.
        val decimalCmd = MoveWithDynamicAmount(BigDecimal("15"), Address("s", "c"))
        val decimalJson = """{"amount":1.5e1,"street":"s","city":"c","future":null}"""
        val decimalRead = accepted(decimalCmd, decimalJson) as MoveWithDynamicAmount
        decimalRead.amount.assert().isEqualTo(BigDecimal("15"))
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

    @Test
    fun `a port refuses an unknown property holding null, as it refuses any its command lacks`() {
        val body = CommandBody.Bytes("""{"line":{"sku":"s"},"giftNote":null}""".toByteArray())

        val read = CommandBodies(ClusterCodec.mapper).decode(body, Place::class.java) as Undecodable

        read.violations.assert().containsExactly(unknown("giftNote"))

        val unwrappedBody = CommandBody.Bytes("""{"name":"n","street":"s","city":"c","future":null}""".toByteArray())
        val unwrappedRead = CommandBodies(ClusterCodec.mapper).decode(unwrappedBody, Move::class.java) as Undecodable
        unwrappedRead.violations.assert().containsExactly(unknown("future"))
    }
}
