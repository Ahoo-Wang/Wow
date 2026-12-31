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

package me.ahoo.wow.postgres

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The module's SQL runs on its stated minimum, PostgreSQL [PostgresServerVersion.MIN_VERSION] (15), while the default
 * container image runs a later server: no source line outside a comment names a function or a clause PostgreSQL added
 * after 15 (#9795, #10341).
 */
class PostgresMinimumServerSqlTest {
    @Test
    fun `no source line names SQL newer than PostgreSQL 15`() {
        PostgresServerVersion.MIN_VERSION.assert().isEqualTo("15")
        val sources = File("src/main/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        sources.assert().isNotEmpty
        val found = sources.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                val code = line.trimStart()
                if (code.startsWith("*") || code.startsWith("/*") || code.startsWith("//")) return@mapIndexedNotNull null
                val newer = NEWER_THAN_15.firstOrNull { it.containsMatchIn(code) }
                newer?.let { "${file.path}:${index + 1}: ${it.pattern}" }
            }
        }
        found.assert().isEmpty()
    }

    private companion object {
        /**
         * Functions, clauses and settings added in PostgreSQL 16 to 18 that a store or query backend could emit: a
         * fast unit guard complementing on-demand full runs on PostgreSQL 15
         * (`./gradlew :postgres:integrationTest -Dwow-test.postgres.image=postgres:15-alpine`). A SQL word list cannot
         * catch system-catalog column or runtime behavior differences (such as `pg_database.daticulocale` vs
         * `datlocale`), which require the live PostgreSQL 15 integration suite.
         */
        val NEWER_THAN_15 = listOf(
            // 16
            "any_value", "random_normal", "array_sample", "array_shuffle", "pg_input_is_valid", "IS\\s+JSON",
            "json_array", "json_arrayagg", "json_objectagg",
            // 17
            "json_table", "json_exists", "json_query", "json_value", "json_scalar", "json_serialize",
            "transaction_timeout",
            // 18
            "uuidv4", "uuidv7", "uuid_extract_timestamp", "casefold", "array_reverse", "array_sort",
        ).map { Regex("(?i)\\b$it\\b") }
    }
}
