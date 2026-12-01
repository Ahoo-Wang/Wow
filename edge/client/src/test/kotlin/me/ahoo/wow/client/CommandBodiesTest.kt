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

package me.ahoo.wow.client

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.annotation.AggregateId
import me.ahoo.wow.api.decide.Misuse
import org.junit.jupiter.api.Test

/** The JSON body of a command whose body names its aggregate, sent to its route without an id. */
class CommandBodiesTest {
    /** A body with a write-only property and a computed getter (#7534, #7574). */
    data class Restock(
        val boxId: String? = null,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String = "none",
    ) {
        val label: String get() = "box $boxId"
    }

    /** A body whose aggregate id is computed from its shelf and slot (`@AggregateId`). */
    data class Relabel(val shelf: String, val slot: String) {
        @AggregateId
        val boxId: String get() = "$shelf-$slot"
    }

    /** A body whose aggregate id is write-only (`@AggregateId`), which Wow's JSON does not write (#7657). */
    data class Reseal(
        @AggregateId
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val boxId: String,
        val seal: String,
    )

    private fun json(body: ByteArray) = ClientJson.mapper.readTree(body).toString()

    private fun body(body: Any, idProperty: String?, id: String?) =
        json(CommandBodies.of("mail.box.Restock", body, idProperty, id))

    @Test
    fun `a body is written as it is unless its aggregate is named beside it, and then names it`() {
        val named = mapOf("boxId" to "b")
        body(named, null, "x").assert().isEqualTo("""{"boxId":"b"}""")
        body(named, "boxId", null).assert().isEqualTo("""{"boxId":"b"}""")
        body(named, "boxId", "b").assert().isEqualTo("""{"boxId":"b"}""")
        body(mapOf("n" to 1), "boxId", "b").assert().isEqualTo("""{"n":1,"boxId":"b"}""")
    }

    @Test
    fun `a body that names another aggregate, holds no string id or is no object is the caller's mistake`() {
        assertThrownBy<Misuse.Argument> { CommandBodies.of("mail.box.Restock", mapOf("boxId" to "c"), "boxId", "b") }
            .hasMessageContaining("The request names the aggregate b, but the body of mail.box.Restock names c")
        assertThrownBy<Misuse.Argument> { CommandBodies.of("mail.box.Restock", mapOf("boxId" to 1), "boxId", "b") }
            .hasMessageContaining("The body of mail.box.Restock names no aggregate: The body's boxId")
        assertThrownBy<Misuse.Argument> { CommandBodies.of("mail.box.Restock", listOf("b"), "boxId", "b") }
            .hasMessageContaining("The body of mail.box.Restock is no JSON object.")
    }

    @Test
    fun `a body is written with what its class reads, a write-only property and no computed getter`() {
        body(Restock("b", "1234"), null, null).assert().isEqualTo("""{"boxId":"b","pin":"1234"}""")
        body(Restock(pin = "1234"), "boxId", "b").assert().isEqualTo("""{"boxId":"b","pin":"1234"}""")
    }

    @Test
    fun `a computed id is read from the body's object, and a request naming another is the caller's mistake`() {
        assertThrownBy<Misuse.Argument> { CommandBodies.of("mail.box.Relabel", Relabel("a", "1"), "boxId", "b-2") }
            .hasMessageContaining("The request names the aggregate b-2, but the body of mail.box.Relabel names a-1")
        // The body names the same one: written as its class reads it, the computed id left out.
        body(Relabel("a", "1"), "boxId", "a-1").assert().isEqualTo("""{"shelf":"a","slot":"1"}""")
    }

    @Test
    fun `a write-only id is read from the body as a node writes it, and a request naming another is the caller's mistake`() {
        assertThrownBy<Misuse.Argument> { CommandBodies.of("mail.box.Reseal", Reseal("b-1", "red"), "boxId", "b-2") }
            .hasMessageContaining("The request names the aggregate b-2, but the body of mail.box.Reseal names b-1")
        body(Reseal("b-1", "red"), "boxId", "b-1").assert().isEqualTo("""{"boxId":"b-1","seal":"red"}""")
    }
}
