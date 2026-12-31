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

package me.ahoo.wow.clickhouse.query

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ServerException
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.ClickHouseFailures
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A cancelled statement is killed while every thread of the dispatcher its reads run on blocks in a statement: in the
 * client's call, or in reading a response already received (#6289). Here that dispatcher has two threads, held by two
 * statements, as `Dispatchers.IO` is once its parallelism's worth of reads block.
 */
internal class ClickHouseExecutorCancellationTest {
    private val readers = 2

    private fun killedWhileReadsBlock(blockInCall: Boolean): Unit = runBlocking {
        val entered = CountDownLatch(readers)
        // Released by the kills: the server ends a killed statement. The test's own release is only its cleanup.
        val release = CountDownLatch(1)
        val killed = AtomicInteger()
        val allKilled = CompletableDeferred<Unit>()
        val response = mockk<QueryResponse>(relaxed = true)
        val client = mockk<Client>()
        fun block() {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "the blocked statement was never released" }
        }
        every { response.inputStream } answers {
            if (blockInCall) {
                ByteArrayInputStream(byteArrayOf())
            } else {
                object : InputStream() {
                    override fun read(): Int {
                        block()
                        return -1
                    }
                }
            }
        }
        every {
            client.query(match<String> { !it.startsWith("KILL QUERY") }, any<Map<String, Any>>(), any<QuerySettings>())
        } answers {
            if (blockInCall) block()
            CompletableFuture.completedFuture(response)
        }
        every {
            client.query(match<String> { it.startsWith("KILL QUERY") }, any<Map<String, Any>>(), any<QuerySettings>())
        } answers {
            val settings = thirdArg<QuerySettings>()
            settings.networkTimeout.assert().isEqualTo(ClickHouseExecutor.KILL_TIMEOUT_MILLIS)
            if (killed.incrementAndGet() == readers) {
                allKilled.complete(Unit)
                release.countDown()
            }
            CompletableFuture.completedFuture(mockk<QueryResponse>(relaxed = true))
        }
        Executors.newFixedThreadPool(readers).asCoroutineDispatcher().use { reads ->
            val executor = ClickHouseExecutor(client, dispatcher = reads)
            val jobs = List(readers) {
                launch(Dispatchers.Default) { executor.rows(ClickHouseStatement("SELECT slow()")).collect() }
            }
            try {
                entered.await(5, TimeUnit.SECONDS).assert().isTrue()
                jobs.forEach { it.cancel() }
                withTimeoutOrNull(5_000) { allKilled.await() }
                killed.get().assert().isEqualTo(readers)
            } finally {
                release.countDown()
                withTimeout(5_000) { jobs.joinAll() }
            }
        }
        verify(exactly = readers) { response.close() }
    }

    @Test
    fun `cancelled statements are killed while every read thread blocks reading their responses`() {
        killedWhileReadsBlock(blockInCall = false)
    }

    @Test
    fun `cancelled statements are killed while every read thread blocks in the client's call`() {
        killedWhileReadsBlock(blockInCall = true)
    }

    @Test
    fun `a statement cancelled before its watcher was ever dispatched is still killed`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val killed = CompletableDeferred<Unit>()
        val response = mockk<QueryResponse>(relaxed = true) {
            every { inputStream } returns ByteArrayInputStream(byteArrayOf())
        }
        val client = mockk<Client> {
            every {
                query(match<String> { !it.startsWith("KILL QUERY") }, any<Map<String, Any>>(), any<QuerySettings>())
            } answers {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "the blocked statement was never released" }
                CompletableFuture.completedFuture(response)
            }
            every {
                query(match<String> { it.startsWith("KILL QUERY") }, any<Map<String, Any>>(), any<QuerySettings>())
            } answers {
                killed.complete(Unit)
                release.countDown()
                CompletableFuture.completedFuture(mockk<QueryResponse>(relaxed = true))
            }
        }
        val killThread = Executors.newSingleThreadExecutor()
        // The kill dispatcher's only thread is held until the statement was cancelled: no coroutine of it is
        // dispatched before then, so a watcher that waited for its first dispatch is cancelled unstarted.
        val held = CountDownLatch(1)
        killThread.execute { held.await(10, TimeUnit.SECONDS) }
        killThread.asCoroutineDispatcher().use { kills ->
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { reads ->
                val executor = ClickHouseExecutor(client, dispatcher = reads, kills = kills)
                val job = launch(Dispatchers.Default) { executor.rows(ClickHouseStatement("SELECT slow()")).collect() }
                try {
                    entered.await(5, TimeUnit.SECONDS).assert().isTrue()
                    job.cancel()
                    held.countDown()
                    withTimeoutOrNull(5_000) { killed.await() }
                    killed.isCompleted.assert().isTrue()
                } finally {
                    held.countDown()
                    release.countDown()
                    withTimeout(5_000) { job.join() }
                }
            }
        }
        verify(exactly = 1) { response.close() }
    }

    @Test
    fun `a statement read to its end yields every row, is closed and is not killed`(): Unit = runBlocking {
        val response = mockk<QueryResponse>(relaxed = true) {
            every { inputStream } returns ByteArrayInputStream("{\"id\":1}\n{\"id\":2}\n".toByteArray())
        }
        val client = mockk<Client> {
            every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } returns
                CompletableFuture.completedFuture(response)
        }
        ClickHouseExecutor(client).rows(ClickHouseStatement("SELECT id")).toList()
            .map { it.path("id").intValue() }.assert().containsExactly(1, 2)
        verify(exactly = 1) { response.close() }
        verify(exactly = 0) {
            client.query(match<String> { it.startsWith("KILL QUERY") }, any<Map<String, Any>>(), any<QuerySettings>())
        }
    }

    /** An executor whose statements never answer, so each runs until cancelled, and whose kills answer [kill]. */
    private class KilledStatements(kill: () -> CompletableFuture<QueryResponse>) {
        private val sent = Channel<Unit>(Channel.UNLIMITED)
        private val client = mockk<Client> {
            every {
                query(match<String> { !it.startsWith("KILL QUERY") }, any<Map<String, Any>>(), any<QuerySettings>())
            } answers {
                sent.trySend(Unit)
                CompletableFuture<QueryResponse>()
            }
            every {
                query(match<String> { it.startsWith("KILL QUERY") }, any<Map<String, Any>>(), any<QuerySettings>())
            } answers { kill() }
        }
        private val executor = ClickHouseExecutor(client)

        /** Cancels [count] running statements; each ends only after its kill's call returned, if it sent one. */
        suspend fun cancel(count: Int = 1): Unit = coroutineScope {
            val jobs = List(count) {
                launch(Dispatchers.Default) { executor.rows(ClickHouseStatement("SELECT slow()")).collect() }
            }
            withTimeout(5_000) {
                repeat(count) { sent.receive() }
                jobs.forEach { it.cancel() }
                jobs.joinAll()
            }
        }

        fun assertKills(count: Int) = verify(exactly = count) {
            client.query(match<String> { it.startsWith("KILL QUERY") }, any<Map<String, Any>>(), any<QuerySettings>())
        }
    }

    private fun captureLogs(block: suspend CoroutineScope.() -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(ClickHouseExecutor::class.java) as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        return try {
            runBlocking { block() }
            appender.list.toList()
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }
    }

    private fun accessDenied() =
        ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, "Not enough privileges", 403, "q-kill")

    private fun List<ILoggingEvent>.assertWarnedOnce() {
        single { it.level == Level.WARN }.formattedMessage.assert()
            .contains("497")
            .contains("ACCESS_DENIED")
            .contains("system.query_log")
            .contains("system.processes")
            .contains("cancel_http_readonly_queries_on_client_close")
            .contains("max_execution_time")
    }

    private fun List<ILoggingEvent>.assertDebugged(count: Int) {
        filter { it.level == Level.DEBUG && "Unable to kill ClickHouse query" in it.formattedMessage }
            .assert().hasSize(count)
    }

    private fun deniedKillIsNotRepeated(kill: () -> CompletableFuture<QueryResponse>) {
        val statements = KilledStatements(kill)
        val first = captureLogs { statements.cancel() }
        first.assertWarnedOnce()
        first.assertDebugged(0)
        statements.assertKills(1)

        captureLogs { repeat(2) { statements.cancel() } }.assert().isEmpty()
        statements.assertKills(1)
    }

    @Test
    fun `a kill answered with 497 is warned of once and no other kill is sent`() {
        deniedKillIsNotRepeated { CompletableFuture.failedFuture(accessDenied()) }
    }

    @Test
    fun `a kill whose call throws 497 is warned of once and no other kill is sent`() {
        deniedKillIsNotRepeated { throw accessDenied() }
    }

    @Test
    fun `kills in flight together that are all answered with 497 are warned of once`() {
        val inFlight = 3
        val answers = ConcurrentLinkedQueue<CompletableFuture<QueryResponse>>()
        val statements = KilledStatements { CompletableFuture<QueryResponse>().also(answers::add) }
        val events = captureLogs {
            statements.cancel(inFlight)
            answers.size.assert().isEqualTo(inFlight)
            // Every kill was sent before the first is refused; the refusals then race for the one warning.
            val refused = CountDownLatch(1)
            val refusals = answers.map { answer ->
                launch(Dispatchers.IO) {
                    refused.await(5, TimeUnit.SECONDS).assert().isTrue()
                    answer.completeExceptionally(accessDenied())
                }
            }
            refused.countDown()
            withTimeout(5_000) { refusals.joinAll() }
        }
        events.assertWarnedOnce()
        events.assertDebugged(inFlight - 1)

        captureLogs { statements.cancel() }.assert().isEmpty()
        statements.assertKills(inFlight)
    }

    @Test
    fun `a kill that fails otherwise is a debug line and the next statement is still killed`() {
        val failures = listOf(
            ServerException(ClickHouseExecutor.TIMEOUT_EXCEEDED, "Timeout exceeded", 500, "q-kill"),
            IllegalStateException("connection reset"),
        )
        val kills = failures.flatMap { failure ->
            listOf<() -> CompletableFuture<QueryResponse>>(
                { CompletableFuture.failedFuture(failure) },
                { throw failure },
            )
        }
        kills.forEach { kill ->
            val statements = KilledStatements(kill)
            val events = captureLogs { repeat(2) { statements.cancel() } }
            events.filter { it.level == Level.WARN }.assert().isEmpty()
            events.assertDebugged(2)
            statements.assertKills(2)
        }
    }
}
