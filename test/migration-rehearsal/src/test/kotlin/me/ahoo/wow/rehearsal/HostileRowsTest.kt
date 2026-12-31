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

import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.wow.rehearsal.driver.RehearsalDriver
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.InetSocketAddress
import java.nio.file.Path

/**
 * `driver hostile` judges a V10 view store by the file it is given and by nothing else: it passes on the states the
 * file holds, and names the view and the field of any other answer.
 */
class HostileRowsTest {
    @TempDir
    lateinit var tempDir: Path

    private val expected = """
        {
          "tenant": "t0",
          "owner": "u-hostile",
          "views": {
            "plain": {
              "version": 2,
              "state": {"config": {"ref": {"${'$'}ref": "x", "note": "kept"}, "long": 9007199254740993, "scale": 2.50,
                "none": null, "list": [1, null]}}
            },
            "nul": {
              "version": 1,
              "refusedBy": {"postgres": "jsonb takes no NUL"},
              "state": {"config": {"text": "a\u0000b"}}
            }
          }
        }
    """.trimIndent()

    /** `driver hostile` on [store] against a host that answers [answers] by view id, 404 for any other. */
    private fun hostile(store: String, answers: Map<String, String>): Pair<Int, String> =
        hostileResponses(store, answers.mapValues { (_, body) -> 200 to body })

    /** `driver hostile` on [store] against a host that answers each view with the status and body of [answers]. */
    private fun hostileResponses(store: String, answers: Map<String, Pair<Int, String>>): Pair<Int, String> {
        val file = tempDir.resolve("expected.json").toFile().apply { writeText(expected) }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val id = exchange.requestURI.path.removePrefix("/view-store/view/").removeSuffix("/state")
            val owned = exchange.requestHeaders.getFirst("Wow-Tenant") == "t0" &&
                exchange.requestHeaders.getFirst("Wow-Owner") == "u-hostile"
            val answer = if (owned) answers[id] else null
            val status = answer?.first ?: 404
            val bytes = (answer?.second ?: "{}").toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val out = ByteArrayOutputStream()
        val before = System.out to System.err
        PrintStream(out, true).let {
            System.setOut(it)
            System.setErr(it)
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            return RehearsalDriver(listOf("hostile", "--base=$base", "--expected=$file", "--store=$store")).run() to
                out.toString().trim()
        } finally {
            System.setOut(before.first)
            System.setErr(before.second)
            server.stop(0)
        }
    }

    private fun view(config: String, version: Int = 2) = """{"version":$version,"state":{"config":$config}}"""

