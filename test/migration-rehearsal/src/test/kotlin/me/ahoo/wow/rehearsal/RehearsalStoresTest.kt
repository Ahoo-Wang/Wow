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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.nio.file.Path

/**
 * The functions of `rehearsal/rehearse.sh` that put a cut-over on its store, taken from the script as they are: one
 * variable, `OFFLINE_STORE`, chooses the store of either cut-over, and what the target of an import, a host's settings
 * and the map say follows from it; and the steps that judge what migrate-data printed: `refused_by_name`, which holds
 * `check` to naming what a store cannot hold, and `compared`.
 */
class RehearsalStoresTest {
    @TempDir
    lateinit var work: Path

    private val rehearsal = File("rehearsal").absoluteFile
    private val script = rehearsal.resolve("rehearse.sh").readText()

    /** The function [name] of the script, whole: to the brace that closes it, past those of its here-documents. */
    private fun function(name: String): String {
        val from = script.indexOf("\n$name() {")
        from.assert().describedAs("$name in rehearse.sh").isNotNegative()
        val lines = script.substring(from + 1).lines()
        if (lines.first().endsWith("}")) return lines.first()
        var document: String? = null
        val last = lines.indexOfFirst { line ->
            when {
                document != null -> false.also { if (line == document) document = null }
                "<<" in line -> false.also { document = HERE_DOCUMENT.find(line)!!.groupValues[1] }
                else -> line == "}"
            }
        }
        return lines.take(last + 1).joinToString("\n")
    }

    /** What the lines of [script] that choose the stores set, then [functions], then [body], run by bash. */
    private fun run(offlineStore: String, functions: List<String>, body: String): Pair<Int, String> {
        val stores = script.lines().let { lines ->
            val from = lines.indexOfFirst { it.startsWith("OFFLINE_STORE=") }
            lines.subList(from, lines.indexOf("esac") + 1).joinToString("\n")
        }
        val text = listOf(
            "set -euo pipefail",
            "REHEARSAL='$rehearsal' WORK='$work' OFFLINE_STORE='$offlineStore' MIGRATE_IN=runner",
            "MONGO_PORT=27017 POSTGRES_PORT=5432 TARGET_MONGO_URI='mongodb://localhost:27018/?replicaSet=rs0'",
            "V10_HOME=/v10 VIEWS_HOME=/views MANIFEST='$rehearsal/migration-map.json' VIEWS_MANIFEST=\"\$MANIFEST\"",
            stores,
        ) + functions.map(::function) + body
        val process = ProcessBuilder("bash", "-c", text.joinToString("\n")).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText().trim()
        return process.waitFor() to output
    }

    private fun json(name: String): JsonNode = MAPPER.readTree(work.resolve(name).toFile())

    @ParameterizedTest
    @CsvSource("mongo,mongo,postgres", "postgres,postgres,mongo")
    fun `one variable gives each cut-over its store, target and map`(
        offlineStore: String,
        offline: String,
        online: String,
    ) {
        val (exit, output) = run(
            offlineStore,
            listOf("store_of", "write_map", "target_json", "write_config"),
            "write_config offline\nwrite_config example",
        )
        exit.assert().describedAs(output).isZero()
        for ((database, store) in listOf("offline" to offline, "example" to online)) {
            val config = json("migrate-data-$database.json")
            val target = config.get("target")
            target.get("type").asString().assert().isEqualTo(store)
            if (store == "mongo") {
                target.get("uri").asString().assert().isEqualTo("mongodb://localhost:27018/?replicaSet=rs0")
                target.get("database").asString().assert().isEqualTo(database)
            } else {
                target.get("jdbcUrl").asString().assert().isEqualTo("jdbc:postgresql://localhost:5432/$database")
            }
            // MongoDB holds every hostile row; the one PostgreSQL cannot hold is left out by name.
            val map = json(config.get("map").asString())
            val excluded = map.get("excluded").toList().map { it.get("stream").asString() }
            excluded.assert().isEqualTo(if (store == "mongo") emptyList<String>() else listOf("hostile-nul"))
        }
    }

    @Test
    fun `a host starts on its cut-over's store`() {
        val (_, output) = run(
            "mongo",
            listOf("store_of", "on_target"),
            """
                TARGET_DB=offline; (on_target ,dev echo views)
                TARGET_DB=example; (on_target "" echo v10)
            """.trimIndent(),
        )
        output.lines().assert().containsExactly(
            "views --spring.profiles.active=mongo,dev " +
                "--spring.mongodb.uri=mongodb://localhost:27018/?replicaSet=rs0 --wow.mongo.database=offline",
            "v10 --spring.profiles.active=postgres --spring.datasource.url=jdbc:postgresql://localhost:5432/example",
        )
    }

    @Test
    fun `a store the rehearsal does not know ends it`() {
        val (exit, output) = run("oracle", emptyList(), "echo started")
        exit.assert().isNotZero()
        output.assert().contains("OFFLINE_STORE=oracle is no V10 store").doesNotContain("started")
    }

