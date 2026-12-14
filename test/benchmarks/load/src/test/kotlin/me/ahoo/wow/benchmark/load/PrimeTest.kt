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

package me.ahoo.wow.benchmark.load

import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Executors

/** Verifies `prime` exit status and `prime.json` reporting on success and refused deposits (#9081). */
class PrimeTest {
    @TempDir
    lateinit var tempDir: Path

    private fun runPrime(status: Int, accounts: Int = 5): Pair<Int, String> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            val body = if (status == 200) """{"status":"succeeded"}""" else """{"error":"busy"}"""
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val executor = Executors.newFixedThreadPool(2)
        val out = tempDir.resolve("status-$status").toFile()
        try {
            val http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .executor(executor)
                .build()
            val options = Options.parse(
                listOf(
                    "--accounts=$accounts",
                    "--concurrency=2",
                    "--out=${out.absolutePath}",
                ),
            )
            val exit = prime(Client(http), listOf(URI.create("http://127.0.0.1:${server.address.port}")), options)
            return exit to out.resolve("prime.json").readText()
        } finally {
            executor.shutdownNow()
            server.stop(0)
        }
    }

    @Test
    fun `prime exits 0 when every deposit succeeds`() {
        val (exit, json) = runPrime(200, accounts = 4)
        exit.assert().isEqualTo(0)
        json.assert().contains(""""accounts": 4""")
        json.assert().contains(""""failed": 0""")
    }

    @Test
    fun `prime exits 1 and still writes prime json when deposits are refused`() {
        val (exit, json) = runPrime(503, accounts = 4)
        exit.assert().isEqualTo(1)
        json.assert().contains(""""accounts": 4""")
        json.assert().contains(""""failed": 4""")
    }
}