    /**
     * What V10 may answer about `nul`, which postgres refuses and mongo keeps, and what is then wrong of each: null
     * when nothing is.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '\u0000',
        nullValues = ["-"],
        textBlock = """
            absent                     | 404 | {}                         | - | V10 does not hold it
            present                    | 200 | {"version":1,"state":@}    | postgres refuses it (jsonb takes no NUL), yet V10 holds it | -
            present, said to be so     | 200 | {"version":1,"deleted":false,"state":@} | postgres refuses it (jsonb takes no NUL), yet V10 holds it | -
            deleted                    | 200 | {"version":1,"deleted":true,"state":@} | postgres refuses it (jsonb takes no NUL), yet V10 holds it deleted, at version 1 | V10 holds it deleted, at version 1
            deleted, without its state | 200 | {"version":3,"deleted":true} | postgres refuses it (jsonb takes no NUL), yet V10 holds it deleted, at version 3 | V10 holds it deleted, at version 3
            a failure of the host      | 500 | {"status":500}             | V10 does not say whether it holds it: http-500 {"status":500} | V10 does not say whether it holds it: http-500 {"status":500}
            a host that is not ready   | 503 | {"status":503}             | V10 does not say whether it holds it: http-503 {"status":503} | V10 does not say whether it holds it: http-503 {"status":503}
            a caller it refuses        | 403 | {"status":403}             | V10 does not say whether it holds it: http-403 {"status":403} | V10 does not say whether it holds it: http-403 {"status":403}
            no JSON                    | 200 | <html>                     | V10 does not say whether it holds it: http-200 | V10 does not say whether it holds it: http-200
            no version                 | 200 | {"state":@}                | V10 does not say whether it holds it: http-200 {"state" | V10 does not say whether it holds it: http-200 {"state"
            no state                   | 200 | {"version":1}              | V10 does not say whether it holds it: http-200 {"version":1} | V10 does not say whether it holds it: http-200 {"version":1}
            no telling if it is deleted | 200 | {"version":1,"deleted":"no","state":@} | V10 does not say whether it holds it: http-200 | V10 does not say whether it holds it: http-200""",
    )
    fun `it takes a view for absent only when V10 says so`(
        what: String,
        status: Int,
        body: String,
        refused: String?,
        kept: String?,
    ) {
        val answer = status to body.replace("@", """{"config":$NUL}""")
        val answers = mapOf("plain" to (200 to view(PLAIN)), "nul" to answer)
        for ((store, problem) in listOf("postgres" to refused, "mongo" to kept)) {
            val (exit, log) = hostileResponses(store, answers)
            exit.assert().describedAs("$what on $store:\n$log").isEqualTo(if (problem == null) 0 else 3)
            log.lines().filter { it.startsWith("P1 ") }.assert().hasSize(if (problem == null) 0 else 1)
                .allMatch { it.startsWith("P1 nul: $problem") }
        }
    }

    @Test
    fun `it passes on the states the file holds, their members in any order, on a store that keeps every row`() {
        val (exit, log) = hostile("mongo", mapOf("plain" to view(PLAIN), "nul" to view(NUL, version = 1)))
        exit.assert().describedAs(log).isEqualTo(0)
        log.assert().isEqualTo("""{"command":"hostile","store":"mongo","rows":2,"refused":0,"broken":0}""")
    }

    @Test
    fun `it wants no view its store refuses, and names the one it finds`() {
        val (exit, log) = hostile("postgres", mapOf("plain" to view(PLAIN)))
        exit.assert().describedAs(log).isEqualTo(0)
        log.assert().isEqualTo("""{"command":"hostile","store":"postgres","rows":2,"refused":1,"broken":0}""")

        val (found, why) = hostile("postgres", mapOf("plain" to view(PLAIN), "nul" to view(NUL, version = 1)))
        found.assert().describedAs(why).isEqualTo(3)
        why.assert().contains("P1 nul: postgres refuses it (jsonb takes no NUL), yet V10 holds it")
    }

    @Test
    fun `it names a view V10 does not hold and one at another version`() {
        val (exit, log) = hostile("mongo", mapOf("plain" to view(PLAIN, version = 1)))
        exit.assert().describedAs(log).isEqualTo(3)
        log.assert().contains("P1 plain: V10 holds version 1, not 2")
        log.assert().contains("P1 nul: V10 does not hold it")
        log.assert().contains(""""rows":2,"refused":0,"broken":2}""")
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '\u0000',
        textBlock = """
            an object made a text                 | {"${'$'}ref":"x","note":"kept"} | "{ref: x}" | state.config.ref: V10 holds "{ref: x}"
            a member dropped                      | ,"note":"kept"             |            | state.config.ref.note: V10 holds nothing
            a member added                        | "note":"kept"              | "note":"kept","db":1 | state.config.ref.db: V10 holds 1, expected nothing
            a long rounded as a double rounds it  | 9007199254740993           | 9007199254740992 | state.config.long: V10 holds 9007199254740992
            a scale dropped                       | 2.50                       | 2.5        | state.config.scale: V10 holds 2.5, expected 2.50
            a number made a text                  | 2.50                       | "2.50"     | state.config.scale: V10 holds "2.50"
            a null dropped                        | "none":null,               |            | state.config.none: V10 holds nothing, expected null
            a null in a list dropped              | [1,null]                   | [1]        | state.config.list[1]: V10 holds nothing, expected null""",
    )
    fun `it names the field of a state that changed`(what: String, from: String, to: String?, difference: String) {
        val changed = PLAIN.replace(from, to.orEmpty())
        changed.assert().describedAs(what).isNotEqualTo(PLAIN)
        val (exit, log) = hostile("mongo", mapOf("plain" to view(changed), "nul" to view(NUL, version = 1)))
        exit.assert().describedAs(log).isEqualTo(3)
        log.assert().contains("P1 plain: $difference")
    }

    @Test
    fun `every row the seed writes has its expected state, and no state is of a row it does not write`() {
        val rehearsal = File("rehearsal")
        val seeded = Regex("^view\\(\"([^\"]+)\"", RegexOption.MULTILINE)
            .findAll(rehearsal.resolve("seed-hostile.js").readText()).map { it.groupValues[1] }.toList()
        val expected = JsonMapper.builder().build().readTree(rehearsal.resolve("hostile-expected.json")).get("views")
        seeded.assert().isNotEmpty().containsExactlyElementsOf(expected.propertyNames())
    }

    private companion object {
        const val PLAIN =
            """{"none":null,"long":9007199254740993,"list":[1,null],"ref":{"${'$'}ref":"x","note":"kept"},"scale":2.50}"""
        const val NUL = """{"text":"a\u0000b"}"""
    }
}
