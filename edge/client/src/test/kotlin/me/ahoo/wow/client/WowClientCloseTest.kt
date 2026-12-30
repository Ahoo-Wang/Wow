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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.send
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies [WowClient.close] shuts down its owned JDK [java.net.http.HttpClient] immediately rather than waiting
 * indefinitely on held commands or open SSE streams, while leaving caller-supplied clients open.
 */
class WowClientCloseTest {
    private data class SendBox(val note: String)

    private val peers = CopyOnWriteArrayList<FakePeer>()

    @AfterEach
    fun tearDown() {
        peers.forEach(FakePeer::close)
    }

    private fun peer(vararg replies: Reply): FakePeer = FakePeer().reply(*replies).also { peers += it }

    private fun serviceClient(
        peer: FakePeer,
        options: WowClientOptions = WowClientOptions(timeout = 30.seconds, retry = RetryPolicy.NONE),
    ): WowClient = WowClient.openService(
        "basket-service",
        EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        options,
        contracts = contractOf(BOX, SendBox::class.java),
        streamIdleTimeout = 30.seconds,
    )

    private fun closeWithinBound(client: WowClient, interruptBeforeClose: Boolean = false): Boolean {
        val closed = AtomicBoolean(false)
        val interruptedAfter = AtomicBoolean(false)
        val done = CountDownLatch(1)
        val closer = Executors.newSingleThreadExecutor()
        try {
            closer.submit {
                if (interruptBeforeClose) {
                    Thread.currentThread().interrupt()
                }
                client.close()
                interruptedAfter.set(Thread.currentThread().isInterrupted)
                closed.set(true)
                done.countDown()
            }
            val finished = done.await(CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val detail = "WowClient.close() must return within ${CLOSE_TIMEOUT_MS}ms " +
                "(finished=$finished, closed=${closed.get()})"
            (finished && closed.get()).assert().describedAs(detail).isTrue()
            return interruptedAfter.get()
        } finally {
            closer.shutdownNow()
        }
    }

    private fun awaitTaken(peer: FakePeer) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (peer.taken.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        peer.taken.isNotEmpty().assert().describedAs("peer must receive the in-flight request").isTrue()
    }

    @Test
    fun `close returns promptly with a held in-flight command and ends the caller as wow command unknown`(): Unit = runBlocking {
        val peer = peer(Reply.HELD)
        val client = serviceClient(peer)
        val deferred = async(Dispatchers.IO) {
            runCatching { client.commands.of(Caller.ANONYMOUS).send(SendBox("hi"), to = BOX.ref("t1", "b-1")) }
        }
        awaitTaken(peer)

        closeWithinBound(client)

        val outcome = deferred.await()
        val failure = outcome.exceptionOrNull() as? WowProblemException
        failure.assert().isNotNull()
        failure!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
    }

    @Test
    fun `close returns promptly with an open SSE stream and terminates collection`(): Unit = runBlocking {
        val peer = peer(
            Reply(
                200,
                mapOf("Content-Type" to "text/event-stream"),
                chunks = listOf("id: p-1\nevent: row\ndata: ${snapshot("b-1")}\n\n"),
                holdAfterChunks = true,
            ),
        )
        val client = serviceClient(peer)
        val firstRowSeen = CountDownLatch(1)
        val collector = async(Dispatchers.IO) {
            runCatching {
                client.queries.of(Caller.ANONYMOUS).snapshots(BOX)
                    .stream(ListQuery(MatchAllFilter))
                    .collect { firstRowSeen.countDown() }
            }
        }
        firstRowSeen.await(3, TimeUnit.SECONDS).assert().isTrue()

        closeWithinBound(client)

        collector.await().isFailure.assert().isTrue()
    }

    @Test
    fun `close preserves interrupt flag, is idempotent, and leaves a caller-supplied HttpClient open`(): Unit = runBlocking {
        val peer = peer(Reply.json(mapOf("list" to emptyList<Any>(), "limited" to false)))
        val owned = serviceClient(peer)
        closeWithinBound(owned, interruptBeforeClose = true).assert().isTrue()
        closeWithinBound(owned)

        val given = HttpCommandCaller.client()
        try {
            val borrowed = serviceClient(peer, WowClientOptions(httpClient = given, retry = RetryPolicy.NONE))
            closeWithinBound(borrowed)
            given.isTerminated.assert().isFalse()
            // Caller-supplied client can still complete requests after WowClient.close().
            val another = serviceClient(peer, WowClientOptions(httpClient = given, retry = RetryPolicy.NONE))
            another.queries.of(Caller.ANONYMOUS)
                .snapshots(BOX)
                .list(ListQuery(MatchAllFilter))
                .toList()
                .assert()
                .isEmpty()
            another.close()
        } finally {
            given.shutdownNow()
            given.close()
        }
    }

    private companion object {
        const val CLOSE_TIMEOUT_MS = 3_000L
        val BOX = AggregateType("mail", "box")

        fun snapshot(id: String): String =
            """{"tenantId":"t1","aggregateId":"$id","version":1,"deleted":false,""" +
                """"firstEventTime":1,"lastEventTime":2,"state":{"id":"$id"}}"""
    }
}
