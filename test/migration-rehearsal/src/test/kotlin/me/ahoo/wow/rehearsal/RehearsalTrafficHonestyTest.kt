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
import me.ahoo.wow.rehearsal.driver.Endpoints
import me.ahoo.wow.rehearsal.driver.OrderRef
import me.ahoo.wow.rehearsal.driver.Outcome
import me.ahoo.wow.rehearsal.driver.RehearsalDriver
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.PrintStream
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Unit tests for [RehearsalDriver] and [me.ahoo.wow.rehearsal.driver.ViewsDriver] traffic honesty: `traffic` passes
 * only when the host confirmed something at a higher version, applied nothing without one or to another aggregate, and
 * every refusal it met was a race its command can lose, and lost.
 */
class RehearsalTrafficHonestyTest {
    @TempDir
    lateinit var tempDir: Path

    private class Stub(private val answer: (HttpExchange) -> Unit) : Closeable {
        private val executor = Executors.newVirtualThreadPerTaskExecutor()
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base: URI = URI.create("http://127.0.0.1:${server.address.port}")

        init {
            server.executor = executor
            server.createContext("/") { exchange -> answer(exchange) }
            server.start()
        }

        override fun close() {
            server.stop(0)
            executor.close()
        }
    }

    /** A command on an order or a view the host is asked for: its [number] among those, and its [path]. */
    private class Asked(val number: Int, val path: String) {
        /** The order or view its path names; for a creation whose path names none, one the host chose. */
        val id: String = ID.find(path)?.groupValues?.get(1) ?: "n-$number"

        /** Whether it tags an order, which an order of any status takes. */
        val tags: Boolean get() = path.endsWith("/tags") || path.endsWith("/tag-order")
        val pays: Boolean get() = path.endsWith("/pay") || path.endsWith("/pay-order")
    }

