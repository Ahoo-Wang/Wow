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
package me.ahoo.wow.benchmark.transfer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.result.CommandResult
import org.junit.jupiter.api.Test

/** What the in-process benchmarks' figures say, on a client of the test's own: no store and no node (#9871). */
class BenchFiguresTest {
    /** A client whose waits do [answer]. */
    @OptIn(InternalWowApi::class)
    private class Answering(private val answer: suspend (CommandRequest<*>) -> CommandResult) : CommandClient {
        override fun of(caller: Caller): CommandClient = this
        override suspend fun send(request: CommandRequest<*>): CommandResult = answer(request)
        override suspend fun wait(request: CommandRequest<*>): CommandResult = answer(request)
        override fun stream(request: CommandRequest<*>): Flow<CommandResult> = throw UnsupportedOperationException()
    }

    @Test
    fun `a component run with a failed command exits with a failure`() {
        exitStatus(mapOf("ops" to 4, "failed" to mapOf("IllegalStateException" to 3L))).assert().isEqualTo(1)
        exitStatus(mapOf("ops" to 4, "failed" to emptyMap<String, Long>())).assert().isEqualTo(0)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `a walk's deposit is timed from when it was due, its wait for a permit included`() {
        val walk = WalkRun(
            aggregates = 1,
            streams = 1,
            walks = false,
            rate = DEPOSITS,
            warmUpSeconds = 0,
            measureSeconds = 1,
        )
        // Each answers after 300 ms, at most 1,024 at once: the last of 8,192 due within a second is sent 2.1 s in.
        val deposits = runBlocking(Dispatchers.Default) {
            walk.deposits(
                Answering {
                    delay(300)
                    error("its outcome is not read")
                },
            )
        }
        deposits["ops"].assert().isEqualTo(DEPOSITS)
        ((deposits["latencyMs"] as Map<String, Double?>)["max"]!!).assert().isGreaterThan(1_000.0)
    }

    private companion object {
        const val DEPOSITS = 8_192
    }
}
