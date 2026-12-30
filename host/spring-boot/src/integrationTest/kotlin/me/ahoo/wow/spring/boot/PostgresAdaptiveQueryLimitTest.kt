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

package me.ahoo.wow.spring.boot

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.HikariPoolMXBean
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.query.admission.AdaptiveQueryLimit
import me.ahoo.wow.query.admission.AdaptiveQueryLimits
import me.ahoo.wow.query.admission.QueryBulkhead
import me.ahoo.wow.query.store.QueryStores
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import tools.jackson.databind.node.JsonNodeFactory
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** A gated pool of [POOL_SIZE] connections, shared by the appends and the queries. */
@Configuration(proxyBeanMethods = false)
class LargerGatedDataSource {
    @Bean(destroyMethod = "close")
    fun dataSource(environment: Environment): GatedDataSource = GatedDataSource(
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = environment.getRequiredProperty("test.postgres.url")
                username = environment.getRequiredProperty("test.postgres.username")
                password = environment.getRequiredProperty("test.postgres.password")
                maximumPoolSize = POOL_SIZE
                connectionTimeout = CONNECTION_TIMEOUT_MS
            },
        ),
        holdSeconds = HOLD_SECONDS,
    )

    companion object {
        const val POOL_SIZE = 8

        /** The connection the lease store keeps for itself (decision D270): the others are the appends' and queries'. */
        const val LEASE_CONNECTIONS = 1

        /**
         * Long enough that a slow runner's query gets its connection, and that the thread the test has await one goes on
         * awaiting it while a period ends (#11523).
         */
        const val CONNECTION_TIMEOUT_MS = 20_000L

        /** Longer than the whole test may take: a query leaves its gate when the test opens it, never before (#11523). */
        const val HOLD_SECONDS = 600L
    }
}

