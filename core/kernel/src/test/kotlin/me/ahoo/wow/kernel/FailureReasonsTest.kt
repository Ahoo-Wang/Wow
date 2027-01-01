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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.subscription.FailureDescriber
import me.ahoo.wow.spi.subscription.FailureDescription
import org.junit.jupiter.api.Test
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.exc.StreamReadException
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.json.JsonMapper
import kotlin.time.Duration.Companion.seconds

/**
 * #6588: the reason a parked aggregate records is the failure's class and what is known of it without its message,
 * which may quote a value: a description built from the failure's structured fields, or a message written for a
 * caller.
 */
class FailureReasonsTest {
    data class Card(val holder: String, val digits: Int)

    data class Prices(val prices: Map<String, Int>)

    data class Wallet(val cards: List<Card>)

    data class Named(@param:JsonProperty("first name") val first: Int)

    /** Takes any name it has no property of, as a number. */
    class Balances(val total: Int) {
        private val more = mutableMapOf<String, Int>()

        @JsonAnySetter
        fun put(name: String, value: Int) = more.set(name, value)
    }

    private val reasons = FailureReasons.DEFAULT

    private fun failureOf(block: () -> Unit): Exception = runCatching(block).exceptionOrNull() as Exception

    @Test
    fun `a failure no describer knows should be its class name alone, its message left out`() {
        reasons.reasonOf(IllegalStateException("The card 4111 1111 1111 1111 is refused.")).assert()
            .isEqualTo("java.lang.IllegalStateException")
        FailureClassification.DEFAULT.reasonOf(IllegalArgumentException("alice@example.com")).assert()
            .isEqualTo("java.lang.IllegalArgumentException")
    }

    @Test
    fun `a message written for a caller should be kept as it is`() {
        reasons.reasonOf(WowProblemException("wow.command.busy", 429, RetryAdvice.SAME_REQUEST, 1.seconds, "Busy."))
            .assert().isEqualTo("me.ahoo.wow.api.problem.WowProblemException: Busy.")
        reasons.reasonOf(RejectedException(Rejection.of("out-of-stock", "Only 2 left."))).assert()
            .isEqualTo("me.ahoo.wow.api.decide.RejectedException: Only 2 left.")
        val handling = HandlingRejectedException(ErrorInfo("shop.order.closed", "Closed."), "shop.order.closed Closed.")
        reasons.reasonOf(handling).assert()
            .isEqualTo("me.ahoo.wow.kernel.HandlingRejectedException: shop.order.closed Closed.")
        // A blank one is no description.
        reasons.reasonOf(RejectedException(Rejection.of("out-of-stock", " "))).assert()
            .isEqualTo("me.ahoo.wow.api.decide.RejectedException")
    }

    @Test
    fun `a property Jackson cannot read should be named by its path and the type it read as, not its value`() {
        val digits = failureOf {
            WowJson.mapper.treeToValue(
                WowJson.mapper.readTree("""{"holder":"Alice Smith","digits":"4111 1111 1111 1111"}"""),
                Card::class.java,
            )
        }
        reasons.reasonOf(digits).assert()
            .isEqualTo("tools.jackson.databind.exc.MismatchedInputException: cannot read 'digits' as int")
        // A map's key is data, even one a name would take: written {key}.
        val price = failureOf { WowJson.mapper.readValue("""{"prices":{"alice":"many"}}""", Prices::class.java) }
        reasons.reasonOf(price).assert().contains("cannot read 'prices.{key}' as").doesNotContain("alice")
    }

    @Test
    fun `a name a JsonAnySetter takes should be a key, as a map's is, and a property of its class named`() {
        val mismatch = "tools.jackson.databind.exc.MismatchedInputException"
        val taken = failureOf { WowJson.mapper.readValue("""{"total":1,"alice":"many"}""", Balances::class.java) }
        reasons.reasonOf(taken).assert().isEqualTo("$mismatch: cannot read '{key}' as int")
        val own = failureOf { WowJson.mapper.readValue("""{"total":"many","alice":1}""", Balances::class.java) }
        reasons.reasonOf(own).assert().isEqualTo("$mismatch: cannot read 'total' as int")
    }

