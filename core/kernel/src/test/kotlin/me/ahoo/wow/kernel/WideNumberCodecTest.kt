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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger

/**
 * Stored events, snapshots, scheduled commands and aggregate replays round-trip numbers wider than Jackson's default
 * 1,000-digit request limit (#9234).
 */
class WideNumberCodecTest {
    private class WideState(val id: String) {
        var factor: BigDecimal? = null
    }

    private data class Open(val by: BigDecimal)
    private data class Scale(val by: BigDecimal)
    private data class Scaled(val factor: BigDecimal)
    private data class Show(val unused: String = "")
    private data class Shown(val digits: Int)
    private data class Record(val unused: String = "")

    private val model = aggregate<WideState>("wide", "number") {
        initial { WideState(it.id) }
        decide<Open>(Creation.REQUIRED) { _, command -> Decision.events(Scaled(command.by)) }
        decide<Scale> { _, command -> Decision.events(Scaled(command.by)) }
        evolve<Scaled> { factor = factor?.multiply(it.factor) ?: it.factor }
        decide<Show> { state, _ ->
            Decision.events(Shown(state.factor?.toPlainString()?.count(Char::isDigit) ?: 0))
        }
        evolve<Shown> { }
        decide<Record> { state, _ -> Decision.events(Scaled(state.factor ?: BigDecimal.ONE)) }
    }

    private fun decimalOf(digits: Int): BigDecimal = BigDecimal("1" + "0".repeat(digits - 2) + "1")

    @Test
    fun `event codec and snapshot state should round-trip numbers past 1000 digits`() {
        val codec = EventCodec()
        for (digits in listOf(999, 1000, 1001, 1002, 2000)) {
            val expected = Scaled(decimalOf(digits))
            val record = codec.encode(model, expected)
            codec.decode(model, record).assert().isEqualTo(expected)
        }

        val stateText = codec.stateText(WideState("wide-1").also { it.factor = decimalOf(1001) })
        codec.decodeState(model, stateText).factor.assert().isEqualTo(decimalOf(1001))

        for (digits in listOf(999, 1000, 1001, 2000)) {
            val expected = BigInteger("1" + "0".repeat(digits - 2) + "1")
            val text = codec.stateText(mapOf("count" to expected))
            WowJson.mapper.readValue(text, Map::class.java)["count"].assert().isEqualTo(expected)
        }
    }

    @Test
    fun `scheduled commands should store and read back wide numbers`() {
        val codec = EventCodec()
        for (digits in listOf(1000, 1001, 2000)) {
            val expected = Scale(decimalOf(digits))
            val body = codec.commandBody(model.type, "Scale", expected) { _, _ -> Scale::class.java }
            codec.decodeTree(body, Scale::class.java).assert().isEqualTo(expected)
        }
    }

    @Test
    fun `an aggregate should keep serving commands and state reads after committing an event with over 1000 digits`() =
        runTest {
            val log = InMemoryEventLog()
            val kernel = Kernel(log, EventCodec())
            val ref = model.type.ref("tenant", "wide-2")

            kernel.execute(model, Command("open", "r-open", ref, Open(BigDecimal("1.0001"))))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            for (n in 1..249) {
                kernel.execute(model, Command("scale-$n", "r-scale-$n", ref, Scale(BigDecimal("1.0001"))))
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
            kernel.execute(model, Command("record-1", "r-record-1", ref, Record()))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)

            // Subsequent commands and restarts replay the >1000-digit event cleanly.
            kernel.execute(model, Command("show-after", "r-show-after", ref, Show()))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            val restarted = Kernel(log, EventCodec())
            restarted.execute(model, Command("show-restarted", "r-show-restarted", ref, Show()))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)

            val at250 = checkNotNull(restarted.stateAt(model, ref, 250)).state as WideState
            at250.factor!!.toPlainString().count(Char::isDigit).assert().isEqualTo(1001)
            val at251 = checkNotNull(restarted.stateAt(model, ref, 251)).state as WideState
            at251.factor!!.toPlainString().count(Char::isDigit).assert().isEqualTo(2001)
        }
}