/**
 * The PostgreSQL query bound adapting to the write pressure (decision D252), on a pool of eight connections the
 * appends share: the bound starts at two (a quarter of the pool), climbs to four (half of it) while the writes are calm
 * and queries are held back, halves down to one while appends wait for a connection, cancelling none of the running
 * queries, keeps a command fast once the held queries are replaced by fewer, and climbs again once the writes are calm.
 * The pressure is HikariCP's threads awaiting a connection: the test takes the connections the queries leave and
 * waits for one more, as a burst of appends would.
 *
 * The test ends each period itself ([AdaptiveQueryLimit.evaluate]), the node's own evaluation an hour away, so the
 * bound moves only where the test says, however slow the runner; it measures nothing.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresAdaptiveQueryLimitTest {
    private val postgres = WowContainers.newPostgres().also { it.start() }
    private val clients = Executors.newCachedThreadPool()

    @AfterAll
    fun close() {
        clients.shutdownNow()
        postgres.stop()
    }

    @Test
    fun `the bound should fall while appends wait for a connection and climb while the writes are calm`() {
        startHost(
            "wow.log.partitions" to 2,
            // Disable the server-side 30s HTTP query timeout so queries intentionally parked at pool.gate across
            // `climb()` and `pressing()` are never cancelled mid-test under slow CI runners (#11523).
            "wow.query.budgets.http.timeout" to "0",
            "test.postgres.url" to postgres.jdbcUrl,
            "test.postgres.username" to postgres.username,
            "test.postgres.password" to postgres.password,
            sources = listOf(HostTestApp::class.java, LargerGatedDataSource::class.java),
        ).use { host ->
            val pool = host.context.getBean(GatedDataSource::class.java)
            val id = host.openAccount("adaptive")
            val limit = host.context.getBean(QueryStores::class.java).limits.single()
            // The node's own evaluations stopped: the test ends every period itself.
            host.context.getBean(AdaptiveQueryLimits::class.java).close()
            val bulkhead = limit.bulkhead
            bulkhead.maxConcurrent.assert().isEqualTo(2)
            bulkhead.ceiling.assert().isEqualTo(LargerGatedDataSource.POOL_SIZE / 2)

            // Dedicated client that waits longer than the gate holds, so intentionally gated queries parked across
            // `climb()` and `pressing()` do not hit Host.client's 30s timeout under CI load (#11523).
            val queryClient = host.client.mutate()
                .responseTimeout(Duration.ofSeconds(LargerGatedDataSource.HOLD_SECONDS + ANSWER_SECONDS))
                .build()
            val queries = GatedQueries(bulkhead, pool.gate, pool.look()) {
                clients.submit<Answer> { queryClient.list() }
            }
            queries.gated {
                // Calm writes, queries held back: the bound climbs to the ceiling, one more query running each time.
                queries.climb(limit, to = bulkhead.ceiling)
                pool.held.get().assert().isEqualTo(bulkhead.ceiling)

                // Appends wait for a connection: the bound halves, down to the floor; the held queries run on.
                val free = LargerGatedDataSource.POOL_SIZE - LargerGatedDataSource.LEASE_CONNECTIONS - bulkhead.ceiling
                pressing(pool, free = free) {
                    // Each period ends while a thread awaits a connection: two in a row halve the bound, 4, 2, 1.
                    queries.eventually("the bound to fall to 1") {
                        queries.eventually("a thread to await a connection") { pool.awaiting() >= 1 }
                        limit.evaluate()
                        bulkhead.limit == 1
                    }
                }
                // Nothing raised it meanwhile: no query was held back in a calm period.
                limit.decreases.assert().isEqualTo(2)
                pool.held.get().assert().isEqualTo(bulkhead.ceiling)
                bulkhead.running.assert().isEqualTo(bulkhead.ceiling)
            }

            // Under the lowered bound, one query holds a connection and the rest are refused; a command is fast.
            queries.gated { verifyLoweredBoundAndRecovery(host, pool, limit, queries, id) }
            limit.pressed.assert().isFalse()
        }
    }

    private fun verifyLoweredBoundAndRecovery(
        host: Host,
        pool: GatedDataSource,
        limit: AdaptiveQueryLimit,
        queries: GatedQueries,
        id: String,
    ) {
        val bulkhead = limit.bulkhead
        val again = (1..CLIENTS).map { queries.send() }
        // No period ends meanwhile: one runs, against four before, and the rest are refused.
        queries.eventually("one query to be held and the others to be refused") {
            pool.held.get() == 1 && again.count { it.isDone } == CLIENTS - 1
        }
        bulkhead.limit.assert().isEqualTo(1)
        again.filter { it.isDone }.forEach {
            it.get().body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_BUSY)
        }
        val started = System.nanoTime()
        host.post("/bank/account/$id/deposit", """{"amount":1}""", COMMITTED).status.assert().isEqualTo(200)
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).assert().isLessThan(COMMAND_BOUND_MS)
        // Calm again, queries held back: the bound climbs back.
        queries.climb(limit, to = 3)
    }

    /** The threads awaiting a connection of this pool now, as HikariCP says. */
    private fun GatedDataSource.awaiting(): Int = hikari().threadsAwaitingConnection

    private fun GatedDataSource.hikari(): HikariPoolMXBean = getHikariPoolMXBean() as HikariPoolMXBean

    private fun GatedDataSource.look() = PoolLook(held = { held.get() }, awaiting = { awaiting() }) {
        hikari().run { "active=$activeConnections, idle=$idleConnections, total=$totalConnections" }
    }

    /**
     * Runs [block] while the test holds [free] connections of [pool], those the queries leave, and a thread waits
     * for one more: HikariCP counts it as awaiting a connection, as an append would be.
     */
    private fun pressing(pool: GatedDataSource, free: Int, block: () -> Unit) {
        val taken = ArrayList<Connection>()
        val waiting = AtomicBoolean(true)
        try {
            repeat(free) { taken += pool.connection }
            val waiter = clients.submit {
                while (waiting.get()) {
                    try {
                        pool.connection.close()
                    } catch (_: SQLException) {
                        // The pool's connection timeout: wait again.
                    }
                }
            }
            try {
                block()
            } finally {
                waiting.set(false)
                taken.forEach { it.close() }
                taken.clear()
                waiter.get(ANSWER_SECONDS, TimeUnit.SECONDS)
            }
        } finally {
            taken.forEach { it.close() }
        }
    }

    private fun WebTestClient.list(): Answer = post()
        .uri("/bank/account/snapshot/query")
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue("""{"kind":"list","filter":{"op":"match-all"},"limit":10}""")
        .answer()

    private fun Host.openAccount(owner: String): String {
        val opened = post("/bank/account/open-account", """{"owner":"$owner"}""", COMMITTED)
        opened.status.assert().isEqualTo(200)
        return checkNotNull(opened.body)["ref"]["id"].asString()
    }

    private companion object {
        const val CLIENTS = 6

        /** Below the pool's connection timeout: a command that waited for a connection would fail after it. */
        const val COMMAND_BOUND_MS = 2000L
        const val ANSWER_SECONDS = 30L
        val COMMITTED = mapOf(WowHeaders.WAIT to "committed")
    }
}

