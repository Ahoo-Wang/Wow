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
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.WireTypes
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Year

/**
 * The gate's table of number ranges ([SchemaCompatibility], [WireTypes.holds]): each number Wow's JSON writes, as the
 * generator describes it, changed to each other, and what the change is for an input, a stored record and an output.
 */
class NumberFormatCompatibilityTest {
    @ParameterizedTest(name = "{0} to {1}")
    @MethodSource("table")
    fun `a number changed should break the directions that cannot read it`(
        old: String,
        new: String,
        expected: List<String>,
    ) {
        val changes = changes(SCHEMAS.getValue(old), SCHEMAS.getValue(new))
        changes.map { it.kind.name }.assert().isEqualTo(expected)
        // A break says what its reader loses; a change that keeps its readers says nothing more.
        changes.forEach { change ->
            change.description.contains(": ").assert().describedAs(change.toString())
                .isEqualTo(change.kind != ChangeKind.ADDITIVE)
        }
    }

    @Test
    fun `a broken number should name both ranges, and what its reader refuses or reads as another value`() {
        fun described(old: Map<String, Any?>, new: String, direction: SchemaDirection) =
            changes(old, SCHEMAS.getValue(new))[COLUMNS.indexOf(direction)].description
        fun described(old: String, new: String, direction: SchemaDirection) =
            described(SCHEMAS.getValue(old), new, direction)

        described("Double", "BigDecimal", SchemaDirection.INPUT).assert().isEqualTo(
            "range changed from no format (a Double) to decimal (a BigDecimal): Wow's JSON writes a Double's NaN and " +
                "infinities as strings, which no BigDecimal reads",
        )
        described("Double", "BigDecimal", SchemaDirection.OUTPUT).assert().isEqualTo(
            "range changed from no format (a Double) to decimal (a BigDecimal): a Double rounds a BigDecimal's " +
                "digits, and reads one past its range as an infinity",
        )
        described("Long", "Double", SchemaDirection.STORED).assert()
            .isEqualTo("range changed from int64 (a Long) to no format (a Double): a Double rounds a Long past 2^53")
        described("Int", "Float", SchemaDirection.INPUT).assert()
            .isEqualTo("range changed from int32 (an Int) to float (a Float): a Float rounds an Int past 2^24")
        described("BigDecimal", "Long", SchemaDirection.INPUT).assert().isEqualTo(
            "range changed from decimal (a BigDecimal) to int64 (a Long): a Long reads no BigDecimal written with a " +
                "point or an exponent, 1.0 included",
        )
        described("Long", "Int", SchemaDirection.INPUT).assert()
            .isEqualTo("range changed from int64 (a Long) to int32 (an Int): an Int cannot hold every Long")
        // #7669: a Short, a Byte and a Year are written as int32, and read as narrower ranges.
        described("Int", "Short", SchemaDirection.INPUT).assert()
            .isEqualTo("range changed from int32 (an Int) to int32 (a Short): a Short cannot hold every Int")
        described("Year", "Int", SchemaDirection.OUTPUT).assert()
            .isEqualTo("range changed from int32 (a Year) to int32 (an Int): a Year cannot hold every Int")
        described(emptyMap(), "Long", SchemaDirection.INPUT).assert().isEqualTo(
            "range changed from no type (any value) to int64 (a Long): a Long cannot hold every value of no type",
        )
        described("Int", "Long", SchemaDirection.INPUT).assert()
            .isEqualTo("range changed from int32 (an Int) to int64 (a Long)")
    }

    @Test
    fun `a nullable number of no format should be a Double, and a value of no type any value`() {
        val nullable = listOf("number", "null")
        changes(mapOf("type" to nullable), mapOf("type" to nullable, "format" to "decimal")).map { it.kind.name }
            .assert().containsExactly("BREAKING", "UNREADABLE", "BREAKING")
        // A format imposed on a value of no type narrows it, as a type imposed does.
        changes(emptyMap(), SCHEMAS.getValue("Long")).map { it.kind.name }.assert()
            .containsExactly("BREAKING", "UNREADABLE", "ADDITIVE")
    }

    @Test
    fun `one range under two spellings should be no change`() {
        val pairs = listOf(
            NUMBER to NUMBER + ("format" to "double"),
            INTEGER to INTEGER + ("format" to "bigint"),
        )
        pairs.forEach { (old, new) ->
            COLUMNS.forEach { direction ->
                compare(old, new, direction).assert().describedAs("$old to $new").isEmpty()
                compare(new, old, direction).assert().describedAs("$new to $old").isEmpty()
            }
        }
    }

