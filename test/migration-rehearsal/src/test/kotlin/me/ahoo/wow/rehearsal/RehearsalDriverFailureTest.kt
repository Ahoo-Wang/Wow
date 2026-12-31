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

package me.ahoo.wow.rehearsal

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.wow.rehearsal.driver.RehearsalDriver
import me.ahoo.wow.rehearsal.driver.parallel
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.PrintStream
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** A host that gives [answer] to every request, one at a time unless [concurrent]. */
private class Stub(concurrent: Boolean = false, private val answer: (HttpExchange) -> Unit) : Closeable {
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val executor = if (concurrent) Executors.newVirtualThreadPerTaskExecutor() else null
    val base: URI = URI.create("http://127.0.0.1:${server.address.port}")

    init {
        if (executor != null) {
            server.executor = executor
        }
        server.createContext("/") { exchange -> answer(exchange) }
        server.start()
    }

    override fun close() {
        server.stop(0)
        executor?.close()
    }
}

private fun HttpExchange.reply(status: Int, body: String) {
    val bytes = body.toByteArray()
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

private fun HttpExchange.drop() = close()

/** What [run] gives back, and what it printed on either stream. */
private fun <T> printed(run: () -> T): Pair<T, String> {
    val out = ByteArrayOutputStream()
    val printed = PrintStream(out, true)
    val before = System.out to System.err
    System.setOut(printed)
    System.setErr(printed)
    try {
        return run() to out.toString().trim()
    } finally {
        System.setOut(before.first)
        System.setErr(before.second)
    }
}

/**
 * Unit tests for [RehearsalDriver] and [me.ahoo.wow.rehearsal.driver.ViewsDriver] failure handling (#9071): a task
 * throwing inside `parallel` is never swallowed as a passing step, and `renameOne` restores a view to the book in a
 * `finally` block when its call throws.
 */
class RehearsalDriverFailureTest {
    @TempDir
    lateinit var tempDir: Path

    private fun lines(name: String, vararg lines: String): File =
        tempDir.resolve(name).toFile().apply { writeText(lines.joinToString("\n", postfix = "\n")) }

    /** The exit code of the driver's command [args], and what it printed. */
    private fun step(vararg args: String): Pair<Int, String> = printed { RehearsalDriver(args.toList()).run() }

    @Test
    fun `access fails when the events query of one order answers 500`() {
        val book = lines(
            "access-book.tsv",
            "o-00000000\tt0\tc-000000\tPAID\t2\t20",
            "o-00000001\tt0\tc-000000\tPAID\t2\t20",
        )
        val errored = AtomicInteger()
        Stub { exchange ->
            val path = exchange.requestURI.path
            val body = exchange.requestBody.readBytes().decodeToString()
            when {
                path == "/example/order/events/query" && body.contains("\"kind\":\"count\"") && body.contains("o-00000000") -> {
                    errored.incrementAndGet()
                    exchange.reply(500, """{"type":"about:blank","title":"Internal Server Error","status":500}""")
                }
                path == "/example/order/events/query" && body.contains("\"kind\":\"count\"") ->
                    exchange.reply(200, """{"count":2}""")
                path == "/example/order/events/query" ->
                    exchange.reply(200, LISTED)
                path.endsWith("/state") -> exchange.reply(200, """{"version":2,"state":{"region":"east"}}""")
                else -> exchange.reply(404, "{}")
            }
        }.use { stub ->
            val (exit, log) = step("access", "--base=${stub.base}", "--book=$book")
            errored.get().assert().isEqualTo(1)
            exit.assert().describedAs("the step's log:\n$log").isNotEqualTo(0)
            log.assert().contains("\"failed\":1")
        }
    }

    @Test
    fun `access passes when all state and event queries succeed`() {
        val book = lines(
            "access-ok-book.tsv",
            "o-00000000\tt0\tc-000000\tPAID\t2\t20",
            "o-00000001\tt0\tc-000000\tPAID\t2\t20",
        )
        Stub { exchange ->
            val path = exchange.requestURI.path
            val body = exchange.requestBody.readBytes().decodeToString()
            when {
                path == "/example/order/events/query" && body.contains("\"kind\":\"count\"") ->
                    exchange.reply(200, """{"count":2}""")
                path == "/example/order/events/query" ->
                    exchange.reply(200, LISTED)
                path.endsWith("/state") -> exchange.reply(200, """{"version":2,"state":{"region":"east"}}""")
                else -> exchange.reply(404, "{}")
            }
        }.use { stub ->
            val (exit, log) = step("access", "--base=${stub.base}", "--book=$book")
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
            log.assert().contains("\"failed\":0")
        }

        // Untagged orders fail access with readFailed reported.
        Stub { exchange ->
            exchange.reply(200, """{"version":2,"state":{}}""")
        }.use { stub ->
            val (exit, log) = step("access", "--base=${stub.base}", "--book=$book")
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
            log.assert().contains("\"tagged\":0").contains("\"failed\":0")
        }
    }

    @Test
    fun `access asks again when the host's store already runs as many queries as it allows`() {
        val book = lines("access-busy-book.tsv", "o-00000000\tt0\tc-000000\tPAID\t2\t20")
        val busy = AtomicInteger(2)
        Stub { exchange ->
            val path = exchange.requestURI.path
            val body = exchange.requestBody.readBytes().decodeToString()
            when {
                path == "/example/order/events/query" && busy.getAndDecrement() > 0 -> {
                    exchange.responseHeaders.add("Retry-After", "0")
                    exchange.reply(429, """{"status":429,"code":"wow.query.busy"}""")
                }
                path == "/example/order/events/query" && body.contains("\"kind\":\"count\"") ->
                    exchange.reply(200, """{"count":2}""")
                path == "/example/order/events/query" ->
                    exchange.reply(200, """{"list":[{"aggregateId":"o-00000000"}],"limited":false}""")
                else -> exchange.reply(200, """{"version":2,"state":{"region":"east"}}""")
            }
        }.use { stub ->
            val (exit, log) = step("access", "--base=${stub.base}", "--book=$book")
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
            busy.get().assert().isLessThan(0)
        }
    }

    private fun accessRegionStub(
        failOrderId: String? = null,
        listResponse: String = LISTED,
    ): Stub = Stub { exchange ->
        val path = exchange.requestURI.path
        val body = exchange.requestBody.readBytes().decodeToString()
        val callerRegion = exchange.requestHeaders.getFirst("X-Rehearsal-Region")
        when {
            failOrderId != null && path == "/example/order/$failOrderId/state" ->
                exchange.reply(500, """{"status":500,"code":"wow.storage.unavailable"}""")
            path == "/example/order/o-00000002/state" && callerRegion == "east" ->
                exchange.reply(404, "{}")
            path == "/example/order/o-00000002/state" ->
                exchange.reply(200, """{"version":2,"state":{"region":"west"}}""")
            path.endsWith("/state") ->
                exchange.reply(200, """{"version":2,"state":{"region":"east"}}""")
            path == "/example/order/events/query" && body.contains("\"kind\":\"count\"") ->
                exchange.reply(200, if (body.contains("o-00000002")) """{"count":0}""" else """{"count":2}""")
            path == "/example/order/events/query" ->
                exchange.reply(200, listResponse)
            else -> exchange.reply(404, "{}")
        }
    }

    @Test
    fun `access distinguishes unread orders from cross-region leaks (#11482)`() {
        val book = lines(
            "access-unread-book.tsv",
            "o-00000000\tt0\tc-000000\tPAID\t2\t20",
            "o-00000001\tt0\tc-000000\tPAID\t2\t20",
            "o-00000002\tt0\tc-000000\tPAID\t2\t20",
            "o-00000003\tt0\tc-000000\tPAID\t2\t20",
        )
        // o-00000000 & o-00000003 are "east" (majority), o-00000001 fails its state read (unread),
        // and o-00000002 is "west". LISTED contains o-00000000 and unread o-00000001.
        accessRegionStub(failOrderId = "o-00000001", listResponse = LISTED).use { stub ->
            val (exit, log) = step("access", "--base=${stub.base}", "--book=$book")
            // Still fails because o-00000001 was unread (read: 3 < orders: 4), but does NOT falsely report leaked: 1.
            exit.assert().describedAs("the step's log:\n$log").isNotEqualTo(0)
            log.assert().contains("\"read\":3").contains("\"leaked\":0").contains("\"unread\":1")
        }

        // An order read in another region ("west") or not in the tenant's book IS counted as leaked.
        val leakedList =
            """{"list":[{"aggregateId":"o-00000000"},{"aggregateId":"o-00000002"},{"aggregateId":"o-foreign"}],"limited":false}"""
        accessRegionStub(listResponse = leakedList).use { stub ->
            val (exit, log) = step("access", "--base=${stub.base}", "--book=$book")
            exit.assert().describedAs("the step's log:\n$log").isNotEqualTo(0)
            log.assert().contains("\"leaked\":2").contains("\"unread\":0")
        }
    }

    @Test
    fun `an order whose state read stays busy past its retries is unread, not leaked (#11482)`() {
        val book = lines(
            "access-stays-busy-book.tsv",
            "o-00000000\tt0\tc-000000\tPAID\t2\t20",
            "o-00000001\tt0\tc-000000\tPAID\t2\t20",
        )
        val refused = AtomicInteger()
        Stub { exchange ->
            val path = exchange.requestURI.path
            val body = exchange.requestBody.readBytes().decodeToString()
            when {
                path == "/example/order/o-00000001/state" -> {
                    refused.incrementAndGet()
                    exchange.responseHeaders.add("Retry-After", "0")
                    exchange.reply(429, """{"status":429,"code":"wow.query.busy"}""")
                }
                path.endsWith("/state") -> exchange.reply(200, """{"version":2,"state":{"region":"east"}}""")
                body.contains("\"kind\":\"count\"") -> exchange.reply(200, """{"count":2}""")
                else -> exchange.reply(200, LISTED)
            }
        }.use { stub ->
            val (exit, log) = step("access", "--base=${stub.base}", "--book=$book")
            // The first ask and its 60 retries.
            refused.get().assert().isEqualTo(61)
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
            log.assert().contains("\"read\":1").contains("\"leaked\":0").contains("\"unread\":1")
        }
    }

    @Test
    fun `a busy read is asked again no sooner than the host says, a second when it says nothing (#11482)`() {
        val book = lines("states-busy-book.tsv", "o-00000000\tt0\tc-000000\tPAID\t2\t20")
        val out = tempDir.resolve("states-busy.json").toFile()
        listOf("1", null).forEach { retryAfter ->
            val asked = CopyOnWriteArrayList<Long>()
            Stub { exchange ->
                asked += System.nanoTime()
                if (asked.size == 1) {
                    retryAfter?.let { exchange.responseHeaders.add("Retry-After", it) }
                    exchange.reply(429, """{"status":429,"code":"wow.query.busy"}""")
                } else {
                    exchange.reply(200, """{"version":2,"state":{"status":"PAID"}}""")
                }
            }.use { stub ->
                val (exit, log) = step("states", "--version=v10", "--base=${stub.base}", "--book=$book", "--out=$out")
                exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
                asked.assert().hasSize(2)
                (asked[1] - asked[0]).assert().isGreaterThanOrEqualTo(Duration.ofSeconds(1).toNanos())
            }
        }
    }

    /** The most reads `states` of 32 orders asked at once of a host that takes 25 ms for each, with [options]. */
    private fun peakOfStates(vararg options: String): Int {
        val orders = (0 until 32).map { index -> "o-%08d\tt0\tc-000000\tPAID\t2\t20".format(Locale.ROOT, index) }
        val book = lines("states-concurrency-book.tsv", *orders.toTypedArray())
        val out = tempDir.resolve("states-concurrency.json").toFile()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        Stub(concurrent = true) { exchange ->
            peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
            try {
                Thread.sleep(25)
            } finally {
                // Decrement before writing the HTTP response so the client cannot release its
                // semaphore permit and dispatch the next request before this counter drops.
                active.decrementAndGet()
            }
            exchange.reply(200, """{"version":2,"state":{"status":"PAID"}}""")
        }.use { stub ->
            val (exit, log) =
                step("states", "--version=v10", "--base=${stub.base}", "--book=$book", "--out=$out", *options)
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
        }
        return peak.get()
    }

    @Test
    fun `states caps its reads at the query concurrency, not at that of the commands (#11482)`() {
        peakOfStates("--concurrency=64").assert().isLessThanOrEqualTo(8)
        // A lower one holds for the reads too, and one given for them holds whatever that of the commands is.
        peakOfStates("--concurrency=2").assert().isLessThanOrEqualTo(2)
        peakOfStates("--concurrency=64", "--query-concurrency=3").assert().isLessThanOrEqualTo(3)
        peakOfStates("--concurrency=2", "--query-concurrency=16").assert().isBetween(3, 16)
    }

    @Test
    fun `a concurrency below 1 is refused before a step starts (#11482)`() {
        listOf("--concurrency=0", "--query-concurrency=0").forEach { option ->
            assertThrows<IllegalArgumentException> { RehearsalDriver(listOf("states", option)) }.message!!.assert()
                .contains("${option.substringBefore('=')} is at least 1, not 0.")
        }
    }

    @Test
    fun `access caps query concurrency below bulkheads even when write concurrency is high (#11482)`() {
        val orders = (0 until 32).map { index -> "o-%08d\tt0\tc-000000\tPAID\t2\t20".format(index) }
        val book = lines("access-concurrency-book.tsv", *orders.toTypedArray())
        val active = AtomicInteger()
        val peak = AtomicInteger()
        Stub(concurrent = true) { exchange ->
            val current = active.incrementAndGet()
            peak.accumulateAndGet(current, ::maxOf)
            val path: String
            val body: String
            try {
                Thread.sleep(25)
                path = exchange.requestURI.path
                body = exchange.requestBody.readBytes().decodeToString()
            } finally {
                // Decrement before replying so the next permitted client request cannot overlap.
                active.decrementAndGet()
            }
            when {
                path == "/example/order/events/query" && body.contains("\"kind\":\"count\"") ->
                    exchange.reply(200, """{"count":2}""")
                path == "/example/order/events/query" ->
                    exchange.reply(200, """{"list":[{"aggregateId":"o-00000000"}],"limited":false}""")
                path.endsWith("/state") ->
                    exchange.reply(200, """{"version":2,"state":{"region":"east"}}""")
                else -> exchange.reply(404, "{}")
            }
        }.use { stub ->
            val (exit, log) = step("access", "--base=${stub.base}", "--book=$book", "--concurrency=64", "--sample=4")
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
            peak.get().assert().describedAs("peak concurrent queries during access").isLessThanOrEqualTo(8)
        }
    }

    @Test
    fun `seed fails when the creation of one order is not answered and passes when all succeed`() {
        val book = tempDir.resolve("seed-fail.tsv").toFile()
        Stub { exchange ->
            if (exchange.requestHeaders.getFirst("Command-Aggregate-Id") == "o-00000001") {
                exchange.drop()
            } else {
                exchange.reply(200, """{"errorCode":"Ok","aggregateVersion":1}""")
            }
        }.use { stub ->
            val (exit, log) = step("seed", "--version=9x", "--base=${stub.base}", "--book=$book", "--orders=2")
            exit.assert().describedAs("the step's log:\n$log").isNotEqualTo(0)
            log.assert().contains("\"orders\":1").contains("\"failed\":1")
            book.readLines().filter { it.isNotBlank() }.assert().hasSize(1)
        }

        val okBook = tempDir.resolve("seed-ok.tsv").toFile()
        Stub { exchange ->
            exchange.reply(200, """{"errorCode":"Ok","aggregateVersion":1}""")
        }.use { stub ->
            val (exit, log) = step("seed", "--version=9x", "--base=${stub.base}", "--book=$okBook", "--orders=2")
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
            log.assert().contains("\"orders\":2").contains("\"failed\":0")
            okBook.readLines().filter { it.isNotBlank() }.assert().hasSize(2)
        }
    }

    @Test
    fun `traffic fails when a call is not answered and passes when all succeed`() {
        val book = lines(
            "traffic-book.tsv",
            "o-00000000\tt0\tc-000000\tCREATED\t1\t20",
            "o-00000001\tt0\tc-000000\tCREATED\t1\t20",
        )
        Stub { exchange ->
            if (exchange.requestURI.path.contains("n-v10-000002")) {
                exchange.drop()
            } else {
                exchange.reply(200, """{"result":{"status":"succeeded","version":1}}""")
            }
        }.use { stub ->
            val (exit, log) = step(
                "traffic",
                "--version=v10",
                "--base=${stub.base}",
                "--book=$book",
                "--seconds=2",
                "--create=2",
                "--concurrency=2",
            )
            exit.assert().describedAs("the step's log:\n$log").isNotEqualTo(0)
            log.assert().contains("\"failed\":1")
        }

        val okBook = lines(
            "traffic-ok-book.tsv",
            "o-00000000\tt0\tc-000000\tCREATED\t1\t20",
        )
        Stub { exchange ->
            exchange.reply(200, """{"result":{"status":"succeeded","version":1}}""")
        }.use { stub ->
            val (exit, log) = step(
                "traffic",
                "--version=v10",
                "--base=${stub.base}",
                "--book=$okBook",
                "--seconds=1",
                "--create=1",
                "--concurrency=1",
            )
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["orders", "views"])
    fun `traffic that creates fails when the host refuses one creation`(kind: String) {
        val book = lines("create-$kind-book.tsv")
        val asked = AtomicInteger()
        Stub { exchange ->
            exchange.requestBody.readBytes()
            when (val number = asked.incrementAndGet()) {
                2 -> exchange.reply(400, """{"status":400,"code":"wow.command.rejected"}""")
                else -> exchange.reply(
                    200,
                    """{"result":{"status":"succeeded","version":1},"ref":{"id":"n-$number"}}""",
                )
            }
        }.use { stub ->
            val views = if (kind == "views") arrayOf("views") else emptyArray()
            val (exit, log) = step(
                *views,
                "traffic",
                "--version=v10",
                "--base=${stub.base}",
                "--book=$book",
                "--seconds=5",
                "--create=3",
                "--concurrency=1",
            )
            asked.get().assert().isEqualTo(3)
            log.assert().contains("\"created\":2").contains("\"failed\":1")
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
        }
    }

    @Test
    fun `states fails when a state read is not answered and passes when all succeed`() {
        val book = lines(
            "states-book.tsv",
            "o-00000000\tt0\tc-000000\tCREATED\t1\t20",
            "o-00000001\tt0\tc-000000\tCREATED\t1\t20",
        )
        val out = tempDir.resolve("states.json").toFile()
        Stub { exchange ->
            if (exchange.requestURI.path.contains("o-00000001")) {
                exchange.drop()
            } else {
                exchange.reply(200, """{"version":1,"state":{"status":"CREATED"}}""")
            }
        }.use { stub ->
            val (exit, log) = step("states", "--version=v10", "--base=${stub.base}", "--book=$book", "--out=$out")
            exit.assert().describedAs("the step's log:\n$log").isNotEqualTo(0)
            log.assert().contains("\"failed\":1")
        }

        Stub { exchange ->
            exchange.reply(200, """{"version":1,"state":{"status":"CREATED"}}""")
        }.use { stub ->
            val (exit, log) = step("states", "--version=v10", "--base=${stub.base}", "--book=$book", "--out=$out")
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
            log.assert().contains("\"failed\":0")
        }
    }

    @Test
    fun `views seed fails when a view call is not answered`() {
        val book = tempDir.resolve("views-seed-book.tsv").toFile()
        val settings = tempDir.resolve("views-seed-settings.tsv").toFile()
        val counter = AtomicInteger()
        Stub { exchange ->
            val path = exchange.requestURI.path
            if (path.endsWith("/view") && counter.incrementAndGet() == 1) {
                exchange.drop()
            } else {
                val id = "v-${counter.get()}"
                exchange.reply(200, """{"errorCode":"Ok","aggregateVersion":1,"aggregateId":"$id"}""")
            }
        }.use { stub ->
            val (exit, log) = step(
                "views",
                "seed",
                "--base=${stub.base}",
                "--book=$book",
                "--settings=$settings",
                "--views=2",
                "--tenants=1",
                "--users=1",
            )
            exit.assert().describedAs("the step's log:\n$log").isNotEqualTo(0)
            log.assert().contains("\"failed\":1")
        }

        val okBook = tempDir.resolve("views-seed-ok-book.tsv").toFile()
        val okSettings = tempDir.resolve("views-seed-ok-settings.tsv").toFile()
        val okSeq = AtomicInteger()
        Stub { exchange ->
            exchange.reply(
                200,
                """{"errorCode":"Ok","aggregateVersion":1,"aggregateId":"v-ok-${okSeq.incrementAndGet()}"}""",
            )
        }.use { stub ->
            val (exit, log) = step(
                "views",
                "seed",
                "--base=${stub.base}",
                "--book=$okBook",
                "--settings=$okSettings",
                "--views=2",
                "--tenants=1",
                "--users=1",
            )
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
        }
    }

    @Test
    fun `views verify fails when the rename of one view is not answered and passes when versions match`() {
        val touched = lines(
            "views-touched.tsv",
            "v-1\tt0\tu-0001\tView 1\t3\t0",
            "v-2\tt0\tu-0001\tView 2\t3\t0",
        )
        val dropped = AtomicInteger()
        Stub { exchange ->
            if (exchange.requestURI.path.contains("/view/v-1/")) {
                dropped.incrementAndGet()
                exchange.drop()
            } else {
                exchange.reply(200, """{"errorCode":"Ok","aggregateVersion":4}""")
            }
        }.use { stub ->
            val (exit, log) = step("views", "verify", "--base=${stub.base}", "--touched=$touched")
            dropped.get().assert().isEqualTo(1)
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
            log.assert().contains("\"failed\":1")
        }

        // Version mismatch returns DIFFERS (3).
        Stub { exchange ->
            exchange.reply(200, """{"errorCode":"Ok","aggregateVersion":99}""")
        }.use { stub ->
            val (exit, log) = step("views", "verify", "--base=${stub.base}", "--touched=$touched")
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(3)
        }

        // Matching versions return OK (0).
        Stub { exchange ->
            exchange.reply(200, """{"errorCode":"Ok","aggregateVersion":4}""")
        }.use { stub ->
            val (exit, log) = step("views", "verify", "--base=${stub.base}", "--touched=$touched")
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
        }
    }

    @Test
    fun `views settings fails when a setting call is not answered and passes when versions match`() {
        val settings = lines(
            "views-settings.tsv",
            "t0\tu-0000\tdef-0\t1\t0",
            "t0\t(shared)\torders\t1\t0",
        )
        Stub { exchange ->
            if (exchange.requestURI.path.contains("/preferences")) {
                exchange.drop()
            } else {
                exchange.reply(200, """{"errorCode":"Ok","aggregateVersion":2}""")
            }
        }.use { stub ->
            val (exit, log) = step("views", "settings", "--version=9x", "--base=${stub.base}", "--settings=$settings")
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
            log.assert().contains("\"failed\":1")
        }

        val mismatchSettings = lines(
            "views-settings-mismatch.tsv",
            "t0\tu-0000\tdef-0\t1\t0",
        )
        Stub { exchange ->
            exchange.reply(200, """{"errorCode":"Ok","aggregateVersion":9}""")
        }.use { stub ->
            val (exit, log) = step(
                "views",
                "settings",
                "--version=9x",
                "--base=${stub.base}",
                "--settings=$mismatchSettings",
            )
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(3)
        }

        val okSettings = lines(
            "views-settings-ok.tsv",
            "t0\tu-0000\tdef-0\t1\t0",
            "t0\t(shared)\torders\t1\t0",
        )
        Stub { exchange ->
            exchange.reply(200, """{"errorCode":"Ok","aggregateVersion":2}""")
        }.use { stub ->
            val (exit, log) = step("views", "settings", "--version=9x", "--base=${stub.base}", "--settings=$okSettings")
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
        }
    }

    @Test
    fun `views traffic keeps in its book a view whose rename was not answered and exits non-zero`() {
        val book = lines(
            "views-traffic-book.tsv",
            "v-1\tt0\tu-0001\tView 1\t1\t0",
            "v-2\tt0\tu-0001\tView 2\t1\t0",
            "v-3\tt0\tu-0001\tView 3\t1\t0",
        )
        Stub { exchange ->
            when {
                exchange.requestURI.path.contains("/view/v-1/") -> exchange.drop()
                exchange.requestURI.path.contains("/view/v-2/") -> exchange.reply(500, """{"errorCode":"Err"}""")
                else -> exchange.reply(200, """{"errorCode":"Ok","aggregateVersion":2}""")
            }
        }.use { stub ->
            val (exit, log) = step(
                "views",
                "traffic",
                "--version=9x",
                "--base=${stub.base}",
                "--book=$book",
                "--seconds=1",
                "--concurrency=4",
            )
            book.readLines().filter { it.isNotBlank() }.map { it.substringBefore('\t') }.assert()
                .describedAs("the step's log:\n$log")
                .containsExactly("v-1", "v-2", "v-3")
            exit.assert().describedAs("the step's log:\n$log").isNotEqualTo(0)
        }

        // Healthy traffic with --create passes.
        val createBook = lines("views-create-book.tsv", "v-1\tt0\tu-0001\tView 1\t1\t0")
        val seq = AtomicInteger()
        Stub { exchange ->
            exchange.reply(
                200,
                """{"result":{"status":"succeeded","version":1},"ref":{"id":"n-${seq.incrementAndGet()}"}}""",
            )
        }.use { stub ->
            val (exit, log) = step(
                "views",
                "traffic",
                "--version=v10",
                "--base=${stub.base}",
                "--book=$createBook",
                "--seconds=1",
                "--create=2",
                "--concurrency=2",
            )
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
            createBook.readLines().filter { it.isNotBlank() }.assert().hasSize(3)
        }
    }

    private companion object {
        /** What a list query of the events answers. */
        const val LISTED =
            """{"list":[{"aggregateId":"o-00000000"},{"aggregateId":"o-00000001"}],"limited":false}"""
    }
}

/** What `parallel` does of a task that throws, and what a command that runs it then does. */
class ParallelFailureTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `parallel counts and tells of each task that threw, an error or an exception, and runs the others`() {
        val told = CopyOnWriteArrayList<String?>()
        val done = CopyOnWriteArrayList<Int>()
        // One at a time: a task that threw and kept its permit would hold back the next for good.
        val (failures, log) = printed {
            parallel(0 until 5, limit = 1, onFailure = { told += it.message }) { index ->
                when (index) {
                    0 -> throw AssertionError("an assertion")
                    1 -> error("an exception")
                    3 -> throw StackOverflowError("another error")
                    else -> done += index
                }
            }
        }
        failures.assert().isEqualTo(3L)
        told.assert().containsExactly("an assertion", "an exception", "another error")
        done.assert().containsExactly(2, 4)
        log.lines().assert().containsExactly(
            "task 0 failed: java.lang.AssertionError: an assertion",
            "task 1 failed: java.lang.IllegalStateException: an exception",
            "task 3 failed: java.lang.StackOverflowError: another error",
        )
        parallel(0 until 2, limit = 2) {}.assert().isEqualTo(0L)
    }

    @ParameterizedTest
    @ValueSource(classes = [AssertionError::class, IllegalStateException::class])
    fun `traffic fails when one of its workers throws, whatever the others confirm`(thrown: Class<Throwable>) {
        val book = tempDir.resolve("book.tsv").toFile()
        book.writeText("o-00000000\tt0\tc-000000\tCREATED\t1\t20\n")
        Stub { exchange ->
            exchange.reply(200, """{"result":{"status":"succeeded","version":1}}""")
        }.use { stub ->
            val arguments = listOf(
                "traffic",
                "--version=v10",
                "--base=${stub.base}",
                "--book=$book",
                "--seconds=60",
                "--create=1",
                "--concurrency=2",
            )
            val (exit, log) = printed {
                RehearsalDriver(arguments) { worker ->
                    if (worker == 0) throw thrown.getConstructor().newInstance()
                    Random(worker)
                }.run()
            }
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
            log.assert().contains("task 0 failed: ${thrown.name}")
                .contains("\"created\":1", "\"unexpected\":1", "\"errors\":{\"${thrown.name}\":1}")
        }
    }
}
