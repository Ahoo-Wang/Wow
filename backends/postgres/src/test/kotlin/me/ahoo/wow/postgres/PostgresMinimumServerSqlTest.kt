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
 * The module's SQL runs on its stated minimum, PostgreSQL [PostgresServerVersion.MIN_MAJOR] (12), while every container
 * test runs a later server: no source line outside a comment names a function or a clause PostgreSQL added after 12
 * (#9795: `trim_scale`, from 13, failed every exact `AVG` on 12).
 */
class PostgresMinimumServerSqlTest {
    @Test
    fun `no source line names SQL newer than PostgreSQL 12`() {
        PostgresServerVersion.MIN_MAJOR.assert().isEqualTo(12)
        val sources = File("src/main/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        sources.assert().isNotEmpty
        val found = sources.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                val code = line.trimStart()
                if (code.startsWith("*") || code.startsWith("/*") || code.startsWith("//")) return@mapIndexedNotNull null
                val newer = NEWER_THAN_12.firstOrNull { it.containsMatchIn(code) }
                newer?.let { "${file.path}:${index + 1}: ${it.pattern}" }
            }
        }
        found.assert().isEmpty()
    }

    private companion object {
        /**
         * Functions, clauses and settings added in PostgreSQL 13 to 18 that a store or query backend could emit: a list,
         * so a newer catalog column or `jsonb` subscripting is the reviewer's to catch.
         */
        val NEWER_THAN_12 = listOf(
            // 13
            "trim_scale", "min_scale", "gcd", "lcm", "WITH\\s+TIES", "gen_random_uuid", "jsonb_set_lax",
            "jsonb_path_exists_tz", "jsonb_path_match_tz", "jsonb_path_query_tz", "jsonb_path_query_array_tz",
            "jsonb_path_query_first_tz", "pg_current_xact_id", "pg_xact_status", "pg_current_snapshot",
            // 14
            "trim_array", "date_bin", "string_to_table", "bit_count", "range_agg", "unistr", "idle_session_timeout",
            "Infinity'::numeric",
            // 15
            "regexp_count", "regexp_instr", "regexp_like", "regexp_substr", "MERGE\\s+INTO", "NULLS\\s+NOT\\s+DISTINCT",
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