    /** Read by a reader of its own, which tells the entry that it could not read. */
    @JsonDeserialize(using = Tally.Reader::class)
    class Tally(val first: Int) {
        class Reader : ValueDeserializer<Tally>() {
            override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Tally {
                val name = p.nextName()
                p.nextToken()
                return try {
                    Tally(ctxt.readValue(p, Int::class.java))
                } catch (failure: JacksonException) {
                    throw JacksonException.wrapWithPath(failure, Tally::class.java, name)
                }
            }
        }
    }

    /** Read by a builder, which takes a map. */
    @JsonDeserialize(builder = Built.Builder::class)
    class Built(val sum: Int) {
        class Builder {
            private var sum = 0

            fun withCounts(counts: Map<String, Int>): Builder = apply { sum = counts.values.sum() }

            fun build(): Built = Built(sum)
        }
    }

    class Parent(val name: String = "", @get:JsonUnwrapped(prefix = "child.") val child: Prices? = null)

    @Test
    fun `a caller's key should be in no reason, whichever way the class that is given it is read`() {
        listOf(
            Tally::class.java to """{"alice":"many"}""",
            Built::class.java to """{"counts":{"alice":"many"}}""",
            Parent::class.java to """{"child.prices":{"alice":"many"}}""",
        ).forEach { (type, json) ->
            reasons.reasonOf(failureOf { WowJson.mapper.readValue(json, type) }).assert().describedAs(type.name)
                .contains("{key}' as").doesNotContain("alice")
        }
    }

    /** Its getter throws as it is written, and no reader has it: writing alone declares its name. */
    class Computed(val id: String) {
        val shown: String get() = error("alice@example.com")
    }

    class ComputedItems(val items: List<Computed>)

    class ComputedByName(val named: Map<String, Computed>)

    /** Writes each entry as a property of its own. */
    class ComputedEntries(entries: Map<String, Computed>) {
        @get:JsonAnyGetter
        val more: Map<String, Computed> = entries
    }

    /** Written by a serializer of its own, which tells the entry that it could not write. */
    @JsonSerialize(using = Ledger.Writer::class)
    class Ledger(val entries: Map<String, Computed>) {
        class Writer : ValueSerializer<Ledger>() {
            override fun serialize(value: Ledger, gen: JsonGenerator, ctxt: SerializationContext) {
                gen.writeStartObject()
                value.entries.forEach { (name, entry) ->
                    gen.writeName(name)
                    try {
                        ctxt.writeValue(gen, entry)
                    } catch (failure: JacksonException) {
                        throw JacksonException.wrapWithPath(failure, value, name)
                    }
                }
                gen.writeEndObject()
            }
        }
    }

    private fun reasonOfWriting(body: Any): String =
        reasons.reasonOf(failureOf { WowJson.mapper.writeValueAsString(body) })

    @Test
    fun `a computed property that cannot be written should be named, at the root and in a list's item`() {
        reasonOfWriting(Computed("a")).assert().contains(": unreadable 'shown'").doesNotContain("alice")
        reasonOfWriting(ComputedItems(listOf(Computed("a")))).assert().contains(": unreadable 'items[0].shown'")
            .doesNotContain("alice")
    }

    @Test
    fun `a key whose value cannot be written should be in no reason, a map's or one a JsonAnyGetter gives`() {
        val entries = mapOf("alice" to Computed("a"))
        reasonOfWriting(ComputedByName(entries)).assert().contains(": unreadable 'named.{key}.shown'")
            .doesNotContain("alice")
        reasonOfWriting(ComputedEntries(entries)).assert().contains(": unreadable '").contains("{key}.shown'")
            .doesNotContain("alice")
    }

