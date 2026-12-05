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

package me.ahoo.wow.api.decide

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.CommandRequest
import org.junit.jupiter.api.Test

/** A command and a request name their body by its class, never its values (#7658): a host logs a command. */
class CommandBodyTextTest {
    /** A command with a write-only value, which its target reads and no read answers. */
    data class Unlock(val locker: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String)

    private val ref = AggregateType("shop", "locker").ref("t", "l-1")

    @Test
    fun `a command and a request name their body by its class's full name`() {
        val body = Unlock("l-9", "1234")
        val texts = listOf(Command("c-1", "r-1", ref, body).toString(), CommandRequest.to(ref, body).toString())
        texts.forEach { it.assert().doesNotContain("1234").doesNotContain("l-9") }
        texts[0].assert().contains("body=${Unlock::class.java.name},")
        texts[1].assert().startsWith("CommandRequest(command=${Unlock::class.java.name},")
    }
}
