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

package me.ahoo.wow.query.tck

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.query.schema.NumericArithmetic
import java.io.File

/** Column/field kinds distinguished in the `analysis.rounding` reference table (#10333). */
internal enum class RoundingFieldKind {
    DECIMAL,
    WIDE_INTEGER,
    UNBOUNDED_INTEGER,
    INT32,
    FLOAT,
}

/**
 * Parses the `analysis.rounding` declarations table from `documentation/docs/{en,zh}/reference/query-language.md` and
 * holds live compiled backend schemas to the exact `(backend, field kind) -> Map<AggregationFunction, NumericArithmetic>`
 * declared on both pages (#10333).
 */
internal object ReferenceRoundingTable {
    const val EN_PAGE = "documentation/docs/en/reference/query-language.md"
    const val ZH_PAGE = "documentation/docs/zh/reference/query-language.md"

    val WOW_BACKENDS: Set<String> = setOf("memory", "postgres", "mongo", "elasticsearch", "clickhouse")

    private val HEADERS = setOf(
        "| Backend | Arithmetic | Functions | Fields |",
        "| 后端 | 精度 | 函数 | 字段 |",
    )

    private val BACKEND_ALIASES = mapOf(
        "memory" to "memory",
        "内存" to "memory",
        "PostgreSQL" to "postgres",
        "MongoDB" to "mongo",
        "Elasticsearch" to "elasticsearch",
        "ClickHouse" to "clickhouse",
    )

    private val ARITHMETICS = mapOf(
        "`double`" to NumericArithmetic.DOUBLE,
        "`decimal128`" to NumericArithmetic.DECIMAL128,
    )

    private val FUNCTIONS = mapOf(
        "`sum`" to AggregationFunction.SUM,
        "`avg`" to AggregationFunction.AVG,
        "`min`" to AggregationFunction.MIN,
        "`max`" to AggregationFunction.MAX,
    )

    private val FIELD_KINDS = mapOf(
        "None" to emptySet(),
        "无" to emptySet(),
        "Float dataset columns" to setOf(RoundingFieldKind.FLOAT),
        "浮点数据集列" to setOf(RoundingFieldKind.FLOAT),
        "Decimals and unbounded integers" to setOf(RoundingFieldKind.DECIMAL, RoundingFieldKind.UNBOUNDED_INTEGER),
        "十进制数与无界整数" to setOf(RoundingFieldKind.DECIMAL, RoundingFieldKind.UNBOUNDED_INTEGER),
        "Decimals and non-32-bit integers" to setOf(
            RoundingFieldKind.DECIMAL,
            RoundingFieldKind.WIDE_INTEGER,
            RoundingFieldKind.UNBOUNDED_INTEGER,
        ),
        "十进制数与非 32 位整数" to setOf(
            RoundingFieldKind.DECIMAL,
            RoundingFieldKind.WIDE_INTEGER,
            RoundingFieldKind.UNBOUNDED_INTEGER,
        ),
        "32-bit integers" to setOf(RoundingFieldKind.INT32),
        "32 位整数" to setOf(RoundingFieldKind.INT32),
        "`Decimal` and integers" to setOf(
            RoundingFieldKind.DECIMAL,
            RoundingFieldKind.WIDE_INTEGER,
            RoundingFieldKind.UNBOUNDED_INTEGER,
            RoundingFieldKind.INT32,
        ),
        "`Decimal` 列与整数" to setOf(
            RoundingFieldKind.DECIMAL,
            RoundingFieldKind.WIDE_INTEGER,
            RoundingFieldKind.UNBOUNDED_INTEGER,
            RoundingFieldKind.INT32,
        ),
        "`Decimal` and integers wider than 32 bits" to setOf(
            RoundingFieldKind.DECIMAL,
            RoundingFieldKind.WIDE_INTEGER,
            RoundingFieldKind.UNBOUNDED_INTEGER,
        ),
        "`Decimal` 列与超过 32 位的整数" to setOf(
            RoundingFieldKind.DECIMAL,
            RoundingFieldKind.WIDE_INTEGER,
            RoundingFieldKind.UNBOUNDED_INTEGER,
        ),
    )

    fun parse(page: File): Map<String, Map<RoundingFieldKind, Map<AggregationFunction, NumericArithmetic>>> {
        val lines = page.readLines()
        val headerIndex = lines.indexOfFirst { it.trim() in HEADERS }
        require(headerIndex >= 0) { "Missing analysis.rounding table in $page" }
        val dataLines = lines.drop(headerIndex + 2).takeWhile { it.trim().startsWith("|") }
        require(dataLines.isNotEmpty()) { "Empty analysis.rounding table in $page" }
        val result = linkedMapOf<
            String,
            MutableMap<RoundingFieldKind, MutableMap<AggregationFunction, NumericArithmetic>>,
            >()
        dataLines.forEach { line ->
            val cells = line.trim().trim('|').split('|').map(String::trim)
            require(cells.size == 4) { "Expected 4 columns in analysis.rounding row [$line] in $page" }
            val backend = BACKEND_ALIASES[cells[0]]
                ?: error("Unknown backend [${cells[0]}] in analysis.rounding table of $page")
            val byKind = result.getOrPut(backend, ::linkedMapOf)
            val kinds = FIELD_KINDS[cells[3]]
                ?: error("Unknown fields description [${cells[3]}] in analysis.rounding table of $page")
            if (cells[1] == "—") {
                require(cells[2] == "—" && kinds.isEmpty()) {
                    "Expected — / None for empty rounding row [$line] in $page"
                }
                return@forEach
            }
            val arithmetic = ARITHMETICS[cells[1]]
                ?: error("Unknown arithmetic [${cells[1]}] in analysis.rounding table of $page")
            val functions = cells[2].split(",", "、").map(String::trim).filter(String::isNotEmpty).map { token ->
                FUNCTIONS[token] ?: error("Unknown function [$token] in analysis.rounding table of $page")
            }
            require(functions.isNotEmpty() && kinds.isNotEmpty()) {
                "Row [$line] in $page must declare functions and fields"
            }
            kinds.forEach { kind ->
                val map = byKind.getOrPut(kind, ::linkedMapOf)
                functions.forEach { fn -> map[fn] = arithmetic }
            }
        }
        return result.mapValues { (_, byKind) -> byKind.mapValues { (_, fns) -> fns.toMap() } }
    }

    /**
     * When running one of Wow's own backends inside the repository, asserts that [declared] matches the parsed
     * `analysis.rounding` table on both the English and Chinese query-language reference pages.
     */
    fun assertMatchesReference(
        matrixColumn: String,
        kind: RoundingFieldKind,
        declared: Map<AggregationFunction, NumericArithmetic>,
    ) {
        if (matrixColumn !in WOW_BACKENDS) return
        val root = repositoryRoot() ?: return
        listOf(EN_PAGE, ZH_PAGE).forEach { relative ->
            val table = parse(File(root, relative))
            val expected = table[matrixColumn]?.get(kind).orEmpty()
            declared.assert()
                .describedAs("$relative: $matrixColumn $kind rounding must match compiled schema")
                .isEqualTo(expected)
        }
    }

    private fun repositoryRoot(): File? {
        System.getProperty("wow-test.repository.root")?.let { return File(it) }
        var current: File? = File(System.getProperty("user.dir")).absoluteFile
        while (current != null) {
            if (File(current, EN_PAGE).isFile && File(current, ZH_PAGE).isFile) return current
            current = current.parentFile
        }
        return null
    }
}