    @Test
    fun `a name that a class's own serializer tells should be a key`() {
        reasonOfWriting(Ledger(mapOf("alice" to Computed("a")))).assert().contains(": unreadable '{key}.shown'")
            .doesNotContain("alice")
    }

    @Test
    fun `a name in an object a failure does not tell should be a key`() {
        val untold = MismatchedInputException.from(null, Int::class.java, "alice").apply {
            prependPath(JacksonException.Reference(null, "alice"))
            prependPath(JacksonException.Reference(Prices::class.java, "prices"))
        }
        reasons.reasonOf(untold).assert()
            .isEqualTo("tools.jackson.databind.exc.MismatchedInputException: cannot read 'prices.{key}' as int")
        val root = MismatchedInputException.from(null, Int::class.java, "alice").apply {
            prependPath(JacksonException.Reference(null, "alice"))
        }
        reasons.reasonOf(root).assert().contains("cannot read '{key}' as int").doesNotContain("alice")
    }

    @Test
    fun `an array's item should be named by its index, and a property no name fits as a key`() {
        val item = failureOf {
            WowJson.mapper.readValue("""{"cards":[{"holder":"a","digits":"x"}]}""", Wallet::class.java)
        }
        reasons.reasonOf(item).assert().endsWith(": cannot read 'cards[0].digits' as int")
        val spaced = failureOf { WowJson.mapper.readValue("""{"first name":"alice"}""", Named::class.java) }
        reasons.reasonOf(spaced).assert().endsWith(": cannot read '{key}' as int")
        // Without the type it read as, or the place it failed at, what is known is said.
        reasons.reasonOf(MismatchedInputException.from(null, null as Class<*>?, "alice")).assert()
            .isEqualTo("tools.jackson.databind.exc.MismatchedInputException: cannot read")
        reasons.reasonOf(StreamReadException(null, "alice")).assert()
            .isEqualTo("tools.jackson.core.exc.StreamReadException: unreadable")
    }

    @Test
    fun `text that does not parse, or an unknown property, should be told where, never what`() {
        val malformed = failureOf { WowJson.mapper.readTree("""{"email": alice.smith@example.com}""") }
        reasons.reasonOf(malformed).assert().startsWith(malformed.javaClass.name + ": malformed json at line 1 column ")
            .doesNotContain("alice")
        val strict = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build()
        val unknown = failureOf { strict.readValue("""{"holder":"a","digits":1,"pin":1234}""", Card::class.java) }
        reasons.reasonOf(unknown).assert()
            .isEqualTo("tools.jackson.databind.exc.UnrecognizedPropertyException: unknown property 'pin'")
    }

