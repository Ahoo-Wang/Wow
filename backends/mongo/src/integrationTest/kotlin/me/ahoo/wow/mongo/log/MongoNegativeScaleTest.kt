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

package me.ahoo.wow.mongo.log

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.StateCache
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * A decimal of negative scale on MongoDB (#10418): stored as the integer it is and decided on alike, and refused, its
 * field named, when its digits pass the 34 a `Decimal128` holds.
 */
class MongoNegativeScaleTest : MongoLogFixtures() {
    data class Set(val price: BigDecimal)
    data class Priced(val price: BigDecimal)
    class Judge
    data class Judged(val seen: String)

    class Account {
        var price: BigDecimal? = null
    }

    private val model = aggregate<Account>(MongoLogFixture.newContext("scale"), "account") {
        initial { Account() }
        decide<Set>(Creation.ALLOWED) { _, body -> Decision.events(Priced(body.price)) }
        decide<Judge> { state, _ -> Decision.events(Judged("${state.price}")) }
        evolve<Priced> { price = it.price }
        evolve<Judged> { }
    }

    private class MapCache : StateCache {
        private val states = HashMap<AggregateRef, CachedState>()

        override fun take(ref: AggregateRef): CachedState? = states.remove(ref)

        override fun put(ref: AggregateRef, state: CachedState) {
            states[ref] = state
        }
    }

    private val codec = EventCodec()
    private val log = MongoLogFixture.log(1, model.type.context, listOf(model.type.name))
    private val ref = model.type.ref("t", "a-1")
    private val caching = Kernel(log, codec, states = MapCache())
    private var sequence = 0

    private suspend fun send(kernel: Kernel, body: Any): CommandOutcome.Committed =
        kernel.execute(model, Command("c-${++sequence}", "r-$sequence", ref, body)) as CommandOutcome.Committed

    private suspend fun judge(kernel: Kernel): String =
        (codec.decode(model, send(kernel, Judge()).stream.events.single()) as Judged).seen

    @Test
    fun `a decimal of negative scale should be decided on alike, cached and replayed`(): Unit = runBlocking {
        send(caching, Set(BigDecimal("1E+3")))
        judge(caching).assert().isEqualTo("1000")
        judge(Kernel(log, codec)).assert().isEqualTo("1000")
        // A decimal stored with its exponent, before this rule, reads as the same integer.
        val stream = log.read(ref).toList().last()
        val old = stream.copyWith(
            version = stream.version + 1,
            commandId = "old",
            requestId = "old",
            events = listOf(EventRecord(stream.events.single().name.substringBeforeLast('.') + ".Priced", 1, OLD)),
        )
        log.append(old).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        judge(Kernel(log, codec)).assert().isEqualTo("2000")
    }

    @Test
    fun `an exponent past the digits a Decimal128 holds should be refused, nothing appended`(): Unit = runBlocking {
        send(caching, Set(BigDecimal("1E+33")))
        for (huge in listOf("1E+34", "1E+40", "1E+100000", "1E+1000000000")) {
            assertThrownBy<RuntimeException> { runBlocking { send(caching, Set(BigDecimal(huge))) } }
        }
        assertThrownBy<RuntimeException> { runBlocking { send(caching, Set(BigDecimal("1E+40"))) } }
            .hasStackTraceContaining("price' has 41 significant digits; MongoDB stores at most 34 exactly.")
        log.read(ref).toList().size.assert().isEqualTo(1)
        judge(caching).assert().isEqualTo("1" + "0".repeat(33))
    }

    private companion object {
        const val OLD = """{"price":2E+3}"""
    }
}
