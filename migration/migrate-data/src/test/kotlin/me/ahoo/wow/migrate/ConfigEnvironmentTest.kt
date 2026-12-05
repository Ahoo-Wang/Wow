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
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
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
            "target" to "{ \"type\": \"postgres\", \"jdbcUrl\": \"env:PG_URL\", \"password\": \"env:PG_PASSWORD\" }",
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
            "PG_PASSWORD" to "secret",
            "LEDGER_DB" to "compensation_db",
            "LEDGER_URI" to "mongodb://ledger:27017",
        )
        read(MigrationConfig.read(configWith(json)).resolved { environment[it] }).assert().describedAs(property)
            .isEqualTo(environment.getValue(property))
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
            return listOf(
                row("SOURCE_URI", NONE) { it.source.uri },
                row("SOURCE_DB", NONE) { it.source.database },
                row("PG_URL", NONE) { it.target.jdbcUrl },
                row("PG_PASSWORD", NONE) { it.target.password },
                row("LEDGER_DB", compensation) { it.compensation?.database },
                row("LEDGER_URI", compensation) { it.compensation?.uri },
            )
        }
    }
}