    @Test
    fun `a cause should follow as caused by, at most three, each with what is known of it`() {
        val digits = failureOf {
            WowJson.mapper.treeToValue(WowJson.mapper.readTree("""{"holder":"a","digits":"x"}"""), Card::class.java)
        } as RuntimeException
        val order = AggregateType("shop", "order").ref("t", "o-1")
        val unreadable = UnreadableEventException(order, 2, "shop.order.Placed", 1, digits)
        reasons.reasonOf(unreadable).assert().isEqualTo(
            "me.ahoo.wow.kernel.UnreadableEventException: event 'shop.order.Placed' revision 1 not readable; " +
                "caused by tools.jackson.databind.exc.MismatchedInputException: cannot read 'digits' as int",
        )
        // An event's name a description does not take, too long or holding a space, is left out; the rest stays.
        listOf("shop.order." + "Placed".repeat(25), "shop order.Placed").forEach { name ->
            reasons.reasonOf(UnreadableEventException(order, 2, name, 1, digits)).assert().startsWith(
                "me.ahoo.wow.kernel.UnreadableEventException: event revision 1 not readable; caused by ",
            )
        }
        // Undescribed, its causes follow its class name; a fifth link is not named.
        val fifth = Error("d", Error("e"))
        val deep = IllegalStateException("a", IllegalStateException("b", IllegalArgumentException("c", fifth)))
        reasons.reasonOf(deep).assert().isEqualTo(
            "java.lang.IllegalStateException: caused by java.lang.IllegalStateException; caused by " +
                "java.lang.IllegalArgumentException; caused by java.lang.Error",
        )
        val timeout = HandlerTimeoutException("Board.onOrder", order, 1, 2.seconds)
        reasons.reasonOf(timeout).assert()
            .isEqualTo("me.ahoo.wow.kernel.HandlerTimeoutException: timed out after 2000 ms")
        val newerRev = EventRevisionException("shop.order.Placed", found = 3, known = 2)
        reasons.reasonOf(newerRev).assert().isEqualTo(
            "me.ahoo.wow.kernel.EventRevisionException: event 'shop.order.Placed' revision 3 " +
                "is newer than revision 2 this model reads",
        )
        val unknownEvent = UnknownEventException(AggregateType("shop", "order"), "shop.order.Frozen")
        reasons.reasonOf(unknownEvent).assert().isEqualTo(
            "me.ahoo.wow.kernel.UnknownEventException: event 'shop.order.Frozen' is unknown in 'shop.order'",
        )
        reasons.reasonOf(UnreadableEventException(order, 2, "shop.order.Placed", 3, newerRev)).assert().isEqualTo(
            "me.ahoo.wow.kernel.UnreadableEventException: event 'shop.order.Placed' revision 3 not readable; " +
                "caused by me.ahoo.wow.kernel.EventRevisionException: event 'shop.order.Placed' revision 3 " +
                "is newer than revision 2 this model reads",
        )
    }

    private fun quoting(secret: String): RuntimeException = failureOf {
        WowJson.mapper.readValue("""{"holder":"a","digits":"$secret"}""", Card::class.java)
    } as RuntimeException

    /** Every message [failure] holds, itself, its causes and what is suppressed in them. */
    private fun messagesOf(failure: Throwable?): List<String> = failure?.let {
        listOf(it.message.orEmpty()) + messagesOf(it.cause) + it.suppressed.flatMap(::messagesOf)
    }.orEmpty()

    @Test
    fun `the log should take a failure a describer knows without its messages, wherever it stands`() {
        val secret = "4111-1111"
        val described = quoting(secret)
        messagesOf(described).joinToString().assert().contains(secret)
        val order = AggregateType("shop", "order").ref("t", "o-1")
        listOf(
            described,
            IllegalStateException("Reading $secret failed.", described),
            IllegalStateException("The handler failed on $secret.").apply { addSuppressed(described) },
            IllegalStateException(
                "a",
                IllegalStateException("b").apply { addSuppressed(RuntimeException(secret, described)) }
            ),
            WowProblemException(
                "wow.command.failed",
                500,
                RetryAdvice.NONE,
                null,
                "It failed on $secret.",
                cause = described,
            ),
            UnreadableEventException(order, 2, "shop.order.Placed", 1, described),
        ).forEach { failure ->
            val logged = reasons.forLog(failure)
            messagesOf(logged).assert().describedAs("$failure").noneMatch { secret in it }
            logged.message.assert().isEqualTo(failure.javaClass.name)
            logged.stackTrace.assert().isEqualTo(failure.stackTrace)
            messagesOf(logged).assert().contains(described.javaClass.name)
            FailureClassification.DEFAULT.forLog(failure).message.assert().isEqualTo(failure.javaClass.name)
        }
    }

    @Test
    fun `the log should take a failure no describer knows as it is, one that only names its cause among them`() {
        val order = AggregateType("shop", "order").ref("t", "o-1")
        val upgrade = IllegalStateException("upgrade invariant broken")
        val looped = IllegalStateException("a").apply { addSuppressed(IllegalStateException("b", this)) }
        listOf(
            IllegalStateException("payment gateway down", IllegalArgumentException("no route")),
            UnreadableEventException(order, 2, "shop.order.Placed", 1, upgrade),
            PeerUpgradeException("shop.order.Placed", Card::class.java, 1, upgrade),
            RejectedException(Rejection.of("shop.order.closed", "The order is closed.")),
            looped,
        ).forEach { reasons.forLog(it).assert().isSameAs(it) }
    }