    private fun HttpExchange.reply(status: Int, body: String) {
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun lines(name: String, vararg lines: String): File =
        tempDir.resolve(name).toFile().apply { writeText(lines.joinToString("\n", postfix = "\n")) }

    /**
     * Runs a driver command whose workers draw the same commands every time. Of two workers, each begins with a payment
     * when the book holds one new order; over eight, one of them tags an order and fills a cart by its third command.
     */
    private fun step(vararg args: String): Pair<Int, String> {
        val out = ByteArrayOutputStream()
        val printed = PrintStream(out, true)
        val before = System.out to System.err
        System.setOut(printed)
        System.setErr(printed)
        try {
            return RehearsalDriver(args.toList()) { Random(it + 1) }.run() to out.toString().trim()
        } finally {
            System.setOut(before.first)
            System.setErr(before.second)
        }
    }

    /** The words of a driver command for [kind]: the view store's part is `views …`. */
    private fun part(kind: String): Array<String> = if (kind == "views") arrayOf("views") else emptyArray()

    /** A small book of [kind], 4 views or as many [orders], each at version 1. */
    private fun book(kind: String, orders: Int = 8): File = if (kind == "views") {
        lines("traffic-views.tsv", *Array(4) { "v-$it\tt0\tu-0001\tView $it\t1\t0" })
    } else {
        lines("traffic-orders.tsv", *Array(orders) { "o-0000000$it\tt0\tc-000000\tCREATED\t1\t20" })
    }

    /**
     * Runs `traffic` of [kind] (orders or views) over a small book for [seconds], or until it created [create], against
     * a [version] host that answers a command on an order or a view with [answer], and every cart command with [cart].
     */
    private fun traffic(
        kind: String,
        version: String,
        seconds: Int = 1,
        concurrency: Int = 2,
        create: Int = 0,
        orders: Int = 8,
        cart: Pair<Int, String> = applied(version, 2, "c-000000"),
        answer: (Asked) -> Pair<Int, String>,
    ): Pair<Int, String> {
        val book = book(kind, orders)
        val asked = AtomicInteger()
        return Stub { exchange ->
            exchange.requestBody.readBytes()
            val path = exchange.requestURI.path
            val (status, body) = if ("/cart/" in path) cart else answer(Asked(asked.incrementAndGet(), path))
            exchange.reply(status, body)
        }.use { stub ->
            step(
                *part(kind),
                "traffic",
                "--version=$version",
                "--base=${stub.base}",
                "--book=$book",
                "--seconds=$seconds",
                "--create=$create",
                "--concurrency=$concurrency",
            )
        }
    }

    /**
     * How a [version] host answers a command that took the aggregate [id] to version [at]; null leaves the version out.
     */
    private fun applied(version: String, at: Int?, id: String): Pair<Int, String> {
        val nineX = version == "9x"
        val status = if (nineX) """"errorCode":"Ok","aggregateId":"$id"""" else """"status":"succeeded""""
        val field = if (nineX) "aggregateVersion" else "version"
        val result = listOfNotNull(status, at?.let { """"$field":$it""" }).joinToString(",", "{", "}")
        return 200 to if (nineX) result else """{"result":$result,"ref":{"id":"$id"}}"""
    }

    /** As [applied], at a version above that of every command [asked] before: the books start at version 1. */
    private fun moved(version: String, asked: Asked): Pair<Int, String> = applied(version, asked.number + 1, asked.id)

    private fun refused(version: String, code: String): String =
        if (version == "9x") """{"errorCode":"$code","errorMsg":"refused"}""" else """{"code":"$code"}"""

    /** How a [version] host refuses a command, of whatever kind, that lost its append to another. */
    private fun lostAppend(version: String): Pair<Int, String> =
        409 to refused(version, if (version == "9x") "EventVersionConflict" else "wow.command.contended")

    /** The number the last line of a step's [log], its JSON, gives [field]. */
    private fun number(log: String, field: String): Long =
        Regex(""""$field":(\d+)""").find(log.lines().last())!!.groupValues[1].toLong()

    @ParameterizedTest
    @CsvSource("orders,9x", "orders,v10", "views,9x", "views,v10")
    fun `traffic fails when the host answers every command 503`(kind: String, version: String) {
        val (exit, log) = traffic(kind, version) { 503 to refused(version, "Unavailable") }
        exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
        number(log, "touched").assert().isEqualTo(0L)
        number(log, "unexpected").assert().isGreaterThan(0L)
    }

    @ParameterizedTest
    @CsvSource("orders,9x", "orders,v10", "views,9x", "views,v10")
    fun `traffic fails when one command among those applied is answered 503`(kind: String, version: String) {
        val (exit, log) = traffic(kind, version) { asked ->
            if (asked.number == 2) 503 to refused(version, "Unavailable") else moved(version, asked)
        }
        exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
        number(log, "touched").assert().isGreaterThan(0L)
        number(log, "unexpected").assert().isEqualTo(1L)
    }

    @ParameterizedTest
    @CsvSource(
        // 9.x answers a store that fails with a 400.
        "orders,9x,400,BadRequest",
        "orders,v10,404,wow.aggregate.not-found",
        // One worker at a time renames a view, so what is a lost race on an order is a fault on a view.
        "views,9x,400,IllegalState",
        "views,v10,409,wow.command.contended",
    )
    fun `traffic fails on a refusal that is no lost race`(kind: String, version: String, status: Int, code: String) {
        val (exit, log) = traffic(kind, version) { asked ->
            if (asked.number == 2) status to refused(version, code) else moved(version, asked)
        }
        exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
        number(log, "unexpected").assert().isEqualTo(1L)
    }

    @ParameterizedTest
    @CsvSource(
        "9x,400,IllegalState",
        "9x,409,EventVersionConflict",
        "v10,409,example.order.wrong-status",
        "v10,409,wow.command.contended",
    )
    fun `traffic passes when a payment is refused because another worker's won`(
        version: String,
        status: Int,
        code: String,
    ) {
        // The first payment is answered once the second is there: each was sent of an order booked as created.
        val racing = CountDownLatch(2)
        val won = AtomicBoolean()
        val (exit, log) = traffic("orders", version, orders = 1) { asked ->
            if (asked.pays) {
                racing.countDown()
                racing.await(10, TimeUnit.SECONDS)
            }
            if (asked.pays && !won.compareAndSet(false, true)) {
                status to refused(version, code)
            } else {
                moved(version, asked)
            }
        }
        racing.count.assert().describedAs("payments that met no other").isEqualTo(0L)
        exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
        number(log, "touched").assert().isEqualTo(1L)
        number(log, "failed").assert().isGreaterThan(0L)
        number(log, "unexpected").assert().isEqualTo(0L)
    }

    @ParameterizedTest
    @CsvSource(
        "9x,400,IllegalState,true",
        "9x,409,EventVersionConflict,false",
        "v10,409,example.order.wrong-status,true",
        "v10,409,wow.command.contended,false",
    )
    fun `a refusal is a lost race only when another worker can win it`(
        version: String,
        status: Int,
        code: String,
        forStatus: Boolean,
    ) {
        for (concurrency in 1..2) {
            // The tags alone are applied: another worker's takes an append, and none moves an order on.
            val (exit, log) = traffic("orders", version, concurrency = concurrency) { asked ->
                if (asked.tags) moved(version, asked) else status to refused(version, code)
            }
            val alone = concurrency == 1
            val exits = if (alone || forStatus) 1 else 0
            exit.assert().describedAs("the step's log with $concurrency:\n$log").isEqualTo(exits)
            number(log, "touched").assert().isGreaterThan(0L)
            val failed = number(log, "failed")
            failed.assert().isGreaterThan(0L)
            when {
                alone -> number(log, "unexpected").assert().isEqualTo(failed)
                forStatus -> number(log, "unexpected").assert().isBetween(1L, failed)
                else -> number(log, "unexpected").assert().isEqualTo(0L)
            }
            log.contains("\"unexplained-status-conflict o-").assert().isEqualTo(!alone && forStatus)
        }
    }

    @ParameterizedTest
    @CsvSource("pay-order,CREATED", "ship-order,PAID", "receipt-order,SHIPPED")
    fun `traffic fails when an order is refused a step for a status nobody took it past`(step: String, at: String) {
        val (exit, log) = traffic("orders", "v10", orders = 1) { asked ->
            if (asked.path.endsWith("/$step")) {
                409 to refused("v10", "example.order.wrong-status")
            } else {
                moved("v10", asked)
            }
        }
        exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
        // Once for the order and its status, however often it was refused.
        number(log, "unexpected").assert().isEqualTo(1L)
        log.lines().last().assert().contains("\"unexplained-status-conflict o-00000000 still $at\":1")
    }

    @ParameterizedTest
    @CsvSource("orders,9x", "orders,v10", "views,9x", "views,v10")
    fun `traffic fails when the host answers of another aggregate`(kind: String, version: String) {
        val (exit, log) = traffic(kind, version) { applied(version, it.number + 1, "other-id") }
        exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
        number(log, "touched").assert().isEqualTo(0L)
        number(log, "unexpected").assert().isGreaterThan(0L)
        number(log, "failed").assert().isEqualTo(number(log, "unexpected"))
        log.lines().last().assert().contains("\"wrong-id other-id for ")
    }

    @ParameterizedTest
    @CsvSource(
        "9x,400,IllegalState",
        "v10,409,example.cart.wrong-status",
        "v10,409,example.order.wrong-status",
    )
    fun `traffic fails when a cart command is refused for a status`(version: String, status: Int, code: String) {
        val (exit, log) = traffic("orders", version, cart = status to refused(version, code)) { moved(version, it) }
        exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
        number(log, "touched").assert().isGreaterThan(0L)
        number(log, "unexpected").assert().isGreaterThan(0L)
    }

    @ParameterizedTest
    @CsvSource("9x,400,IllegalState", "v10,409,example.order.wrong-status")
    fun `traffic fails when a tag is refused for the order's status`(version: String, status: Int, code: String) {
        val (exit, log) = traffic("orders", version) { asked ->
            if (asked.tags) status to refused(version, code) else moved(version, asked)
        }
        exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
        number(log, "touched").assert().isGreaterThan(0L)
        number(log, "unexpected").assert().isGreaterThan(0L)
    }

    private fun Endpoints.ask(command: String): Outcome {
        val order = OrderRef("o-1", "t0", "c-1")
        return when (command) {
            "create" -> createOrder(order, "{}")
            "address" -> changeAddress(order, "{}")
            "pay" -> payOrder(order, "{}")
            "ship" -> shipOrder(order)
            "receipt" -> receiptOrder(order)
            "tag" -> tagOrder(order, "east", listOf("a"))
            else -> addCartItem("c-1", "{}")
        }
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "9x  | 409 | EventVersionConflict           | address pay ship receipt tag cart",
            "9x  | 400 | IllegalState                   | pay ship receipt",
            "9x  | 400 | BadRequest                     | ''",
            "9x  | 408 | RequestTimeout                 | ''",
            // The code of a lost race under another status than its own.
            "9x  | 409 | IllegalState                   | ''",
            "9x  | 500 | IllegalState                   | ''",
            "9x  | 400 | EventVersionConflict           | ''",
            "9x  | 503 | EventVersionConflict           | ''",
            "v10 | 409 | wow.command.contended          | address pay ship receipt tag cart",
            "v10 | 409 | wrong-status                   | pay ship receipt",
            // As the host answers it: the kernel qualifies the order's code.
            "v10 | 409 | example.order.wrong-status     | pay ship receipt",
            "v10 | 409 | example.cart.wrong-status      | ''",
            "v10 | 409 | example.order.not-wrong-status | ''",
            "v10 | 409 | wow.aggregate.exists           | ''",
            "v10 | 400 | example.order.wrong-status     | ''",
            "v10 | 500 | example.order.wrong-status     | ''",
            "v10 | 503 | wow.command.contended          | ''",
        ],
    )
    fun `a refusal is a lost race by its code, its status and its command`(
        version: String,
        status: Int,
        code: String,
        conflicting: String,
    ) {
        Stub { exchange ->
            exchange.requestBody.readBytes()
            exchange.reply(status, refused(version, code))
        }.use { stub ->
            val endpoints = Endpoints.of(version, stub.base.toString())
            val outcomes = COMMANDS.associateWith { endpoints.ask(it) }
            outcomes.values.none { it.ok }.assert().isTrue()
            outcomes.filterValues { it.conflict }.keys.joinToString(" ").assert().isEqualTo(conflicting)
            // A tag is refused for no status, so a code that a tag can lose to is an append's.
            val forStatus = conflicting.takeUnless { "tag" in it }.orEmpty()
            outcomes.filterValues { it.statusConflict }.keys.joinToString(" ").assert().isEqualTo(forStatus)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["9x", "v10"])
    fun `an answer that is no JSON is no lost race`(version: String) {
        Stub { exchange ->
            exchange.requestBody.readBytes()
            exchange.reply(409, "Conflict")
        }.use { stub ->
            val outcome = Endpoints.of(version, stub.base.toString()).ask("pay")
            outcome.ok.assert().isFalse()
            outcome.conflict.assert().isFalse()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["9x", "v10"])
    fun `traffic fails when only cart commands are applied`(version: String) {
        val (exit, log) = traffic("orders", version) { lostAppend(version) }
        exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
        number(log, "touched").assert().isEqualTo(0L)
        number(log, "unexpected").assert().isEqualTo(0L)
        // The carts' commands, on which a check that some command succeeded would have passed.
        (number(log, "commands") - number(log, "failed")).assert().isGreaterThan(0L)
    }

    @ParameterizedTest
    @CsvSource(
        // Of each, the book's version, one below it, and none.
        "orders,9x,1",
        "orders,9x,0",
        "orders,v10,",
        "views,v10,1",
        "views,v10,0",
        "views,9x,",
    )
    fun `traffic fails when no applied command comes with a higher version`(kind: String, version: String, at: Int?) {
        val (exit, log) = traffic(kind, version) { applied(version, at, it.id) }
        exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
        number(log, "touched").assert().isEqualTo(0L)
        number(log, "unexpected").assert().isGreaterThan(0L)
        number(log, "failed").assert().isEqualTo(number(log, "unexpected"))
    }

    @ParameterizedTest
    @CsvSource(
        "orders,9x,1",
        "orders,9x,",
        "orders,v10,0",
        "orders,v10,",
        "views,9x,0",
        "views,9x,",
        "views,v10,1",
        "views,v10,",
    )
    fun `traffic fails when one command among those applied comes without a higher version`(
        kind: String,
        version: String,
        at: Int?,
    ) {
        val (exit, log) = traffic(kind, version) { asked ->
            if (asked.number == 2) applied(version, at, asked.id) else moved(version, asked)
        }
        exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
        number(log, "touched").assert().isGreaterThan(0L)
        number(log, "failed").assert().isEqualTo(1L)
        number(log, "unexpected").assert().isEqualTo(1L)
        log.lines().last().assert().contains("\"unversioned $at after ")
    }

    @ParameterizedTest
    @CsvSource("orders,9x,", "orders,v10,0", "views,9x,0", "views,v10,")
    fun `traffic that creates fails when one creation comes without a version`(
        kind: String,
        version: String,
        at: Int?,
    ) {
        val (exit, log) = traffic(kind, version, seconds = 10, create = 3) { asked ->
            applied(version, if (asked.number == 2) at else 1, asked.id)
        }
        exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
        // Sent once, however it is counted.
        number(log, "commands").assert().isEqualTo(3L)
        number(log, "created").assert().isEqualTo(2L)
        number(log, "failed").assert().isEqualTo(1L)
        number(log, "unexpected").assert().isEqualTo(1L)
    }

    @ParameterizedTest
    @ValueSource(strings = ["orders", "views"])
    fun `a negative number to create is refused before anything is sent`(kind: String) {
        val asked = AtomicInteger()
        Stub { exchange ->
            exchange.requestBody.readBytes()
            val (status, body) = applied("v10", 1 + asked.incrementAndGet(), "n-1")
            exchange.reply(status, body)
        }.use { stub ->
            assertThrows<IllegalArgumentException> {
                step(
                    *part(kind),
                    "traffic",
                    "--version=v10",
                    "--base=${stub.base}",
                    "--book=${book(kind)}",
                    "--seconds=1",
                    "--create=-1",
                )
            }.message!!.assert().isEqualTo("--create must be at least 0, not -1.")
        }
        asked.get().assert().isEqualTo(0)
    }

    @Test
    fun `an older answer that comes last takes nothing back from the book`() {
        val book = lines("traffic-late-book.tsv", "o-00000000\tt0\tc-000000\tCREATED\t1\t20")
        val touched = tempDir.resolve("traffic-late-touched.tsv").toFile()
        val tagHeld = AtomicBoolean()
        val paid = AtomicBoolean()
        val paidBooked = CountDownLatch(1)
        Stub { exchange ->
            exchange.requestBody.readBytes()
            val path = exchange.requestURI.path
            // One worker waits for its tag's answer, so this is the other's: it asks again once it booked the payment.
            if (paid.get()) paidBooked.countDown()
            val (status, body) = when {
                "/cart/" in path -> applied("v10", 2, "c-000000")
                path.endsWith("/tag-order") && tagHeld.compareAndSet(false, true) -> {
                    paidBooked.await(10, TimeUnit.SECONDS)
                    applied("v10", 2, "o-00000000")
                }
                path.endsWith("/pay-order") && tagHeld.get() && paid.compareAndSet(false, true) ->
                    applied("v10", 3, "o-00000000")
                else -> lostAppend("v10")
            }
            exchange.reply(status, body)
        }.use { stub ->
            val (exit, log) = step(
                "traffic",
                "--version=v10",
                "--base=${stub.base}",
                "--book=$book",
                "--touched=$touched",
                "--seconds=2",
                "--concurrency=2",
            )
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
        }
        paidBooked.count.assert().describedAs("the payment was booked before the tag was answered").isEqualTo(0L)
        listOf(book, touched).forEach { file ->
            file.readText().trim().assert().describedAs(file.name).isEqualTo("o-00000000\tt0\tc-000000\tPAID\t3\t20")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["orders", "views"])
    fun `traffic that sends nothing fails`(kind: String) {
        val (exit, log) = traffic(kind, "v10", seconds = 0) { moved("v10", it) }
        exit.assert().describedAs("the step's log:\n$log").isEqualTo(1)
        number(log, "commands").assert().isEqualTo(0L)
    }

    @Test
    fun `views traffic fails when the book has no personal view to rename`() {
        val asked = AtomicInteger()
        Stub { exchange ->
            val (status, body) = applied("9x", 1 + asked.incrementAndGet(), "v-1")
            exchange.reply(status, body)
        }.use { stub ->
            listOf(
                lines("views-shared.tsv", "v-1\tt0\t(shared)\tView 1\t2\t0", "v-2\tt0\tu-0001\tView 2\t2\t1"),
                lines("views-empty.tsv"),
            ).forEach { book ->
                val (exit, log) =
                    step("views", "traffic", "--version=9x", "--base=${stub.base}", "--book=$book", "--seconds=1")
                exit.assert().describedAs("the step's log over ${book.name}:\n$log").isEqualTo(1)
                log.assert().contains("The book holds no personal view to rename.")
                number(log, "touched").assert().isEqualTo(0L)
            }
        }
        asked.get().assert().isEqualTo(0)
    }

    @Test
    fun `views traffic gives a view no title it already has`() {
        // As an earlier run left it, whose titles counted from 1 too: V10 answers the same title as unchanged.
        val book = lines("views-titled.tsv", "v-0\tt0\tu-0001\tView v-0 #1\t1\t0")
        val titles = CopyOnWriteArrayList<String>()
        Stub { exchange ->
            titles += Endpoints.MAPPER.readTree(exchange.requestBody.readBytes()).get("title").asString()
            val (status, body) = applied("v10", 1 + titles.size, "v-0")
            exchange.reply(status, body)
        }.use { stub ->
            val (exit, log) = step(
                "views",
                "traffic",
                "--version=v10",
                "--base=${stub.base}",
                "--book=$book",
                "--seconds=1",
                "--concurrency=1",
            )
            exit.assert().describedAs("the step's log:\n$log").isEqualTo(0)
        }
        titles.first().assert().isEqualTo("View v-0 #2")
        titles.assert().doesNotContain("View v-0 #1")
    }

    private companion object {
        /** Every command of [Endpoints], as [ask] names it. */
        val COMMANDS = listOf("create", "address", "pay", "ship", "receipt", "tag", "cart")

        /** The id of the order or the view in a command's path, on either version. */
        val ID = Regex("/(?:sales-order|order|view)/([^/]+)/")
    }
}