    @Test
    fun `an integer and a number of no format should be compared by their ranges, not their types alone`() {
        // A Double rounds an integer past 2^53, and an integer reader reads no number written with a point: breaking every way.
        changes(INTEGER, NUMBER).map { it.toString() }.assert().containsExactly(
            "BREAKING s: range changed from no format (a BigInteger) to no format (a Double): a Double rounds a " +
                "BigInteger past 2^53",
            "UNREADABLE s: range changed from no format (a BigInteger) to no format (a Double): a Double rounds a " +
                "BigInteger past 2^53",
            "BREAKING s: range changed from no format (a BigInteger) to no format (a Double): a BigInteger reads no " +
                "Double, which Wow's JSON always writes with a point or an exponent",
        )
        changes(NUMBER, INTEGER).map { it.kind.name }.assert().containsExactly("BREAKING", "UNREADABLE", "BREAKING")
    }

    @Test
    fun `a numeric format should make a number of no type, and another format leave a number its type's range`() {
        // A hand-written schema: a format of no type is a number all the same.
        changes(mapOf("format" to "int64"), mapOf("format" to "int32")).map { it.kind.name }.assert()
            .containsExactly("BREAKING", "UNREADABLE", "ADDITIVE")
        // A format that names no range: the number is its type's, a Double, which the format change is reported beside.
        val percent = NUMBER + ("format" to "percent")
        compare(percent, NUMBER, SchemaDirection.INPUT).map { it.toString() }.assert()
            .containsExactly("ADDITIVE s: format percent lifted")
        changes(percent, SCHEMAS.getValue("BigDecimal")).first().description.assert()
            .startsWith("range changed from no format (a Double) to decimal (a BigDecimal)")
    }

    @Test
    fun `an integer of no format should be any integer, and double a Double's format`() {
        changes(INTEGER, SCHEMAS.getValue("Long")).map { it.kind.name }.assert()
            .containsExactly("BREAKING", "UNREADABLE", "ADDITIVE")
        changes(INTEGER, SCHEMAS.getValue("BigDecimal")).map { it.kind.name }.assert()
            .containsExactly("ADDITIVE", "ADDITIVE", "BREAKING")
        val double = NUMBER + ("format" to "double")
        changes(double, SCHEMAS.getValue("BigDecimal")).map { it.description }.assert().contains(
            "range changed from double (a Double) to decimal (a BigDecimal): Wow's JSON writes a Double's NaN and " +
                "infinities as strings, which no BigDecimal reads",
        )
        changes(double, SCHEMAS.getValue("Float")).map { it.kind.name }.assert()
            .containsExactly("BREAKING", "UNREADABLE", "ADDITIVE")
    }

    @Test
    fun `a numeric format narrowed should break what is read, widened what is written`() {
        val long = mapOf("type" to "integer", "format" to "int64")
        val int = mapOf("type" to "integer", "format" to "int32")
        fun compared(old: Any?, new: Any?, direction: SchemaDirection) =
            SchemaCompatibility(mapOf("t" to old), mapOf("t" to new))
                .compare("s", "#/\$defs/t", "#/\$defs/t", direction = direction)
                .map { it.toString() }
        // A stored 2^31 no longer reads back as an Int; a reader generated as an Int cannot hold a Long.
        compared(long, int, SchemaDirection.STORED).assert().containsExactly(
            "UNREADABLE s: range changed from int64 (a Long) to int32 (an Int): an Int cannot hold every Long",
        )
        compared(long, int, SchemaDirection.OUTPUT).assert()
            .containsExactly("ADDITIVE s: range changed from int64 (a Long) to int32 (an Int)")
        compared(int, long, SchemaDirection.STORED).assert()
            .containsExactly("ADDITIVE s: range changed from int32 (an Int) to int64 (a Long)")
        compared(int, long, SchemaDirection.OUTPUT).assert().containsExactly(
            "BREAKING s: range changed from int32 (an Int) to int64 (a Long): an Int cannot hold every Long",
        )
        // A format of no number keeps the general rule: a format imposed breaks an input.
        compared(STRING, STRING + ("format" to "uuid"), SchemaDirection.INPUT).assert()
            .containsExactly("BREAKING s: format uuid imposed")
    }

    @Test
    fun `a range changed inside an alternative should be told as the alternative, with no range`() {
        // A Double rounds an integer past 2^53: the old alternative is no longer accepted whole, and the change names
        // the alternative, not the two ranges.
        val integer = mapOf("anyOf" to listOf(INTEGER, STRING))
        val number = mapOf("anyOf" to listOf(NUMBER, STRING))
        compare(integer, number, SchemaDirection.INPUT).map { it.toString() }.assert().containsExactlyInAnyOrder(
            "BREAKING s.anyOf[0]: alternative no longer accepted",
            "ADDITIVE s.anyOf[0]: alternative added",
        )
    }