/**
 * What a pool says of itself now, read anew by each call: the queries [held] at its gate, the threads [awaiting] one of
 * its connections, and its [connections] in words.
 */
internal class PoolLook(val held: () -> Int, val awaiting: () -> Int, private val connections: () -> String) {
    override fun toString(): String = "held=${held()}, awaiting=${awaiting()}, ${connections()}"
}

/**
 * The queries a test sends with [submit] to a store bounded by [bulkhead], which hold their connections at [gate] while
 * [gated] runs. A wait that does not come true within [waitAtMost] says all it can see ([state]), and one for a query to
 * hold its connection ends as soon as that query does: a query that failed never comes to the gate, and the bound would
 * be waited for in vain, or filled by another that hides it (#11523).
 */
internal class GatedQueries(
    private val bulkhead: QueryBulkhead,
    private val gate: AtomicReference<CountDownLatch?>,
    private val pool: PoolLook,
    private val waitAtMost: Duration = Duration.ofSeconds(30),
    private val submit: () -> Future<Answer>,
) {
    private val sent = ArrayList<Future<Answer>>()

    /** Those of [sent] that [fill] saw hold a connection, which they do until the gate opens. */
    private val holding = ArrayList<Future<Answer>>()

    fun send(): Future<Answer> = submit().also { sent += it }

    /**
     * Runs [block] while each query waits at a gate of its own, then opens the gate and waits until none runs, waits for
     * a permit or is held, and each has its answer: also when [block] fails, whose failure is then the one thrown.
     */
    fun gated(block: () -> Unit) {
        val latch = CountDownLatch(1)
        check(gate.compareAndSet(null, latch)) { "Another gate is closed still: ${state()}" }
        val ran = runCatching(block)
        gate.compareAndSet(latch, null)
        latch.countDown()
        val ended = runCatching {
            eventually("every query to end once the gate opened") {
                bulkhead.running == 0 && bulkhead.queued == 0 && pool.held() == 0 && sent.all { it.isDone }
            }
            // A query that failed throws its failure here.
            sent.forEach { it.get() }
        }
        sent.clear()
        holding.clear()
        ran.onFailure { failure -> ended.exceptionOrNull()?.let(failure::addSuppressed) }.getOrThrow()
        ended.getOrThrow()
    }

    /**
     * Raises [limit]'s bound to [to], one period at a time: while every permit is held, a query sent is refused,
     * which holds the bound back in the period the test then ends, so the bound rises by one; a query sent once it
     * rose holds the new permit at the gate. Each step ends with as many queries held as the bound allows. A period ends
     * only once no thread awaits a connection, which would press.
     */
    fun climb(limit: AdaptiveQueryLimit, to: Int) {
        eventually("every running query to be held") { pool.held() == bulkhead.running }
        while (bulkhead.limit < to) {
            fill()
            val refused = send()
            eventually("a query beyond the bound to be refused") { refused.isDone }
            refused.get().status.assert().describedAs(state()).isEqualTo(429)
            eventually("no thread to await a connection") { pool.awaiting() == 0 }
            val before = bulkhead.limit
            limit.evaluate()
            bulkhead.limit.assert().describedAs("${limit.lastSample}, ${state()}").isEqualTo(before + 1)
        }
        fill()
    }

    /** Sends queries, one at a time, until as many wait at the gate as the bound allows; one that ends fails it at once. */
    fun fill() {
        while (bulkhead.running < bulkhead.limit) {
            val before = bulkhead.running
            holding += send()
            eventually("another query to hold a connection, $before running before") {
                holding.firstOrNull { it.isDone }?.let { ended ->
                    error("A query ended that was to hold its connection: it ${outcomeOf(ended)}. ${state()}")
                }
                bulkhead.running > before && pool.held() == bulkhead.running
            }
        }
    }

    /** Waits until [probe] is true, or fails saying [what] was waited for and what there is to see instead. */
    fun eventually(what: String, probe: () -> Boolean) {
        val deadline = System.nanoTime() + waitAtMost.toNanos()
        while (!probe()) {
            check(System.nanoTime() < deadline) { "Waited $waitAtMost in vain for $what: ${state()}" }
            Thread.sleep(POLL_MS)
        }
    }

    /** The bulkhead, the pool and every query sent, as they are now. */
    private fun state(): String {
        val outcomes = sent.withIndex().joinToString { (index, query) -> "#${index + 1} ${outcomeOf(query)}" }
        return "bulkhead(limit=${bulkhead.limit}, running=${bulkhead.running}, queued=${bulkhead.queued}, " +
            "ceiling=${bulkhead.ceiling}), pool($pool), queries($outcomes)"
    }

    private fun outcomeOf(query: Future<Answer>): String = when (query.state()) {
        Future.State.RUNNING -> "runs"
        Future.State.SUCCESS -> query.resultNow().let { "answered ${it.status} ${it.body}" }
        Future.State.FAILED -> "failed with ${query.exceptionNow()}"
        Future.State.CANCELLED -> "was cancelled"
    }

    private companion object {
        const val POLL_MS = 50L
    }
}

