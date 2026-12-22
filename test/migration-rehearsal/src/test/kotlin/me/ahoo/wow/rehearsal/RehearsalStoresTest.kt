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
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.nio.file.Path

/**
 * The functions of `rehearsal/rehearse.sh` that put a cut-over on its store, taken from the script as they are: one
 * variable, `OFFLINE_STORE`, chooses the store of either cut-over, and what the target of an import, a host's settings
 * and the map say follows from it; and `refused_by_name`, which holds `check` to naming what a store cannot hold.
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

    /** `refused_by_name` on PostgreSQL, with `check` printing [printed] and exiting with [code]. */
    private fun refusedByName(code: Int, printed: String, unnamed: String): Pair<Int, String> {
        work.resolve("migrate-data-example.json").toFile().writeText("""{"map": "migration-map-postgres.json"}""")
        return run(
            "mongo",
            listOf("store_of", "refused_by_name"),
            """
                TARGET_DB=example UNNAMED='$unnamed'
                now_ms() { echo 0; }
                record() { echo "${'$'}1 ${'$'}3 ${'$'}4"; }
                migrate() { grep -q '"migration-map.json"' "${'$'}WORK/migrate-data-${'$'}TARGET_DB.json"; echo '$printed'; return $code; }
                refused_by_name refused
            """.trimIndent(),
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "hostile-other"])
    fun `check names a row the store cannot hold, and passing over it breaks the rule`(unnamed: String) {
        refusedByName(1, "PROBLEM the stream hostile-nul holds a NUL", unnamed)
            .assert().isEqualTo(0 to """refused 0 {"refused": 1, "named": 1}""")

        val (exit, output) = refusedByName(0, "WARNING hostile-nul", unnamed)
        exit.assert().isEqualTo(1)
        output.assert().contains("P1 hostile-nul: postgres cannot hold it, and check does not name it")
            .contains("""refused 1 {"refused": 1, "named": 0}""")
    }

    @Test
    fun `a known defect passes until check names the row`() {
        refusedByName(0, "Mapping check passed.", "hostile-nul")
            .assert().isEqualTo(0 to """refused 0 {"refused": 1, "named": 0}""")

        val (exit, output) = refusedByName(1, "PROBLEM the stream hostile-nul holds a NUL", "hostile-nul")
        exit.assert().isEqualTo(1)
        output.assert().contains("check names hostile-nul now: take it out of UNNAMED")
    }

    private companion object {
        val MAPPER: JsonMapper = JsonMapper.builder().build()
        val HERE_DOCUMENT = Regex("<<'?(\\w+)'?")
    }
}
