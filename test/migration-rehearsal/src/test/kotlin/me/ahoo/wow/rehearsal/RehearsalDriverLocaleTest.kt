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
import me.ahoo.wow.rehearsal.driver.RehearsalDriver
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Locale independence of [RehearsalDriver] and [me.ahoo.wow.rehearsal.driver.ViewsDriver] (#9097): step JSON lines and
 * formatted aggregate/customer/user ids stay valid ASCII JSON and ASCII digits under every JVM default locale.
 */
@ResourceLock(Resources.LOCALE)
class RehearsalDriverLocaleTest {
    @TempDir
    lateinit var tempDir: Path

    private class Stub(private val answer: (HttpExchange) -> Unit) : Closeable {
        private val server: HttpServer =
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val base: String = "http://127.0.0.1:${server.address.port}"

        init {
            server.createContext("/") { exchange -> answer(exchange) }
            server.start()
        }

        override fun close() = server.stop(0)
    }

    private fun HttpExchange.replyOk(body: String) {
        requestBody.use { it.readAllBytes() }
        val bytes = body.toByteArray()
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun runDriver(vararg args: String): Pair<Int, String> {
        val captured = ByteArrayOutputStream()
        val before = System.out
        System.setOut(PrintStream(captured, true))
        try {
            val exit = RehearsalDriver(args.toList()).run()
            return exit to captured.toString().lines().last { it.startsWith("{") && it.endsWith("}") }
        } finally {
            System.setOut(before)
        }
    }

    private fun withLocale(locale: Locale, block: () -> Unit) {
        val before = Locale.getDefault()
        Locale.setDefault(locale)
        try {
            block()
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun `seed prints valid JSON and ASCII ids in every default locale`() {
        val paths = CopyOnWriteArrayList<String>()
        val aggregateIds = CopyOnWriteArrayList<String>()
        Stub { exchange ->
            paths += exchange.requestURI.path
            exchange.requestHeaders.getFirst("Command-Aggregate-Id")?.let { aggregateIds += it }
            exchange.replyOk("""{"errorCode":"Ok","aggregateVersion":1,"result":{"status":"succeeded"}}""")
        }.use { stub ->
            for (locale in LOCALES) {
                paths.clear()
                aggregateIds.clear()
                withLocale(locale) {
                    val book = tempDir.resolve("seed-${locale.toLanguageTag()}.tsv").toFile()
                    val (exit, line) = runDriver(
                        "seed",
                        "--version=9x",
                        "--base=${stub.base}",
                        "--book=${book.absolutePath}",
                        "--orders=2",
                    )
                    val tag = locale.toLanguageTag()
                    exit.assert().describedAs("$tag: $line").isEqualTo(0)
                    val tree = Endpoints.MAPPER.readTree(line)
                    tree.get("orders").asInt().assert().describedAs("$tag: $line").isEqualTo(2)
                    tree.get("failed").asInt().assert().describedAs("$tag: $line").isEqualTo(0)
                    tree.get("seconds").isNumber.assert().describedAs("$tag: $line").isTrue()
                    tree.get("perSecond").isNumber.assert().describedAs("$tag: $line").isTrue()
                    aggregateIds.sorted().assert().describedAs(tag).containsExactly("o-00000000", "o-00000001")
                    paths.any { it.contains("/owner/c-000000/cart/add_cart_item") }.assert().describedAs(tag).isTrue()
                }
            }
        }
    }

    @Test
    fun `traffic create and cart traffic emit valid JSON and ASCII ids under comma and Arabic-Indic locales`() {
        val paths = CopyOnWriteArrayList<String>()
        // Above the version of the order below, and higher at each answer: only that is progress.
        val version = AtomicInteger(4)
        Stub { exchange ->
            paths += exchange.requestURI.path
            exchange.replyOk("""{"result":{"status":"succeeded","version":${version.incrementAndGet()}}}""")
        }.use { stub ->
            for (locale in listOf(Locale.GERMANY, Locale.forLanguageTag("ar-EG"))) {
                val tag = locale.toLanguageTag()
                withLocale(locale) {
                    paths.clear()
                    val createBook = tempDir.resolve("traffic-create-$tag.tsv").toFile().apply {
                        writeText("o-00000000\tt0\tc-000000\tCREATED\t1\t20\n")
                    }
                    val (createExit, createLine) = runDriver(
                        "traffic",
                        "--version=v10",
                        "--base=${stub.base}",
                        "--book=${createBook.absolutePath}",
                        "--seconds=1",
                        "--create=1",
                        "--concurrency=1",
                    )
                    createExit.assert().describedAs("$tag: $createLine").isEqualTo(0)
                    Endpoints.MAPPER.readTree(createLine).get("created").asInt().assert().isEqualTo(1)
                    paths.assert().describedAs(tag).contains("/example/order/n-v10-000001/create-order")

                    paths.clear()
                    val mixBook = tempDir.resolve("traffic-mix-$tag.tsv").toFile().apply {
                        writeText("o-00000000\tt0\tc-000000\tRECEIVED\t4\t20\n")
                    }
                    val (mixExit, mixLine) = runDriver(
                        "traffic",
                        "--version=v10",
                        "--base=${stub.base}",
                        "--book=${mixBook.absolutePath}",
                        "--seconds=1",
                        "--concurrency=2",
                    )
                    mixExit.assert().describedAs("$tag: $mixLine").isEqualTo(0)
                    val mixTree = Endpoints.MAPPER.readTree(mixLine)
                    mixTree.get("failed").asInt().assert().describedAs("$tag: $mixLine").isEqualTo(0)
                    mixTree.get("seconds").isNumber.assert().describedAs("$tag: $mixLine").isTrue()
                    paths.any { it.matches(Regex("/example/cart/c-\\d{6}/add-cart-item")) }
                        .assert().describedAs("$tag paths: $paths").isTrue()
                }
            }
        }
    }

    @Test
    fun `views seed prints valid JSON and ASCII user ids under comma and Arabic-Indic locales`() {
        val paths = CopyOnWriteArrayList<String>()
        val seq = AtomicInteger()
        Stub { exchange ->
            paths += exchange.requestURI.path
            exchange.replyOk(
                """{"errorCode":"Ok","aggregateVersion":1,"aggregateId":"v-${seq.incrementAndGet()}"}""",
            )
        }.use { stub ->
            for (locale in LOCALES) {
                paths.clear()
                val tag = locale.toLanguageTag()
                withLocale(locale) {
                    val book = tempDir.resolve("views-book-$tag.tsv").toFile()
                    val settings = tempDir.resolve("views-settings-$tag.tsv").toFile()
                    val (exit, line) = runDriver(
                        "views",
                        "seed",
                        "--base=${stub.base}",
                        "--book=${book.absolutePath}",
                        "--settings=${settings.absolutePath}",
                        "--views=2",
                        "--tenants=1",
                        "--users=1",
                    )
                    exit.assert().describedAs("$tag: $line").isEqualTo(0)
                    val tree = Endpoints.MAPPER.readTree(line)
                    tree.get("views").asInt().assert().describedAs("$tag: $line").isEqualTo(2)
                    tree.get("failed").asInt().assert().describedAs("$tag: $line").isEqualTo(0)
                    tree.get("seconds").isNumber.assert().describedAs("$tag: $line").isTrue()
                    tree.get("perSecond").isNumber.assert().describedAs("$tag: $line").isTrue()
                    paths.any { it.contains("/owner/u-0000/") }.assert().describedAs(tag).isTrue()
                }
            }
        }
    }

    private companion object {
        val LOCALES = listOf(
            Locale.US,
            Locale.CHINA,
            Locale.forLanguageTag("en-DE"),
            Locale.GERMANY,
            Locale.FRANCE,
            Locale.forLanguageTag("pt-BR"),
            Locale.forLanguageTag("ar-EG"),
        )
    }
}