    /**
     * `refused_by_name` for a cut-over into [store], whose configuration `write_config` wrote, with a `check` that
     * prints [printed] and exits with [code]. The `check` runs on the map its configuration names, and one that leaves
     * a row out is not the check the step is for: it says so and exits with 99.
     */
    private fun refusedByName(store: String, code: Int, printed: String): Pair<Int, String> = run(
        if (store == "postgres") "mongo" else "postgres",
        listOf("store_of", "write_map", "target_json", "write_config", "refused_by_name"),
        """
            write_config example
            TARGET_DB=example
            now_ms() { echo 0; }
            log() { echo "${'$'}*"; }
            record() { echo "${'$'}1 ${'$'}3 ${'$'}4"; }
            migrate() {
              python3 -c '$LEFT_OUT' "${'$'}WORK/migrate-data-${'$'}TARGET_DB.json" || return 99
              echo '$printed'
              return $code
            }
            refused_by_name refused
        """.trimIndent(),
    )

    @ParameterizedTest
    @CsvSource(
        // PostgreSQL cannot hold hostile-nul: check fails and names it.
        "postgres, 1, PROBLEM the stream hostile-nul holds a NUL, 1, 1",
        // MongoDB holds every row: there is nothing to name.
        "mongo, 0, Mapping check passed., 0, 0",
    )
    fun `check says what it must of the rows a store cannot hold`(
        store: String,
        code: Int,
        printed: String,
        refused: Int,
        named: Int,
    ) {
        refusedByName(store, code, printed)
            .assert().isEqualTo(0 to """refused 0 {"refused": $refused, "named": $named}""")
    }

    @ParameterizedTest
    @CsvSource(
        "postgres, 0, WARNING the stream hostile-nul, 'P1 hostile-nul: postgres cannot hold it, and check does not name it'",
        "postgres, 1, no connection to hostile-nul, 'P1 hostile-nul: postgres cannot hold it, and check does not name it'",
        "postgres, 5, PROBLEM the stream hostile-nul holds a NUL, 'check exited with 5, not 1'",
        // A check that never ran, or failed for another reason, has shown nothing.
        "postgres, 127, No such file or directory, 'check exited with 127, not 1'",
        "mongo, 1, connection refused, 'check exited with 1, not 0'",
        "mongo, 1, PROBLEM the stream hostile-dbref is refused, 'check exited with 1, not 0'",
    )
    fun `any other outcome of check ends the rehearsal, with its log`(
        store: String,
        code: Int,
        printed: String,
        why: String,
    ) {
        val (exit, output) = refusedByName(store, code, printed)
        exit.assert().describedAs(output).isEqualTo(1)
        output.lines().assert().contains(why, printed)
        output.assert().contains("refused 1 ")
    }

    @ParameterizedTest
    @CsvSource(
        // The hostile row whose difference is explained makes every comparison exit with 4.
        "''",
        "MISSING view-store.view t0/v-1 v2: 9.x stream s-2 (command c-2) is not in the log",
        "'DIFFERS PrepareKey order_no/1: 9.x t0/o-1, V10 t0/o-2'",
        "DIFFERS PrepareKey order_no/1: its value has no id at orderId",
        "DIFFERS 9.x execution e-1: V10 does not park it",
    )
    fun `a comparison passes on explained states alone, not on what else compare found`(found: String) {
        work.resolve("printed").toFile().writeText(
            "DIFFERS view-store.view t0/hostile-non-finite v1: config.decimals[0]: 9.x \"NaN\", V10 \"NaN\"\n$found\n" +
                "Comparison done: 1 instances of [view-store.view] differ. Explain each kind of difference.\n",
        )
        val (exit, output) = run(
            "mongo",
            listOf("compared"),
            """
                STEPS="${'$'}WORK/steps.jsonl" EXPLAINED_KINDS='view-store.view:config.decimals[]'
                log() { echo "${'$'}*"; }
                step() { cp "${'$'}WORK/printed" "${'$'}WORK/${'$'}1.log"; echo '{"exit": 4}' >"${'$'}STEPS"; }
                compared compare migrate compare
            """.trimIndent(),
        )
        exit.assert().describedAs(output).isEqualTo(if (found.isEmpty()) 0 else 1)
        if (found.isNotEmpty()) output.lines().assert().contains(found)
    }

    @Test
    fun `a comparison that fails ends the rehearsal, with its log`() {
        val failed = "FAILED the 9.x snapshot v-1 of view-store.view: 9.x snapshot v-1 has no state."
        val (exit, output) = run(
            "mongo",
            listOf("compared"),
            """
                STEPS="${'$'}WORK/steps.jsonl"
                log() { echo "${'$'}*"; }
                step() { echo '$failed' >"${'$'}WORK/${'$'}1.log"; echo '{"exit": 1}' >"${'$'}STEPS"; }
                compared compare migrate compare
            """.trimIndent(),
        )
        exit.assert().isEqualTo(1)
        output.lines().assert().contains("compare exited with 1; its log:", failed)
    }

    private companion object {
        val MAPPER: JsonMapper = JsonMapper.builder().build()
        val HERE_DOCUMENT = Regex("<<'?(\\w+)'?")

        /** Python: prints the instances the map of the configuration in `argv[1]` leaves out, and fails if any. */
        const val LEFT_OUT = "import json, pathlib, sys; config = pathlib.Path(sys.argv[1]); " +
            """map = config.parent / json.loads(config.read_text())["map"]; """ +
            """out = json.loads(map.read_text()).get("excluded", []); print(*out); sys.exit(bool(out))"""
    }
}
