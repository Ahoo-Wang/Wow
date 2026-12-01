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

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes

/**
 * A write-only value that is not null is refused wherever a scheduled command holds it, named by its path: an item of
 * a list, a map's value, an unwrapped value's member, a polymorphic value's, a property marked on the interface it
 * overrides, one renamed, one of a value class, and a value that is empty, `false` or `0`, which is no less a value.
 */
class ScheduledWriteOnlyPathsTest {
    /** Places an order that schedules a command carrying [payload]. */
    data class Place(val payload: Any)

    data class Placed(val at: Long)

    data class Carry(val payload: Any)

    data class Line(val sku: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String?)

    data class Secret(val label: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val code: String)

    /** A secret unwrapped into its holder. */
    class Wrapped {
        var tag: String = "t"

        @JsonUnwrapped
        var secret: Secret = Secret("vault", "4711")
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"))
    sealed interface Means

    data class Card(
        val last4: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val cvv: String,
    ) : Means

    data class Pay(val means: Means)

    /** A code whose write-only mark is on the interface's getter. */
    interface Guarded {
        @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val code: String
    }

    data class Gate(val name: String, override val code: String) : Guarded

    data class Renamed(@param:JsonProperty("p", access = JsonProperty.Access.WRITE_ONLY) val pin: String)

    @JvmInline
    value class Pin(val digits: String)

    /**
     * A value class's write-only property, its mark on both the parameter and the property (Kotlin's default target).
     * Marked on the parameter alone (`@param:`), Wow's JSON writes it, in a schedule's stored command as everywhere else.
     */
    data class Valued(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: Pin)

    data class Armed(@param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val armed: Boolean)

    data class Tries(@param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val tries: Int)

    class Order(val id: String)

    private val model = aggregate<Order>("test", "order") {
        initial { Order(it.id) }
        decide<Place>(Creation.REQUIRED) { _, body ->
            schedule("carry", ScheduleRule.after(30.minutes), Carry(body.payload))
            Decision.events(Placed(0))
        }
        decide<Carry> { _, _ -> Decision.NoOp }
        evolve<Placed> { }
    }
    private val log = InMemoryEventLog(partitions = 1)
    private val kernel = Kernel(log)

    /** Each payload, the path its write-only value is named by, and the value no message may show. */
    private val rows: List<Triple<Any, String, String?>> = listOf(
        Triple(listOf(Line("a", null), Line("b", "1234")), "payload[1].pin", "1234"),
        Triple(mapOf("door" to Secret("vault", "4711")), "payload.door.code", "4711"),
        Triple(Wrapped(), "payload.code", "4711"),
        Triple(Pay(Card("4242", "321")), "payload.means.cvv", "321"),
        Triple(Gate("north", "8642"), "payload.code", "8642"),
        Triple(Renamed("5555"), "payload.p", "5555"),
        Triple(Valued(Pin("7777")), "payload.pin", "7777"),
        Triple(Secret("vault", ""), "payload.code", null),
        Triple(Armed(false), "payload.armed", null),
        Triple(Tries(0), "payload.tries", null),
    )

    @Test
    fun `a write-only value is named by its path wherever the command holds it, its value never`() = runTest {
        val found = rows.mapIndexed { index, (payload, _, _) ->
            val ref = model.type.ref("t", "o-$index")
            val failure = runCatching { kernel.execute(model, Command("c-$index", "r-$index", ref, Place(payload))) }
                .exceptionOrNull()
            log.read(ref).toList().assert().describedAs("$payload").isEmpty()
            failure
        }

        rows.zip(found).forEach { (row, failure) ->
            val (payload, path, value) = row
            failure.assert().describedAs("$payload").isInstanceOf(Misuse.Argument::class.java)
            failure!!.message.assert().describedAs("$payload").contains("test.order.Carry", "at $path")
            value?.let { failure.message.assert().describedAs("$payload").doesNotContain(it) }
        }
    }
}
