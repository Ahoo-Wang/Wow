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

package me.ahoo.wow.clickhouse.query

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File

/**
 * A dataset's statements run under the listed resource settings only: what a query may use, whose excess fails it and
 * never answers part of a result as if it were all of it (#6295, #9827). Every other server setting is refused,
 * whatever its value.
 */
class ClickHouseDatasetSettingsTest {
    private fun refusal(name: String, value: String): String? =
        assertThrows<IllegalArgumentException> { ClickHouseDatasetOptions(settings = mapOf(name to value)) }.message

    /** The refusal names the setting and what is accepted, never its value: a dataset setting is free text (#7640). */
    @Test
    fun `a setting that is no listed resource setting is refused whatever its value`() {
        mapOf(
            // What a statement reads and answers.
            "limit" to "1000",
            "offset" to "10",
            "final" to "0",
            "skip_unavailable_shards" to "1",
            "additional_table_filters" to "{'sales': 'region = 1'}",
            "additional_result_filter" to "x != 2",
            "distributed_group_by_no_merge" to "1",
            "distributed_product_mode" to "local",
            "transform_null_in" to "true",
            "join_use_nulls" to "1",
            "max_parallel_replicas" to "3",
            "use_query_cache" to "1",
            "optimize_move_to_prewhere_if_final" to "1",
            "use_skip_indexes_if_final" to "1",
            "use_skip_indexes_if_final_exact_mode" to "0",
            "do_not_merge_across_partitions_select_final" to "1",
            // Names the HTTP interface reads as its own, and a set of settings the server holds.
            "profile" to "dashboards",
            "role" to "analyst",
            "default_format" to "CSV",
            "param_tenant" to "t2",
            "database" to "other",
            // How rows are written, which Wow reads.
            "output_format_json_quote_decimals" to "1",
            "date_time_output_format" to "simple",
            "http_write_exception_in_output_format" to "1",
            "enable_extended_results_for_datetime_functions" to "false",
            // A setting is its exact name.
            "MAX_THREADS" to "2",
            "max_threads " to "2",
            "custom" to "s3cret",
        ).forEach { (name, value) ->
            refusal(name, value).assert().describedAs(name)
                .startsWith("ClickHouse setting [$name] is not a resource limit")
                .contains("leave it out").contains("max_memory_usage, ").doesNotContain("=$value")
        }
        refusal("custom", "s3cret").assert().doesNotContain("s3cret")
    }

    @Test
    fun `the execution time is refused by the setting's name`() {
        listOf("max_execution_time" to "5", "timeout_overflow_mode" to "throw").forEach { (name, value) ->
            refusal(name, value).assert().contains("[$name]").contains("each query's budget")
        }
    }

    /** The default of a setting that is not listed is refused as any value of it is: leaving it out says the same. */
    @Test
    fun `a setting that is not listed is refused at its default`() {
        refusal("limit", "0").assert().contains("[limit]").contains("leave it out")
        refusal("transform_null_in", "0").assert().contains("[transform_null_in]").contains("leave it out")
    }

    @Test
    fun `an overflow mode that answers part of a result is refused`() {
        ClickHouseDatasetOptions.OVERFLOW_MODES.onEach { name ->
            refusal(name, "break").assert().describedAs(name)
                .contains("[$name]").contains("set it to [throw] or leave it out").doesNotContain("break")
        }.assert().hasSize(9)
        refusal("read_overflow_mode_leaf", "s3cret").assert().contains("[read_overflow_mode_leaf]")
            .doesNotContain("s3cret")
        refusal("group_by_overflow_mode", "any").assert().contains("[group_by_overflow_mode]").doesNotContain("=any")
    }

    @Test
    fun `the listed resource settings, and the overflow modes that fail a query, stay the host's`() {
        val settings = ClickHouseDatasetOptions.RESOURCE_SETTINGS
            .associateWith { if ("overflow_mode" in it) "throw" else "1" }
        ClickHouseDatasetOptions(settings = settings).settings.assert().isEqualTo(settings)
        val upper = mapOf("read_overflow_mode" to "THROW")
        ClickHouseDatasetOptions(settings = upper).settings.assert().isEqualTo(upper)
    }

    /** A dataset setting is free text (#7640), so what prints the options names it without its value (#10094). */
    @Test
    fun `the options print the names of the settings and not their values`() {
        ClickHouseDatasetOptions(settings = mapOf("workload" to "s3cret")).toString().assert()
            .contains("settings=[workload]").doesNotContain("s3cret")
    }

    /** The operations page of each language lists the settings accepted, all of them and no other. */
    @Test
    fun `the operations pages list the settings accepted`() {
        val docs = File(requireNotNull(System.getProperty(DOCS)) { "System property $DOCS is not set." })
        mapOf("en" to "The settings a dataset query may run under:", "zh" to "数据集查询可以使用的设置：")
            .forEach { (language, heading) ->
                File(docs, "$language/operate/clickhouse.md").readLines().dropWhile { it != heading }.drop(2)
                    .takeWhile { it.startsWith("- ") }
                    .flatMap { line -> NAME.findAll(line).map { it.groupValues[1] } }.filter { it != "throw" }
                    .assert().describedAs(language)
                    .containsExactlyInAnyOrderElementsOf(ClickHouseDatasetOptions.RESOURCE_SETTINGS)
            }
    }

    private companion object {
        const val DOCS = "wow-test.clickhouse.docs"
        val NAME = Regex("`([^`]+)`")
    }
}