    @Test
    fun `the application's describers should tell what the log takes without its messages, and so should too many`() {
        val own = FailureReasons.of(
            listOf(
                FailureDescriber { failure ->
                    FailureDescription.of(FailureDescription.code(1)).takeIf { failure is NoSuchElementException }
                },
            ),
        )
        val known = NoSuchElementException("customer alice")
        own.forLog(known).message.assert().isEqualTo("java.util.NoSuchElementException")
        reasons.forLog(known).assert().isSameAs(known)
        // More than is looked at: what is behind the bound may quote a value.
        val wide = IllegalStateException("wide").apply { repeat(100) { addSuppressed(IllegalStateException("$it")) } }
        reasons.forLog(wide).message.assert().isEqualTo("java.lang.IllegalStateException")
    }

    @Test
    fun `the application's describers should come first, and one that throws should describe nothing`() {
        val first = FailureDescriber { FailureDescription.of(FailureDescription.code(1)) }
        val failing = FailureDescriber { error("broken") }
        FailureReasons.of(listOf(first)).reasonOf(IllegalStateException("x")).assert()
            .isEqualTo("java.lang.IllegalStateException: 1")
        FailureReasons.of(listOf(failing)).reasonOf(IllegalStateException("x")).assert()
            .isEqualTo("java.lang.IllegalStateException")
        FailureReasons.of(listOf(failing, first)).reasonOf(IllegalStateException("x")).assert()
            .isEqualTo("java.lang.IllegalStateException: 1")
        FailureClassification.of(reasons = FailureReasons.of(listOf(first))).reasonOf(IllegalStateException("x"))
            .assert().endsWith(": 1")
    }

    @Test
    fun `a describer that throws an error should describe nothing, as one that throws an exception`() {
        val first = FailureDescriber { FailureDescription.of(FailureDescription.code(1)) }
        listOf(
            NotImplementedError("TODO"),
            StackOverflowError("deep"),
            kotlinx.coroutines.CancellationException("its own withTimeout")
        ).forEach { error ->
            val failing = FailureDescriber { throw error }
            FailureReasons.of(listOf(failing)).reasonOf(IllegalStateException("x")).assert()
                .describedAs(error.javaClass.name).isEqualTo("java.lang.IllegalStateException")
            FailureReasons.of(listOf(failing, first)).reasonOf(IllegalStateException("x")).assert()
                .describedAs(error.javaClass.name).isEqualTo("java.lang.IllegalStateException: 1")
        }
    }

    @Test
    fun `a reason should be at most a thousand characters`() {
        val long = WowProblemException("wow.command.failed", 500, RetryAdvice.NONE, null, "x".repeat(2_000))
        reasons.reasonOf(long).length.assert().isEqualTo(FailureReasons.MAX_LENGTH)
    }

    @Test
    fun `a reason should not split a UTF-16 surrogate pair across MAX_LENGTH (#9313)`() {
        val prefix = "${RejectedException::class.java.name}: "
        val message = "x".repeat(FailureReasons.MAX_LENGTH - prefix.length - 1) + "\uD83D\uDE00"
        val reason = reasons.reasonOf(RejectedException(Rejection.of("err", message)))
        reason.assert().isEqualTo(prefix + "x".repeat(FailureReasons.MAX_LENGTH - prefix.length - 1))
        runCatching { reason.encodeToByteArray(throwOnInvalidSequence = true) }.isSuccess.assert().isTrue()
        WowJson.mapper.writeValueAsBytes(mapOf("reason" to reason)).decodeToString().assert().doesNotContain("\\uD83D")
    }
}
