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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test

/**
 * A node's own reading of its log is no answer: an event whose class reads a value it no longer writes
 * (`@JsonProperty(access = WRITE_ONLY)`, which the Manifest describes as `writeOnly`) is sourced with the value an
 * earlier version stored, so a command after it decides with it, whatever a read or a stream answers of it (#7711).
 */
class WriteOnlySourcingTest {
    /** The event as the current version holds it: the pin is read from the log, and never written again. */
    data class VaultOpened(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String)

    data class Unlock(val pin: String)

    data class Unlocked(val matched: Boolean)

    class Vault {
        var pin: String? = null
    }

    private val model = aggregate<Vault>("bank", "vault") {
        initial { Vault() }
        decide<Unlock>(Creation.NONE) { state, body -> Decision.events(Unlocked(state.pin == body.pin)) }
        evolve<VaultOpened> { pin = it.pin }
        evolve<Unlocked> { }
    }

    private val log = InMemoryEventLog()
    private val kernel = Kernel(log, EventCodec())
    private val ref = model.type.ref("tenant", "v-1")

    @Test
    fun `an event stored with a value its class no longer writes is sourced with it, and a command decides with it`(): Unit =
        runBlocking {
            WowJson.mapper.writeValueAsString(VaultOpened("1234")).assert().isEqualTo("{}")
            // As the version before the property was made write-only committed it.
            log.append(
                EventStreamRecord(
                    ref = ref,
                    version = 1,
                    commandId = "c-1",
                    requestId = "r-1",
                    commandType = "bank.vault.Open",
                    commitTime = 1000,
                    events = listOf(EventRecord("bank.vault.VaultOpened", 1, """{"pin":"1234"}""")),
                    scope = Scope.NONE,
                    appendId = "append-1",
                ),
            )
            val unlock = Command("c-2", "r-2", ref, Unlock("1234"))
            val outcome = kernel.execute(model, unlock) as CommandOutcome.Committed
            outcome.stream.events.single().body.assert().isEqualTo("""{"matched":true}""")
            (outcome.state as Vault).pin.assert().isEqualTo("1234")
        }
}
