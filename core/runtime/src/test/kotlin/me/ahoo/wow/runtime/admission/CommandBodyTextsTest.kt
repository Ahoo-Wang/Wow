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

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/** Admission's values name a command by its type, never its body (#7658): a `toString` is what a log prints. */
class CommandBodyTextsTest {
    /** A command with a write-only value, which its target reads and no read answers. */
    data class Unlock(val locker: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String)

    private val type = CommandType.of("shop.locker.Unlock", Unlock::class.java)
    private val ref = AggregateType("shop", "locker").ref("t", "l-1")
    private val body = Unlock("l-9", "1234")
    private val tree = WowJson.mapper.readTree("""{"locker":"l-9","pin":"1234"}""")

    @Test
    fun `no value of admission prints a command's body`() {
        val texts = mapOf(
            "CommandCandidate" to CommandCandidate.of(type, body, ref, Scope.NONE, null, null).toString(),
            "CommandInput" to CommandInput.of(type, body, "l-1", emptyMap(), "r-1", Caller.ANONYMOUS).toString(),
            "CommandTarget" to CommandTarget.of(type, body, "l-1").toString(),
            "ServerCommandRequest of a tree" to
                ServerCommandRequest.of("shop", "locker", "Unlock", CommandBody.Tree.of(tree)).toString(),
            "ServerCommandRequest of a value" to
                ServerCommandRequest.of("shop", "locker", "Unlock", CommandBody.Value.of(body)).toString(),
        )
        texts.forEach { (name, text) ->
            text.assert().describedAs(name).doesNotContain("1234").doesNotContain("l-9")
        }
        texts.getValue("CommandCandidate").assert().contains("type=$type")
        texts.getValue("ServerCommandRequest of a tree").assert().contains("body=Tree(size=2)")
        texts.getValue("ServerCommandRequest of a value").assert()
            .contains("body=Value(command=${Unlock::class.java.name})")
    }
}
