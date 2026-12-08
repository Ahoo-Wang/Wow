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

package me.ahoo.wow.migrate

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * Every value of the configuration that may be given as `env:NAME` is read from the environment, and every other one
 * written so is refused, naming it, rather than read as a file or a tenant of that literal name (#7885).
 */
internal class ConfigEnvironmentTest {
    @TempDir
    lateinit var directory: Path

    private fun configWith(properties: Map<String, String>): Path {
        val values = mapOf(
            "map" to "\"migration-map.json\"",
            "source" to "{ \"uri\": \"env:SOURCE_URI\", \"database\": \"env:SOURCE_DB\" }",
            "target" to "{ \"type\": \"postgres\", \"jdbcUrl\": \"env:PG_URL\", \"username\": \"env:PG_USER\", " +
                "\"password\": \"env:PG_PASSWORD\" }",
        ) + properties
        return directory.resolve("migrate-data.json").also { path ->
            val json = values.entries.joinToString(",\n", "{\n", "\n}") { (key, value) -> "\"$key\": $value" }
            Files.writeString(path, json)
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refused")
    fun `a value read as written, given as env, is refused, naming it`(property: String, json: Map<String, String>) {
        assertThrows<MigrationException> { MigrationConfig.read(configWith(json)) }.message.assert()
            .contains("The configuration's \"$property\" is \"env:")
            .contains("only the connection strings are read from the environment")
    }

    @Test
    fun `a compensation service no node can be named is refused, naming it`() {
        listOf("order/service", "order#service", "order service", "-order").forEach { service ->
            val compensation = "{ \"database\": \"compensation_db\", \"service\": \"$service\" }"
            assertThrows<MigrationException> { MigrationConfig.read(configWith(mapOf("compensation" to compensation))) }
                .message.assert().describedAs(service).isEqualTo(
                    "The configuration's \"compensation.service\" is \"$service\", which no node can be named: a " +
                        "service's name is letters, digits, '.', '_' and '-' alone, starting with a letter or a digit, " +
                        "at most 253 characters.",
                )
        }
        MigrationConfig.read(
            configWith(mapOf("compensation" to "{ \"database\": \"d\", \"service\": \"order-service\" }"))
        )
            .compensation?.service.assert().isEqualTo("order-service")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("readFromEnvironment")
    fun `a connection string given as env is read from the environment`(
        property: String,
        json: Map<String, String>,
        read: (MigrationConfig) -> String?,
    ) {
        val environment = mapOf(
            "SOURCE_URI" to "mongodb://source:27017",
            "SOURCE_DB" to "example_db",
            "PG_URL" to "jdbc:postgresql://db:5432/wow",
            "PG_USER" to "wow",
            "PG_PASSWORD" to "secret",
            "MONGO_URI" to "mongodb://target:27017",
            "MONGO_DB" to "wow",
            "LEDGER_DB" to "compensation_db",
            "LEDGER_URI" to "mongodb://ledger:27017",
        )
        read(MigrationConfig.read(configWith(json)).resolved { environment[it] }).assert().describedAs(property)
            .isEqualTo(environment.getValue(property))
    }

    @Test
    fun `every value refused is named at once, and a run prints it as FAILED and fails`() {
        val path = configWith(mapOf("map" to "\"env:MAP\"", "checkpoint" to "\"env:CHECKPOINT\""))
        val output = ByteArrayOutputStream()
        MigrateData(PrintStream(output, true)).run(listOf("check", "--config", path.toString()))
            .assert().isEqualTo(MigrateData.FAILED)
        output.toString().assert().contains(
            "FAILED The configuration's \"map\" is \"env:MAP\", \"checkpoint\" is \"env:CHECKPOINT\", but only the " +
                "connection strings are read from the environment",
        )
    }

    companion object {
        private val NONE = emptyMap<String, String>()

        private fun row(variable: String, json: Map<String, String>, read: (MigrationConfig) -> String?): Arguments =
            Arguments.of(variable, json, read)

        @JvmStatic
        fun refused(): List<Arguments> = listOf(
            Arguments.of("map", mapOf("map" to "\"env:MAP\"")),
            Arguments.of("manifests", mapOf("manifests" to "[\"manifest.json\", \"env:MANIFEST\"]")),
            Arguments.of("checkpoint", mapOf("checkpoint" to "\"env:CHECKPOINT\"")),
            Arguments.of("classpath", mapOf("classpath" to "[\"env:LIBS\"]")),
            Arguments.of("partitions", mapOf("partitions" to "{ \"env:CONTEXT\": 4 }")),
            Arguments.of("tenants", mapOf("tenants" to "{ \"env:TYPE\": \"acme\" }")),
            Arguments.of("tenants.example.inventory", mapOf("tenants" to "{ \"example.inventory\": \"env:TENANT\" }")),
            Arguments.of(
                "compensation.service",
                mapOf("compensation" to "{ \"database\": \"compensation_db\", \"service\": \"env:SERVICE\" }"),
            ),
        )

        @JvmStatic
        fun readFromEnvironment(): List<Arguments> {
            val compensation = mapOf(
                "compensation" to
                    "{ \"database\": \"env:LEDGER_DB\", \"service\": \"order-service\", \"uri\": \"env:LEDGER_URI\" }",
            )
            val mongo = mapOf(
                "target" to "{ \"type\": \"mongo\", \"uri\": \"env:MONGO_URI\", \"database\": \"env:MONGO_DB\" }",
            )
            return listOf(
                row("SOURCE_URI", NONE) { it.source.uri },
                row("SOURCE_DB", NONE) { it.source.database },
                row("PG_URL", NONE) { it.target.jdbcUrl },
                row("PG_USER", NONE) { it.target.username },
                row("PG_PASSWORD", NONE) { it.target.password },
                row("MONGO_URI", mongo) { it.target.uri },
                row("MONGO_DB", mongo) { it.target.database },
                row("LEDGER_DB", compensation) { it.compensation?.database },
                row("LEDGER_URI", compensation) { it.compensation?.uri },
            )
        }
    }
}
