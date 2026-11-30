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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * The gate's table of number formats ([SchemaCompatibility], [WireTypes.holds]): each number Wow's JSON writes, as the
 * schema describes it, changed to each other, and what the change is for an input, a stored record and an output.
 */
class NumberFormatCompatibilityTest {
    @ParameterizedTest(name = "{0} to {1}")
    @MethodSource("table")
    fun `a number format changed should break the directions that cannot read it`(
        old: String,
        new: String,
        expected: List<String>,
    ) {
        kinds(SCHEMAS.getValue(old), SCHEMAS.getValue(new)).assert().isEqualTo(expected)
    }

    @Test
    fun `a nullable number of no format should be a Double, and a value of no type any value`() {
        val nullable = listOf("number", "null")
        kinds(mapOf("type" to nullable), mapOf("type" to nullable, "format" to "decimal")).assert()
            .containsExactly("BREAKING", "BREAKING", "BREAKING")
        // A format imposed on a value of no type narrows it, as a type imposed does.
        kinds(emptyMap<String, Any?>(), SCHEMAS.getValue("Long")).assert()
            .containsExactly("BREAKING", "BREAKING", "ADDITIVE")
    }

    /** The kind of the format's change from [old] to [new] in each of [COLUMNS]. */
    private fun kinds(old: Map<String, Any?>, new: Map<String, Any?>): List<String> = COLUMNS.map { direction ->
        SchemaCompatibility(mapOf("t" to old), mapOf("t" to new))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = direction)
            .filter { it.description.startsWith("format changed") }
            .single().kind.name
    }

    companion object {
        private val COLUMNS = listOf(SchemaDirection.INPUT, SchemaDirection.STORED, SchemaDirection.OUTPUT)

        /** The schema of each number Wow's JSON writes ([WireTypes.SCALARS]): a `Double` is a number of no format. */
        private val SCHEMAS = mapOf(
            "Int" to mapOf("type" to "integer", "format" to "int32"),
            "Long" to mapOf("type" to "integer", "format" to "int64"),
            "BigInteger" to mapOf("type" to "integer", "format" to "bigint"),
            "Float" to mapOf("type" to "number", "format" to "float"),
            "Double" to mapOf("type" to "number"),
            "BigDecimal" to mapOf("type" to "number", "format" to "decimal"),
        )

        /**
         * Old, new, then the change as an input, a stored record and an output ([COLUMNS]). A change
         * is additive where the reader takes every value of the writer as it is (an `Int` in a `Double`), and breaking
         * where one is refused or read as another value: a `Long` past 2^53 rounded in a `Double`, a decimal's digits
         * rounded in a `Float` or a `Double`, and the `NaN` and infinities of a `Float` or a `Double`, which Wow's JSON
         * writes as strings, that no `BigDecimal` reads.
         */
        private val TABLE = """
            Int        Long        ADDITIVE ADDITIVE BREAKING
            Int        BigInteger  ADDITIVE ADDITIVE BREAKING
            Int        Float       BREAKING BREAKING BREAKING
            Int        Double      ADDITIVE ADDITIVE BREAKING
            Int        BigDecimal  ADDITIVE ADDITIVE BREAKING
            Long       Int         BREAKING BREAKING ADDITIVE
            Long       BigInteger  ADDITIVE ADDITIVE BREAKING
            Long       Float       BREAKING BREAKING BREAKING
            Long       Double      BREAKING BREAKING BREAKING
            Long       BigDecimal  ADDITIVE ADDITIVE BREAKING
            BigInteger Int         BREAKING BREAKING ADDITIVE
            BigInteger Long        BREAKING BREAKING ADDITIVE
            BigInteger Float       BREAKING BREAKING BREAKING
            BigInteger Double      BREAKING BREAKING BREAKING
            BigInteger BigDecimal  ADDITIVE ADDITIVE BREAKING
            Float      Int         BREAKING BREAKING BREAKING
            Float      Long        BREAKING BREAKING BREAKING
            Float      BigInteger  BREAKING BREAKING BREAKING
            Float      Double      ADDITIVE ADDITIVE BREAKING
            Float      BigDecimal  BREAKING BREAKING BREAKING
            Double     Int         BREAKING BREAKING ADDITIVE
            Double     Long        BREAKING BREAKING BREAKING
            Double     BigInteger  BREAKING BREAKING BREAKING
            Double     Float       BREAKING BREAKING ADDITIVE
            Double     BigDecimal  BREAKING BREAKING BREAKING
            BigDecimal Int         BREAKING BREAKING ADDITIVE
            BigDecimal Long        BREAKING BREAKING ADDITIVE
            BigDecimal BigInteger  BREAKING BREAKING ADDITIVE
            BigDecimal Float       BREAKING BREAKING BREAKING
            BigDecimal Double      BREAKING BREAKING BREAKING
        """.trimIndent()

        @JvmStatic
        fun table(): List<Arguments> = TABLE.lines().map { line ->
            val cells = line.split(Regex("\\s+"))
            Arguments.of(cells[0], cells[1], cells.drop(2))
        }.also { rows ->
            // Every ordered pair of two numbers, once.
            rows.map { it.get()[0] to it.get()[1] }.toSet().assert()
                .isEqualTo(SCHEMAS.keys.flatMap { old -> SCHEMAS.keys.filter { it != old }.map { old to it } }.toSet())
        }
    }
}