/** [GatedQueries] itself, without a database: a test that waits in vain has to say why, and soon (#11523). */
class PostgresAdaptiveQueryLimitTestSupportTest {
    private val gate = AtomicReference<CountDownLatch?>()

    private fun answer(status: Int, code: String): Answer = Answer(
        status,
        MediaType.APPLICATION_JSON_VALUE,
        JsonNodeFactory.instance.objectNode().put("code", code),
        HttpHeaders(),
    )

    private fun queries(
        vararg sent: Future<Answer>,
        held: () -> Int = { 0 },
        waitAtMost: Duration = Duration.ofMillis(1),
    ): GatedQueries {
        val left = ArrayDeque(sent.toList())
        val pool = PoolLook(held = held, awaiting = { 3 }) { "active=8, idle=0, total=8" }
        return GatedQueries(QueryBulkhead("main", maxConcurrent = 2), gate, pool, waitAtMost) { left.removeFirst() }
    }

    @Test
    fun `fill should fail at once with the answer of a query that ended instead of holding a connection`() {
        val refused = CompletableFuture.completedFuture(answer(503, "wow.store.unavailable"))
        // Were it to wait for the bound, it would wait for an hour.
        val started = System.nanoTime()
        val failure = assertThrows<IllegalStateException> {
            queries(refused, waitAtMost = Duration.ofHours(1)).fill()
        }
        TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started).assert().isLessThan(60L)
        failure.message.assert().contains("answered 503", "wow.store.unavailable", "limit=2")
    }

    @Test
    fun `fill should fail at once with the failure of a query that never got an answer`() {
        val lost = CompletableFuture.failedFuture<Answer>(IllegalStateException("Timeout on blocking read"))
        assertThrows<IllegalStateException> { queries(lost, waitAtMost = Duration.ofHours(1)).fill() }
            .message.assert().contains("failed with", "Timeout on blocking read")
    }

    @Test
    fun `a wait in vain should say what for, and how the bulkhead, the pool and each query stand`() {
        val queries = queries(
            CompletableFuture(),
            CompletableFuture.completedFuture(answer(429, FrameworkCodes.QUERY_BUSY)),
            CompletableFuture.failedFuture(IllegalStateException("Timeout on blocking read")),
            held = { 1 },
        )
        repeat(3) { queries.send() }
        assertThrows<IllegalStateException> { queries.eventually("the bound to fall to 1") { false } }
            .message.assert().contains(
                "the bound to fall to 1",
                "bulkhead(limit=2, running=0, queued=0, ceiling=2)",
                "pool(held=1, awaiting=3, active=8, idle=0, total=8)",
                "#1 runs",
                "#2 answered 429",
                FrameworkCodes.QUERY_BUSY,
                "#3 failed with",
                "Timeout on blocking read",
            )
    }

    @Test
    fun `a gate should open and its queries end before it returns, also when its block fails`() {
        // The held queries leave one look at a time.
        val held = AtomicInteger(3)
        val queries = queries(held = { held.getAndUpdate { maxOf(it - 1, 0) } }, waitAtMost = Duration.ofMinutes(1))
        assertThrows<UnsupportedOperationException> {
            queries.gated {
                checkNotNull(gate.get()).count.assert().isEqualTo(1L)
                throw UnsupportedOperationException("the block's own")
            }
        }.message.assert().isEqualTo("the block's own")
        gate.get().assert().isNull()
        held.get().assert().isEqualTo(0)

        val other = CountDownLatch(1)
        gate.set(other)
        assertThrows<IllegalStateException> { queries.gated {} }.message.assert().contains("Another gate is closed")
        gate.get().assert().isSameAs(other)
    }
}