    @Test
    fun `a numeric format on a value no number should be compared as any other format`() {
        // No range is compared for a string, so its format, numeric or not, is a validation keyword as any other.
        compare(STRING + ("format" to "int64"), STRING, SchemaDirection.OUTPUT).map { it.toString() }.assert()
            .containsExactly("BREAKING s: format int64 lifted")
        compare(STRING, STRING + ("format" to "decimal"), SchemaDirection.INPUT).map { it.toString() }.assert()
            .containsExactly("BREAKING s: format decimal imposed")
        compare(STRING + ("format" to "int64"), STRING + ("format" to "int32"), SchemaDirection.STORED)
            .map { it.toString() }.assert().containsExactly("UNREADABLE s: format changed from int64 to int32")
    }

    /** Every change from [old] to [new] in [direction]. */
    private fun compare(old: Map<String, Any?>, new: Map<String, Any?>, direction: SchemaDirection) =
        SchemaCompatibility(mapOf("t" to old), mapOf("t" to new))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = direction)

    /** The range's change from [old] to [new] in each of [COLUMNS]. */
    private fun changes(old: Map<String, Any?>, new: Map<String, Any?>): List<ManifestChange> =
        COLUMNS.map { direction -> compare(old, new, direction).single { it.description.startsWith("range changed") } }

    /** One property of each number Wow's JSON writes. */
    @Suppress("unused")
    class Numbers(
        val byte: Byte,
        val short: Short,
        val year: Year,
        val int: Int,
        val long: Long,
        val bigInteger: BigInteger,
        val float: Float,
        val double: Double,
        val bigDecimal: BigDecimal,
    )

    companion object {
        private val COLUMNS = listOf(SchemaDirection.INPUT, SchemaDirection.STORED, SchemaDirection.OUTPUT)
        private val NUMBER: Map<String, Any?> = mapOf("type" to "number")
        private val INTEGER: Map<String, Any?> = mapOf("type" to "integer")
        private val STRING = mapOf("type" to "string")

        /** The schema of each number as the generator describes it ([SchemaIntrospector]), by its Kotlin class. */
        @Suppress("UNCHECKED_CAST")
        private val SCHEMAS: Map<String, Map<String, Any?>> by lazy {
            val completed = SchemaIntrospector(Numbers::class.java.classLoader)
                .complete(QueryKeywordsTest.fragment(Numbers::class.java))
            val properties = SchemaIntrospectorFixtures.defOf(completed, Numbers::class.java)["properties"] as Map<*, *>
            properties.entries.associate { (name, schema) ->
                (name as String).replaceFirstChar(Char::uppercase) to schema as Map<String, Any?>
            }
        }

        /**
         * Old, new, then the change as an input, a stored record and an output ([COLUMNS]). A change is additive where
         * the reader takes every value of the writer as it is (an `Int` in a `Double`, a `Short` in a `Float`), and
         * breaking where one is refused or read as another value: a `Long` past 2^53 rounded in a `Double`, an `Int`
         * past a `Short`'s range or a `Year`'s, a decimal's digits rounded in a `Float` or a `Double`, and the `NaN`
         * and infinities of a `Float` or a `Double`, which Wow's JSON writes as strings, that no `BigDecimal` reads.
         */
        private val TABLE = """
            Byte       Short       ADDITIVE ADDITIVE BREAKING
            Byte       Year        ADDITIVE ADDITIVE BREAKING
            Byte       Int         ADDITIVE ADDITIVE BREAKING
            Byte       Long        ADDITIVE ADDITIVE BREAKING
            Byte       BigInteger  ADDITIVE ADDITIVE BREAKING
            Byte       Float       ADDITIVE ADDITIVE BREAKING
            Byte       Double      ADDITIVE ADDITIVE BREAKING
            Byte       BigDecimal  ADDITIVE ADDITIVE BREAKING
            Short      Byte        BREAKING UNREADABLE ADDITIVE
            Short      Year        ADDITIVE ADDITIVE BREAKING
            Short      Int         ADDITIVE ADDITIVE BREAKING
            Short      Long        ADDITIVE ADDITIVE BREAKING
            Short      BigInteger  ADDITIVE ADDITIVE BREAKING
            Short      Float       ADDITIVE ADDITIVE BREAKING
            Short      Double      ADDITIVE ADDITIVE BREAKING
            Short      BigDecimal  ADDITIVE ADDITIVE BREAKING
            Year       Byte        BREAKING UNREADABLE ADDITIVE
            Year       Short       BREAKING UNREADABLE ADDITIVE
            Year       Int         ADDITIVE ADDITIVE BREAKING
            Year       Long        ADDITIVE ADDITIVE BREAKING
            Year       BigInteger  ADDITIVE ADDITIVE BREAKING
            Year       Float       BREAKING UNREADABLE BREAKING
            Year       Double      ADDITIVE ADDITIVE BREAKING
            Year       BigDecimal  ADDITIVE ADDITIVE BREAKING
            Int        Byte        BREAKING UNREADABLE ADDITIVE
            Int        Short       BREAKING UNREADABLE ADDITIVE
            Int        Year        BREAKING UNREADABLE ADDITIVE
            Int        Long        ADDITIVE ADDITIVE BREAKING
            Int        BigInteger  ADDITIVE ADDITIVE BREAKING
            Int        Float       BREAKING UNREADABLE BREAKING
            Int        Double      ADDITIVE ADDITIVE BREAKING
            Int        BigDecimal  ADDITIVE ADDITIVE BREAKING
            Long       Byte        BREAKING UNREADABLE ADDITIVE
            Long       Short       BREAKING UNREADABLE ADDITIVE
            Long       Year        BREAKING UNREADABLE ADDITIVE
            Long       Int         BREAKING UNREADABLE ADDITIVE
            Long       BigInteger  ADDITIVE ADDITIVE BREAKING
            Long       Float       BREAKING UNREADABLE BREAKING
            Long       Double      BREAKING UNREADABLE BREAKING
            Long       BigDecimal  ADDITIVE ADDITIVE BREAKING
            BigInteger Byte        BREAKING UNREADABLE ADDITIVE
            BigInteger Short       BREAKING UNREADABLE ADDITIVE
            BigInteger Year        BREAKING UNREADABLE ADDITIVE
            BigInteger Int         BREAKING UNREADABLE ADDITIVE
            BigInteger Long        BREAKING UNREADABLE ADDITIVE
            BigInteger Float       BREAKING UNREADABLE BREAKING
            BigInteger Double      BREAKING UNREADABLE BREAKING
            BigInteger BigDecimal  ADDITIVE ADDITIVE BREAKING
            Float      Byte        BREAKING UNREADABLE ADDITIVE
            Float      Short       BREAKING UNREADABLE ADDITIVE
            Float      Year        BREAKING UNREADABLE BREAKING
            Float      Int         BREAKING UNREADABLE BREAKING
            Float      Long        BREAKING UNREADABLE BREAKING
            Float      BigInteger  BREAKING UNREADABLE BREAKING
            Float      Double      ADDITIVE ADDITIVE BREAKING
            Float      BigDecimal  BREAKING UNREADABLE BREAKING
            Double     Byte        BREAKING UNREADABLE ADDITIVE
            Double     Short       BREAKING UNREADABLE ADDITIVE
            Double     Year        BREAKING UNREADABLE ADDITIVE
            Double     Int         BREAKING UNREADABLE ADDITIVE
            Double     Long        BREAKING UNREADABLE BREAKING
            Double     BigInteger  BREAKING UNREADABLE BREAKING
            Double     Float       BREAKING UNREADABLE ADDITIVE
            Double     BigDecimal  BREAKING UNREADABLE BREAKING
            BigDecimal Byte        BREAKING UNREADABLE ADDITIVE
            BigDecimal Short       BREAKING UNREADABLE ADDITIVE
            BigDecimal Year        BREAKING UNREADABLE ADDITIVE
            BigDecimal Int         BREAKING UNREADABLE ADDITIVE
            BigDecimal Long        BREAKING UNREADABLE ADDITIVE
            BigDecimal BigInteger  BREAKING UNREADABLE ADDITIVE
            BigDecimal Float       BREAKING UNREADABLE BREAKING
            BigDecimal Double      BREAKING UNREADABLE BREAKING
        """.trimIndent()

        @JvmStatic
        fun table(): List<Arguments> = TABLE.lines().map { line ->
            val cells = line.split(Regex("\\s+"))
            Arguments.of(cells[0], cells[1], cells.drop(2))
        }.also { rows ->
            // Every ordered pair of two numbers, once.
            val numbers = listOf("Byte", "Short", "Year", "Int", "Long", "BigInteger", "Float", "Double", "BigDecimal")
            rows.map { it.get()[0] to it.get()[1] }.toSet().assert()
                .isEqualTo(numbers.flatMap { old -> numbers.filter { it != old }.map { old to it } }.toSet())
        }
    }
}
