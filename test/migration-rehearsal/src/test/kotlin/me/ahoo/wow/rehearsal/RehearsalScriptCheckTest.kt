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
import java.nio.file.Files
import java.nio.file.Path

/**
 * Verifies `standby_refuses`, `activate_hosts`, `exports_nothing`, `export_refused`, `compared` and `start_hosts`,
 * extracted verbatim from `rehearsal/rehearse.sh` (#9070): no step may exit 0 when a host fails to start, to refuse on
 * standby or to activate cleanly, when the rollback before V10 writes finds a stream to export, when the one after them
 * is refused for another reason than the types V10 wrote, or when a comparison's log does not show that every
 * difference is explained.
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

    /**
     * Runs [command] as `rehearse.sh` runs its steps, errexit on, with the functions [names] of it and [stubs] in place
     * of what they call; its steps are in `$STEPS`, which are printed last.
     */
    private fun rehearse(names: List<String>, stubs: String, command: String): Pair<Int, String> {
        val functions = names.joinToString("\n") { name ->
            // A function of one line, or up to the brace that closes it.
            """eval "$(awk '/^$name\(\) \{.*\}$/ { print; exit } /^$name\(\) \{/,/^\}/' "${'$'}REHEARSAL")""""
        }
        val script = """
            |set -euo pipefail
            |REHEARSAL='${rehearseScript.absolutePath}'
            |WORK='${Files.createTempDirectory(tempDir, "work")}'
            |STEPS="${'$'}WORK/steps.jsonl"
            |: >"${'$'}STEPS"
            |trap 'cat "${'$'}STEPS"' EXIT
            |eval "$(awk '/^EXPLAINED_KINDS=/,/\}"$/' "${'$'}REHEARSAL")"
            |$functions
            |$stubs
            |$command
        """.trimMargin()
        return bash(script)
    }

    /** `compared` over a comparison that prints [log] and exits with [code]. */
    private fun compared(log: String, code: Int = 4): Pair<Int, String> {
        val printed = Files.writeString(Files.createTempFile(tempDir, "compare", ".log"), log)
        return rehearse(
            listOf("log", "now_ms", "record", "step", "compared"),
            "compare() { cat '$printed'; return $code; }",
            "compared compare compare",
        )
    }

    /** The summary of a comparison in which [instances] of [aggregates] differ, the orders alone when none is named. */
    private fun differ(instances: Int, vararg aggregates: String) =
        "Comparison done: $instances instances of ${aggregates.toList().ifEmpty { listOf("example-service.order") }} " +
            "differ. Explain each kind of difference (a known 9.x defect or an intended change) before the cut-over."

    /** What `compared` says of a log without the one summary its lines ask for, of [instances] of [aggregates]. */
    private fun asksFor(instances: Int, vararg aggregates: String) =
        "the DIFFERS lines ask for the one summary " +
            "'Comparison done: $instances instances of ${aggregates.toList()} differ.', and the log has ["

    /** Holds that `compared` fails on [log], and that it says [why]. */
    private fun unexplained(what: String, vararg log: String, why: String) {
        val (exit, out) = compared(log.joinToString("") { "$it\n" })
        exit.assert().describedAs("$what:\n$out").isEqualTo(1)
        out.assert().describedAs(what).contains(why, "compare: its log does not explain every difference")
    }

    @Test
    fun `compared passes a comparison without a difference, and one whose every difference is explained`() {
        val (equal, said) = compared("Comparison done: every state compared equals its 9.x snapshot\n", code = 0)
        equal.assert().describedAs(said).isEqualTo(0)

        val (exit, out) = compared(
            """
            example-service.order compared: 9 instances, 9 compared, 2 differ
            DIFFERS example-service.order o-1 v2: ${'$'}access.province: 9.x "P1", V10 "P2"
            DIFFERS example-service.order o-2 v3: ${'$'}access.province: 9.x "P1", V10 (none)
            DIFFERS view-store.dataset_wording w-1 v2: ${'$'}deleted: 9.x true, V10 false; title: 9.x "a; b", V10 (none)
            DIFFERS view-store.view v-1 v1: config.decimals[0]: 9.x "NaN", V10 "NaN"
            DIFFERS view-store.view v-2 v1: config.decimals[1]: 9.x "NaN", V10 "NaN"; config.doubles[12]: 9.x 1, V10 2
            ${differ(5, "example-service.order", "view-store.dataset_wording", "view-store.view")}
            """.trimIndent() + "\n",
        )
        exit.assert().describedAs(out).isEqualTo(0)
        out.assert().contains("compare: every difference is an explained kind")
    }

    @Test
    fun `compared reads every kind of value compare renders, on either side`() {
        val values = listOf(
            "(none)", "null", "true", "-1.50", "1E+400", "9007199254740993", "\"\"", "\"(none)\"",
            "\"a \\\"b\\\"; c: 9.x 1, V10 2\"", "[]", "[1,null,{\"a\":\"; \"}]", "{\"a.b\":{\"\$c\":[]}}",
        )
        val lines = values.flatMap { value ->
            listOf("9.x $value, V10 \"P2\"", "9.x \"P1\", V10 $value", "9.x $value, V10 $value")
        }.mapIndexed { index, sides ->
            "DIFFERS example-service.order o-$index v2: \$access.province: $sides; \$access.province: $sides"
        }
        val (exit, out) = compared((lines + differ(lines.size)).joinToString("") { "$it\n" })
        exit.assert().describedAs(out).isEqualTo(0)
    }

    @Test
    fun `compared fails when the comparison ends with neither equal nor differing states`() {
        for (code in listOf(1, 2, 130)) {
            val (exit, out) = compared("$PROVINCE\n${differ(1)}\n", code)
            exit.assert().describedAs(out).isEqualTo(1)
            out.assert().contains("compare exited with $code")
        }
    }

    @Test
    fun `compared fails unless the summary counts the instances the log names`() {
        fun counts(lines: Int) = if (lines == 0) asksFor(0) else asksFor(lines, "example-service.order")
        unexplained("an empty log", why = counts(0))
        unexplained("a log of nothing compared", "Comparing in the time zone UTC", why = counts(0))
        unexplained("a log cut short before its summary", PROVINCE, why = counts(1))
        unexplained("a summary alone", differ(1), why = counts(0))
        unexplained("a summary of none", differ(0), why = counts(0))
        unexplained("a summary of no aggregate", "Comparison done: 0 instances of [] differ.", why = counts(0))
        unexplained("fewer lines than counted", PROVINCE, differ(2), why = counts(1))
        unexplained("more lines than counted", PROVINCE, "$ORDER_2 $ACCESS", differ(1), why = counts(2))
        unexplained("a count that only begins as the lines'", PROVINCE, differ(10), why = counts(1))
        unexplained("one instance named twice", PROVINCE, PROVINCE, differ(2), why = counts(1))
        unexplained("two summaries", PROVINCE, differ(1), differ(1), why = counts(1))
    }

    @Test
    fun `compared fails on a line whose every part does not read as a difference`() {
        fun unread(part: String) = "no difference to read in '$part'"
        unexplained("no part", "$ORDER_2 ", differ(1), why = ORDER_2)
        unexplained("a part of no field", "$ORDER_2 the state", differ(1), why = unread("the state"))
        unexplained("a last part of no field", "$PROVINCE; items[0", differ(1), why = unread("items[0"))
        unexplained("a first part of no field", "$ORDER_2 items[0; $ACCESS", differ(1), why = unread("items[0"))
        unexplained("a part cut short", "$PROVINCE; status: 9.x \"PA", differ(1), why = unread("status: 9.x \"PA"))
        val key = "DIFFERS PrepareKey order-no/1: 9.x o-1, V10 o-2"
        unexplained("a line of another shape", key, PROVINCE, differ(1), why = key)
    }

    @Test
    fun `compared fails on a value cut short or followed by anything, an explained kind's and a deletion's too`() {
        fun unread(aggregate: String, line: String, part: String) =
            unexplained(line, line, differ(1, aggregate), why = "no difference to read in '$part'")

        val province = "\$access.province: 9.x \"P1\""
        for (part in listOf(
            "\$access.province: 9.x \"P1",
            "$province, V",
            "$province, V10 ",
            "$province, V10 \"P",
            "$province, V10 (non",
            "$province, V10 [\"P2\"",
            "$province, V10 {\"a\":1",
            "$province, V10 \"P2\" and more",
            "$province, V10 P2",
            "\$access.province: 9.x P1, V10 \"P2\"",
        )) {
            unread("example-service.order", "$ORDER_2 $part", part)
        }

        val deleted = "\$deleted: 9.x true"
        for ((line, part) in listOf(
            "$deleted, V" to "$deleted, V",
            "$deleted, V10 fals" to "$deleted, V10 fals",
            "$deleted, V10 false; unreadable" to "unreadable",
            "$deleted, V10 false; " to "",
            "$deleted, V10 false; title: 9.x \"a" to "title: 9.x \"a",
            "title: 9.x \"a\", V10 \"; $deleted, V10 false" to "title: 9.x \"a\", V10 \"",
        )) {
            unread("view-store.dataset_wording", "DIFFERS view-store.dataset_wording w-1 v2: $line", part)
        }
    }

    @Test
    fun `compared fails unless the summary names the aggregates the log names`() {
        val order = "example-service.order"
        val wording = "view-store.dataset_wording"
        val deleted = "DIFFERS $wording w-1 v2: \$deleted: 9.x true, V10 false"
        fun names(vararg lines: String) = asksFor(lines.size, *lines)
        unexplained("another aggregate", PROVINCE, differ(1, wording), why = names(order))
        unexplained("an aggregate no line names", PROVINCE, differ(1, order, wording), why = names(order))
        unexplained(
            "an aggregate the summary does not name",
            PROVINCE,
            deleted,
            differ(2, order),
            why = names(order, wording),
        )
        unexplained(
            "an aggregate named twice",
            PROVINCE,
            deleted,
            differ(2, order, order),
            why = names(order, wording),
        )
        // compare compares one aggregate after another, and its summary names them as it went.
        unexplained(
            "the aggregates in another order",
            PROVINCE,
            deleted,
            differ(2, wording, order),
            why = names(order, wording),
        )
        unexplained("no aggregate", PROVINCE, differ(1).replace("[$order]", "[]"), why = names(order))
    }

    @Test
    fun `compared fails on a number JSON has not, an explained kind's and a deletion's too`() {
        val deleted = "DIFFERS view-store.dataset_wording w-1 v2: \$deleted: 9.x true, V10 false"
        for (value in listOf("NaN", "Infinity", "-Infinity")) {
            for (part in listOf(
                "\$access.province: 9.x $value, V10 \"$value\"",
                "\$access.province: 9.x \"$value\", V10 $value",
                "\$access.province: 9.x [1,$value], V10 (none)",
            )) {
                unexplained(part, "$ORDER_2 $part", differ(1), why = "no difference to read in '$part'")
            }
            val part = "x: 9.x 1, V10 {\"a\":$value}"
            unexplained(
                "a deletion, then $part",
                "$deleted; $part",
                differ(1, "view-store.dataset_wording"),
                why = "no difference to read in '$part'",
            )
        }
    }

    @Test
    fun `compared takes a deletion for one only where compare writes it, as the first difference`() {
        val wording = "DIFFERS view-store.dataset_wording w-1 v2:"
        val deleted = "\$deleted: 9.x true, V10 false"
        val title = "title: 9.x \"a\", V10 (none)"
        val summary = differ(1, "view-store.dataset_wording")
        for (line in listOf("$wording $deleted", "$wording $deleted; $title")) {
            val (exit, out) = compared("$line\n$summary\n")
            exit.assert().describedAs("$line:\n$out").isEqualTo(0)
        }
        unexplained("a deletion after", "$wording $title; $deleted", summary, why = "view-store.dataset_wording:title")
    }

    @Test
    fun `compared fails on a difference no explained kind covers, for its aggregate`() {
        val price = "items[3].price: 9.x 1, V10 2"
        val wording = "DIFFERS view-store.dataset_wording w-1 v2:"
        unexplained("a field", "$PROVINCE; $price", differ(1), why = "example-service.order:items[].price")
        unexplained(
            "a field explained of another aggregate",
            "DIFFERS view-store.view v-1 v2: $ACCESS",
            differ(1, "view-store.view"),
            why = "view-store.view:\$access.province",
        )
        unexplained(
            "a deletion explained of another aggregate",
            "$ORDER_2 \$deleted: 9.x true, V10 false",
            differ(1),
            why = "example-service.order:\$deleted",
        )
        unexplained(
            "a deletion by V10 alone",
            "$wording \$deleted: 9.x false, V10 true",
            differ(1, "view-store.dataset_wording"),
            why = "view-store.dataset_wording:\$deleted",
        )
        unexplained(
            "a deletion mark that is no boolean",
            "$wording \$deleted: 9.x 1, V10 false",
            differ(1, "view-store.dataset_wording"),
            why = "view-store.dataset_wording:\$deleted",
        )
        for (value in listOf("\$deleted: 9.x true, ", "a; \$deleted: 9.x true, V10 false")) {
            unexplained(
                "a deletion only a value tells of",
                "$wording title: 9.x \"$value\", V10 \"\"",
                differ(1, "view-store.dataset_wording"),
                why = "view-store.dataset_wording:title",
            )
        }
    }

    @Test
    fun `compared fails on what no kind explains, a line of it or its summary alone`() {
        listOf(
            "MISSING example-service.order o-3 v3: 9.x committed it",
            "FAILED the 9.x snapshot o-3 of order: unreadable",
            "Comparison done: 1 instances of [example-service.order] miss the latest stream 9.x committed to them",
            "Comparison done: 1 confirmed keys of the PrepareKeys [order-no] are not reserved for their owners in V10",
            "Comparison done: 1 unresolved 9.x executions are not parked in V10",
        ).forEach { never ->
            unexplained("before the summary: $never", PROVINCE, never, differ(1), why = never)
            unexplained("after the summary: $never", PROVINCE, differ(1), never, why = never)
        }
    }

    /** What `export_refused` says of a `migrate` that prints [printed] and exits with [code]. */
    private fun exportRefused(vararg printed: String, code: Int = 1): Pair<Int, String> {
        val output = Files.createTempFile(tempDir, "export", ".out")
        Files.write(output, printed.toList())
        return rehearse(
            listOf("log", "now_ms", "record", "step", "export_refused"),
            """
            |KIND_JOBS=0
            |migrate() { KIND_JOBS=$((KIND_JOBS + 1)); cat '$output'; echo '{"containerMillis":1000}'; return $code; }
            """.trimMargin(),
            """
            |step export-refused 0 export_refused
            |echo "KIND_JOBS=${'$'}KIND_JOBS"
            """.trimMargin(),
        )
    }

    /** What `export_refused` verified of a dry run, as its last line says it. */
    private fun verified(
        code: Int = 1,
        refused: Boolean = true,
        orders: Boolean = true,
        views: Boolean = true,
        conflicts: Int = 0,
    ) = """"data":{"exit":$code,"refused":$refused,"orders":$orders,"views":$views,"conflicts":$conflicts}"""

    @Test
    fun `export_refused passes when the orders and the views are each refused for their new event`() {
        val (exit, out) = exportRefused(ORDER, ORDERS, VIEW, VIEWS, REFUSED)
        exit.assert().describedAs(out).isEqualTo(0)
        // The step's data is what it verified, not the last line of the kind arm's Job, which it counted.
        out.assert().contains(verified(), "KIND_JOBS=1")
    }

    @Test
    fun `export_refused looks for the sentence migrate-data refuses an export with`() {
        val source = File(MIGRATE_DATA).readText()
        val sentence = REFUSAL_LITERALS.findAll(source).single().value
            .let { literals -> LITERAL.findAll(literals).joinToString("") { it.groupValues[1] } }
        sentence.assert().isEqualTo(REFUSED)
    }

    @Test
    fun `export_refused fails on an export refused for the orders or the views alone, or for another reason`() {
        fun refused(what: String, vararg printed: String, code: Int = 1, why: String) {
            val (exit, out) = exportRefused(*printed, code = code)
            exit.assert().describedAs("$what:\n$out").isEqualTo(1)
            out.assert().describedAs(what).contains(why)
        }

        val nothing = verified(refused = false, orders = false, views = false)
        refused("a configuration it cannot read", "FAILED migrate-data.json: no such file", why = nothing)
        refused("nothing printed", why = nothing)
        val switchBack = "VERDICT view-store: roll back by switching back: 9.x holds every stream V10 holds"
        refused("the orders alone", ORDER, ORDERS, switchBack, REFUSED, why = verified(views = false))
        refused("the views alone", VIEW, VIEWS, REFUSED, why = verified(orders = false))
        refused("the views' verdict alone", ORDER, ORDERS, VIEWS, REFUSED, why = verified(views = false))
        refused("the orders' event alone", ORDER, VIEW, VIEWS, REFUSED, why = verified(orders = false))
        val paid = ORDER.replace("OrderCreated@2", "OrderPaid@2")
        refused("another event of the order", paid, ORDERS, VIEW, VIEWS, REFUSED, why = verified(orders = false))
        refused("no refusal of the whole", ORDER, ORDERS, VIEW, VIEWS, why = verified(refused = false))
        val conflict = "  CONFLICT example.order o-1 v3: 9.x holds another stream"
        refused("a stream of 9.x", ORDER, conflict, ORDERS, VIEW, VIEWS, REFUSED, why = verified(conflicts = 1))
        for (code in listOf(0, 137)) {
            refused("exit $code", ORDER, ORDERS, VIEW, VIEWS, REFUSED, code = code, why = verified(code = code))
        }
    }

    @Test
    fun `the rollback after V10 wrote its own types is refused for a reason, not by an exit code`() {
        rehearseScript.readLines().filter { "step export-refused " in it }.assert()
            .containsExactly("step export-refused 0 export_refused")
    }

    /** [command] over hosts that launch and come up, but for the calls of [failing], such as `launch_v10` or `await v10`. */
    private fun hosts(command: String, vararg failing: String): Pair<Int, String> {
        fun code(call: String) = if (call in failing) 1 else 0
        return rehearse(
            listOf("log", "now_ms", "record", "step", "start_hosts"),
            """
            |V10_URL=http://v10 VIEWS_URL=http://views
            |launch_v10() { echo "launch_v10 ${'$'}1"; return ${code("launch_v10")}; }
            |launch_views() { echo "launch_views ${'$'}1"; return ${code("launch_views")}; }
            |await_http() {
            |  echo "await ${'$'}2 ${'$'}1"
            |  case "${'$'}2" in v10) return ${code("await v10")} ;; views) return ${code("await views")} ;; esac
            |}
            """.trimMargin(),
            command,
        )
    }

    @Test
    fun `start_hosts fails when either host fails to launch or to come up, whatever the other does`() {
        // In a step, which turns errexit off, and on its own, as the dual run starts them.
        for (command in listOf("step start 0 start_hosts", "start_hosts")) {
            val (passed, log) = hosts(command)
            passed.assert().describedAs("$command:\n$log").isEqualTo(0)
            for (failing in listOf("launch_v10", "launch_views", "await v10", "await views")) {
                val (exit, out) = hosts(command, failing)
                exit.assert().describedAs("$command, $failing fails:\n$out").isEqualTo(1)
            }
            val (neither, out) = hosts(command, "await v10", "await views")
            neither.assert().describedAs("$command, neither comes up:\n$out").isEqualTo(1)
        }
    }

    @Test
    fun `start_hosts launches both hosts as it is asked, and waits for each`() {
        hosts("start_hosts standby").second.lines().assert().containsExactly(
            "launch_v10 standby",
            "launch_views standby",
            "await v10 http://v10",
            "await views http://views",
        )
    }

    private fun dryRunDone(streams: Int): String =
        "Dry run done: $streams streams would be exported; nothing was written."

    private companion object {
        /** A line of `compare` up to its differences, a difference EXPLAINED_KINDS explains, and a line of it. */
        const val ORDER_2 = "DIFFERS example-service.order o-2 v2:"
        const val ACCESS = "\$access.province: 9.x \"P1\", V10 \"P2\""
        const val PROVINCE = "DIFFERS example-service.order o-1 v2: $ACCESS"

        /** The lines of an export refused for the orders and the views V10 created. */
        const val CLOSED = "no rollback by export: the window closed at 2026-01-01T00:00:00Z, when V10 first " +
            "committed a type 9.x cannot read"
        const val FIRST = "(5 streams, the first committed at 2026-01-01T00:00:00Z)"
        const val ORDER = "  REFUSED the V10 event example.order.OrderCreated@2 of example.order has no 9.x event in " +
            "the map $FIRST"
        const val ORDERS = "VERDICT example: $CLOSED"
        const val VIEW = "  REFUSED the V10 event view-store.view.ViewCreated@2 of view-store.view has no 9.x event " +
            "in the map $FIRST"
        const val VIEWS = "VERDICT view-store: $CLOSED"
        const val REFUSED = "Export refused: 9.x cannot read what is REFUSED above, or keep both streams of a " +
            "CONFLICT; nothing was written. An export covers only the event types 9.x already had."

        /** Where migrate-data prints [REFUSED], and the string literals it is written in there. */
        const val MIGRATE_DATA = "../../migration/migrate-data/src/main/kotlin/me/ahoo/wow/migrate/MigrateData.kt"
        val REFUSAL_LITERALS = Regex("\"Export refused: [^\"]*\"(?:\\s*\\+\\s*\"[^\"]*\")*")
        val LITERAL = Regex("\"([^\"]*)\"")
    }
}
