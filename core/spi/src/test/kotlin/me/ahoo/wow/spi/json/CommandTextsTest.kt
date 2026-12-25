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
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.spi.call.OutgoingCall
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeKind
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize

/**
 * A command's body in a text (#7658): [CommandTexts.describe] where a message shows it, and never in a `toString`.
 */
class CommandTextsTest {
    /** A command with a write-only value, which its target reads and no read answers. */
    data class Unlock(val locker: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String)

    /** A command holding a value the query subsystem masks. */
    data class Register(val name: String, @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val phone: String)

    /** A body whose getter throws. */
    class Throwing {
        @Suppress("unused")
        val broken: String get() = error("not readable")
    }

    /** A body whose getter is not written yet: it throws a NotImplementedError, an Error Jackson lets through. */
    class Draft {
        @Suppress("unused")
        val total: Int get() = TODO()
    }

    /** A body whose own serializer throws, which Jackson lets through at the root unwrapped. */
    @JsonSerialize(using = Failing::class)
    class Custom

    class Failing : ValueSerializer<Custom>() {
        override fun serialize(value: Custom, gen: JsonGenerator, ctxt: SerializationContext): Unit =
            error("cannot write")
    }

    /** A body whose getter meets the JVM's own failure, which no text takes the place of. */
    class Exhausted {
        @Suppress("unused")
        val all: String get() = throw OutOfMemoryError("exhausted")
    }

    /** A body whose getter overflows the stack: non-fatal, so described by class name alone. */
    class Overflowing {
        @Suppress("unused")
        val deep: String get() = throw StackOverflowError("stack-marker")
    }

    /** A body that holds itself through another: a cycle. */
    class Node {
        @Suppress("unused")
        var next: Node? = null
    }

    @Test
    fun `a body is its class's simple name and its JSON as Wow writes it, a write-only value left out`() {
        CommandTexts.describe(Unlock("l-1", "1234")).assert().isEqualTo("""Unlock {"locker":"l-1"}""")
        CommandTexts.describe(Unlock("l-1", "1234"), fullName = true).assert()
            .isEqualTo("""${Unlock::class.java.name} {"locker":"l-1"}""")
    }

    @Test
    fun `a sensitive value is written as Wow's JSON writes it, its masks being a read's`() {
        CommandTexts.describe(Register("ann", "555-0100")).assert()
            .isEqualTo("""Register {"name":"ann","phone":"555-0100"}""")
    }

    @Test
    fun `a body Wow's JSON cannot write is named by its class's full name, never its toString or a failure`() {
        CommandTexts.describe(Throwing()).assert().isEqualTo(Throwing::class.java.name)
        val cycle = Node().also { first -> first.next = Node().also { it.next = first } }
        CommandTexts.describe(cycle).assert().isEqualTo(Node::class.java.name)
        CommandTexts.describe(cycle, fullName = true).assert().isEqualTo(Node::class.java.name)
        CommandTexts.describe(Draft()).assert().isEqualTo(Draft::class.java.name)
        CommandTexts.describe(Custom()).assert().isEqualTo(Custom::class.java.name)
        CommandTexts.describe(Overflowing()).assert().isEqualTo(Overflowing::class.java.name)
        assertThrownBy<OutOfMemoryError> { CommandTexts.describe(Exhausted()) }.hasMessage("exhausted")
    }

    @Test
    fun `an envelope and an outgoing call name their command by its type, never its body`() {
        val ref = AggregateType("shop", "locker").ref("t", "l-1")
        val command = Command("c-1", "r-1", ref, Unlock("l-1", "1234"), causation = Causation("root", "up"))
        val texts = listOf(
            OutgoingCall.of("shop.locker.Unlock", command).toString(),
            Envelope.of(EnvelopeKind.COMMAND, "c-1", "shop.locker.Unlock", CommandBodyJson.tree(command.body))
                .toString(),
        )
        texts.forEach { text ->
            text.assert().doesNotContain("1234").doesNotContain("l-1\"")
        }
        texts[0].assert().contains("body=${Unlock::class.java.name}")
        texts[1].assert().isEqualTo("Envelope(kind=command, id=c-1, type=shop.locker.Unlock, transport=null, format=1)")
    }
}
