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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.Closeable
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Path

/**
 * Verifies `standby_refuses`, `activate_hosts` and `exports_nothing` extracted verbatim from `rehearsal/rehearse.sh`
 * (#9070): no step may exit 0 when a host fails to refuse on standby or fails to activate cleanly, or when the rollback
 * before V10 writes finds a stream to export.
 */
class RehearsalScriptCheckTest {
    @TempDir
    lateinit var tempDir: Path

    private val rehearseScript: File = File("rehearsal/rehearse.sh").absoluteFile

    private class Stub(private val answer: (HttpExchange) -> Unit) : Closeable {
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val url: String = "http://127.0.0.1:${server.address.port}"

        init {
            server.createContext("/") { exchange -> answer(exchange) }
            server.start()
        }

        override fun close() = server.stop(0)
    }

    private fun HttpExchange.reply(status: Int, body: String) {
        val bytes = body.toByteArray()
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun runRehearsalFunction(functionName: String, url: String): Pair<Int, String> {
        val workDir = tempDir.resolve(functionName).toFile().apply { mkdirs() }
        val script = """
            set -uo pipefail
            REHEARSAL='${rehearseScript.absolutePath}'
            WORK='${workDir.absolutePath}'
            V10_URL='$url'
            VIEWS_URL='$url'
            V10_INTERNAL_URL='$url'
            VIEWS_INTERNAL_URL='$url'
            V10_SERVICE=example-service
            VIEWS_SERVICE=view-store-service
            eval "$(awk '/^internal\(\) \{/,/^\}/' "${'$'}REHEARSAL")"
            eval "$(awk '/^standby_refuses\(\) \{/,/^\}/' "${'$'}REHEARSAL")"
            eval "$(awk '/^activate_hosts\(\) \{/,/^\}/' "${'$'}REHEARSAL")"
            set +e
            $functionName
            exit $?
        """.trimIndent()
        return bash(script)
    }

    /** The exit code and the output of [script], which reads the functions it runs from `rehearse.sh`. */
    private fun bash(script: String, variables: Map<String, String> = emptyMap()): Pair<Int, String> {
        rehearseScript.exists().assert().describedAs("rehearse.sh at ${rehearseScript.path}").isTrue()
        val process = ProcessBuilder("bash", "-c", script)
            .redirectErrorStream(true)
            .apply { environment().putAll(variables) }
            .start()
        val output = process.inputStream.bufferedReader().readText().trim()
        val exitCode = process.waitFor()
        return exitCode to output
    }

    /**
     * Runs `exports_nothing` over a `migrate` that prints [printed], exits with [code] and, as the kind arm's does,
     * counts itself in `KIND_JOBS`, which the last line of the output gives.
     */
    private fun exportsNothing(vararg printed: String, code: Int = 0): Pair<Int, String> {
        val script = """
            set -uo pipefail
            WORK='${tempDir.toAbsolutePath()}'
            KIND_JOBS=0
            migrate() {
              KIND_JOBS=$((KIND_JOBS + 1))
              echo "migrate $*"
              printf '%s\n' "${'$'}PRINTED"
              return "${'$'}CODE"
            }
            eval "$(awk '/^exports_nothing\(\) \{/,/^\}/' '${rehearseScript.absolutePath}')"
            exports_nothing
            exit_code=$?
            echo "KIND_JOBS=${'$'}KIND_JOBS"
            exit "${'$'}exit_code"
        """.trimIndent()
        return bash(script, mapOf("PRINTED" to printed.joinToString("\n"), "CODE" to code.toString()))
    }

    private fun lastJsonLine(output: String): String =
        output.lines().last { it.startsWith("{") && it.endsWith("}") }

    @Test
    fun `standby_refuses fails when the standby host applies the probe command`() {
        Stub { exchange ->
            exchange.requestBody.readBytes()
            if (exchange.requestMethod == "GET") {
                exchange.reply(200, """{"standby": true}""")
            } else {
                exchange.reply(200, """{"result": {"status": "succeeded", "version": 1, "code": "Ok"}}""")
            }
        }.use { stub ->
            val (exit, out) = runRehearsalFunction("standby_refuses", stub.url)
            exit.assert().describedAs(out).isNotEqualTo(0)
            lastJsonLine(out).assert().isEqualTo("""{"refused":200}""")
        }
    }

    @Test
    fun `standby_refuses fails when probe returns 503 without wow_node_standby or host is not on standby`() {
        Stub { exchange ->
            exchange.requestBody.readBytes()
            if (exchange.requestMethod == "GET") {
                exchange.reply(200, """{"standby": true}""")
            } else {
                exchange.reply(503, """{"status": 503, "code": "other.error"}""")
            }
        }.use { stub ->
            val (exit, out) = runRehearsalFunction("standby_refuses", stub.url)
            exit.assert().describedAs(out).isNotEqualTo(0)
            lastJsonLine(out).assert().isEqualTo("""{"refused":503}""")
        }

        Stub { exchange ->
            exchange.requestBody.readBytes()
            if (exchange.requestMethod == "GET" && exchange.requestHeaders.getFirst("Wow-Service") == "view-store-service") {
                exchange.reply(200, """{"standby": false}""")
            } else if (exchange.requestMethod == "GET") {
                exchange.reply(200, """{"standby": true}""")
            } else {
                exchange.reply(503, """{"status": 503, "code": "wow.node.standby"}""")
            }
        }.use { stub ->
            val (exit, out) = runRehearsalFunction("standby_refuses", stub.url)
            exit.assert().describedAs(out).isNotEqualTo(0)
        }
    }

    @Test
    fun `standby_refuses passes when both hosts report standby and the probe is refused with 503`() {
        Stub { exchange ->
            exchange.requestBody.readBytes()
            if (exchange.requestMethod == "GET") {
                exchange.reply(200, """{"node":"n1","standby":true}""")
            } else {
                exchange.reply(503, """{"status":503,"code":"wow.node.standby"}""")
            }
        }.use { stub ->
            val (exit, out) = runRehearsalFunction("standby_refuses", stub.url)
            exit.assert().describedAs(out).isEqualTo(0)
            lastJsonLine(out).assert().isEqualTo("""{"refused":503}""")
        }
    }

    @Test
    fun `activate_hosts fails when either host refuses activation with 409`() {
        for (refusedService in listOf("example-service", "view-store-service")) {
            Stub { exchange ->
                exchange.requestBody.readBytes()
                if (exchange.requestHeaders.getFirst("Wow-Service") == refusedService) {
                    exchange.reply(409, """{"status":409,"code":"wow.node.activate.walk"}""")
                } else {
                    exchange.reply(200, """{"standby": false}""")
                }
            }.use { stub ->
                val (exit, out) = runRehearsalFunction("activate_hosts", stub.url)
                exit.assert().describedAs("refused=$refusedService\n$out").isNotEqualTo(0)
                lastJsonLine(out).assert().isEqualTo("""{"activated":1}""")
            }
        }
    }

    @Test
    fun `activate_hosts fails when a host answers 200 but remains on standby`() {
        Stub { exchange ->
            exchange.requestBody.readBytes()
            if (exchange.requestHeaders.getFirst("Wow-Service") == "example-service") {
                exchange.reply(200, """{"standby": true}""")
            } else {
                exchange.reply(200, """{"standby": false}""")
            }
        }.use { stub ->
            val (exit, out) = runRehearsalFunction("activate_hosts", stub.url)
            exit.assert().describedAs(out).isNotEqualTo(0)
            lastJsonLine(out).assert().isEqualTo("""{"activated":1}""")
        }
    }

    @Test
    fun `activate_hosts passes when both hosts activate cleanly`() {
        Stub { exchange ->
            exchange.requestBody.readBytes()
            exchange.reply(200, """{"node":"n1","standby":false,"activatedBy":"rehearsal"}""")
        }.use { stub ->
            val (exit, out) = runRehearsalFunction("activate_hosts", stub.url)
            exit.assert().describedAs(out).isEqualTo(0)
            lastJsonLine(out).assert().isEqualTo("""{"activated":2}""")
        }
    }

    @Test
    fun `exports_nothing passes when the dry run finds no stream`() {
        val (exit, out) = exportsNothing("example.order scanned", dryRunDone(0))
        exit.assert().describedAs(out).isEqualTo(0)
        lastJsonLine(out).assert().isEqualTo("""{"streams":0}""")
        // The report and a failed step's log read what the dry run printed.
        out.lines().assert().contains("migrate export --dry-run", "example.order scanned", dryRunDone(0))
    }

    @Test
    fun `exports_nothing fails when the dry run finds a stream V10 wrote`() {
        for (streams in listOf(1, 10)) {
            val (exit, out) = exportsNothing(dryRunDone(streams))
            exit.assert().describedAs(out).isNotEqualTo(0)
            lastJsonLine(out).assert().isEqualTo("""{"streams":$streams}""")
        }
    }

    @Test
    fun `exports_nothing fails when the dry run does not say once how many streams it found`() {
        val unsaid = listOf(
            arrayOf("example.order scanned"),
            arrayOf("Dry run done: nothing was appended."),
            arrayOf("example.order: ${dryRunDone(0)}"),
            arrayOf(dryRunDone(0), dryRunDone(0)),
            arrayOf(dryRunDone(0), dryRunDone(1)),
        )
        for (printed in unsaid) {
            val (exit, out) = exportsNothing(*printed)
            exit.assert().describedAs(out).isNotEqualTo(0)
            lastJsonLine(out).assert().isEqualTo("""{"streams":null}""")
        }
    }

    @Test
    fun `exports_nothing fails when the dry run fails, whatever it printed`() {
        val (exit, out) = exportsNothing(dryRunDone(0), code = 1)
        exit.assert().describedAs(out).isNotEqualTo(0)
        lastJsonLine(out).assert().isEqualTo("""{"streams":0}""")
    }

    @Test
    fun `exports_nothing runs migrate in the shell that counts the kind arm's Jobs`() {
        // The kind arm's migrate prints its container's time last, which is not the step's data here.
        val (exit, out) = exportsNothing(dryRunDone(0), """{"containerMillis":1000}""")
        exit.assert().describedAs(out).isEqualTo(0)
        lastJsonLine(out).assert().isEqualTo("""{"streams":0}""")
        out.lines().last().assert().isEqualTo("KIND_JOBS=1")
    }

    @Test
    fun `the rollback before V10 writes requires that nothing would be exported`() {
        rehearseScript.readLines().filter { "step rollback-before-dry-run " in it }.assert()
            .containsExactly("step rollback-before-dry-run 0 exports_nothing")
    }

    private fun dryRunDone(streams: Int): String =
        "Dry run done: $streams streams would be exported; nothing was written."
}
