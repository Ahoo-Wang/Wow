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

package me.ahoo.wow.http.internal

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.wait.OriginResolver
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.awaitBody
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.reactive.function.server.coRouter
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #7324: the signals of one [HttpSignalSender.sendAll] go in one request, in their order, so that two requests in
 * flight at once cannot reorder them: the hop a duplicate reached and its commit, which ends its wait.
 */
class HttpSignalSenderGroupsTest {
    private fun signal(n: Int) = WaitSignal(waitId = "w-$n", result = committed("c-$n"))

    private fun deadline(): Long = System.currentTimeMillis() + 10_000

    @Test
    fun `the signals of one sendAll go in one request, in order, past the batch size and beside a request in flight`():
        Unit = runBlocking {
        // A request of one signal at a time, two in flight: separate sends would be separate requests, either first.
        val held = CompletableDeferred<Unit>()
        val requests = CopyOnWriteArrayList<List<String>>()
        InternalServer(
            coRouter {
                POST(InternalHttp.SIGNALS_PATH) { request ->
                    val signals = ClusterCodec.decodeSignals(request.awaitBody<ByteArray>()).map { it.waitId }
                    requests += signals
                    if ("w-0" in signals) held.await()
                    ServerResponse.noContent().buildAndAwait()
                }
            },
        ).use { server ->
            val origin = Origin("bank-service", "node-1")
            val sender = HttpSignalSender(
                options = HttpSignalSenderOptions(concurrency = 2, maxBatch = 1),
                origins = OriginResolver { server.address },
            )
            try {
                sender.send(origin, signal(0), deadline())
                eventually { requests.size == 1 }
                sender.sendAll(origin, listOf(signal(1), signal(2)), deadline())
                sender.send(origin, signal(3), deadline())
                eventually { requests.size == 3 }
                held.complete(Unit)
                requests.assert().containsExactly(listOf("w-0"), listOf("w-1", "w-2"), listOf("w-3"))
                sender.dropped.assert().isEqualTo(0)
            } finally {
                held.complete(Unit)
                sender.close()
            }
        }
    }

    @Test
    fun `a sendAll of nothing sends nothing, of one a lone signal, and a closed sender drops what one queued, each counted`():
        Unit = runBlocking {
        val held = CompletableDeferred<Unit>()
        val requests = CopyOnWriteArrayList<List<String>>()
        InternalServer(
            coRouter {
                POST(InternalHttp.SIGNALS_PATH) { request ->
                    requests += ClusterCodec.decodeSignals(request.awaitBody<ByteArray>()).map { it.waitId }
                    held.await()
                    ServerResponse.noContent().buildAndAwait()
                }
            },
        ).use { server ->
            val origin = Origin("bank-service", "node-1")
            // One request at a time, one entry a batch: what is queued behind the held one stays in the queue.
            val sender = HttpSignalSender(
                options = HttpSignalSenderOptions(concurrency = 1, maxBatch = 1),
                origins = OriginResolver { server.address },
            )
            try {
                sender.sendAll(origin, emptyList(), deadline())
                // A group of one is a lone signal.
                sender.sendAll(origin, listOf(signal(0)), deadline())
                eventually { requests.size == 1 }
                requests.assert().containsExactly(listOf("w-0"))
                sender.send(origin, signal(1), deadline())
                sender.sendAll(origin, listOf(signal(2), signal(3)), deadline())
                sender.close()
                // w-1 (waiting for the permit or queued) and the sendAll's two signals are all dropped, each counted.
                eventually { sender.dropped == 3L }
                sender.dropped.assert().isEqualTo(3L)
            } finally {
                held.complete(Unit)
                sender.close()
            }
        }
    }
}
