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
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.Build
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.Member
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.UNREADABLE
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.io.File

/**
 * A field a polymorphic type lost keeps its name taken whether the type has one subtype, several or none, before and
 * after (#8960). A removed field is keyed by its path in the body, with a segment naming an alternative by its type id
 * only where the path passes through a union of two or more (a type with one subtype, nullable or not, adds none); it is
 * checked against every live field at the same place in the stored JSON whose key names the same alternative wherever
 * both name one; and in the release a type gains or loses subtypes, its one subtype is read against the union, so a
 * field removed then is keyed in the union's form. Once a one-subtype type has grown, a key it kept at its own path is
 * read as its one subtype's, whose type id every value it guards carries, where no other subtype is the union's
 * `defaultImpl` or the one subtype required its type id (#8980). Each row: `number` (or `x`) a string in the first release, removed in
 * the second, back as an object in the third, which a stored string does not read as; the key the second records, and
 * what the gate answers the third. The types are in `OneSubtypeTypes.kt` and `OneSubtypeTombstoneTypes.kt`.
 */
class OneSubtypeTombstonesTest {
    /**
     * A row of three releases ([holders]): the [fields] the second keeps, and the place [at] where the gate refuses
     * the third for those of them it [names], or null where it passes. The second loses what no longer reads when
     * [discard]: its stored values are given up (`-Pwow.manifest.discardHistory`). The type is the body's own when
     * [root], not its `payment`.
     */
    class Row(
        val name: String,
        val holders: List<Class<*>>,
        val fields: List<String>,
        val at: String?,
        val names: List<String> = fields,
        val discard: Boolean = false,
        val root: Boolean = false,
    ) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{1}: {0}")
    @MethodSource("rows")
    fun `a field a polymorphic type lost keeps its name taken whatever its count of subtypes`(
        row: Row,
        member: Member,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(member.manifest(row.holders[0], "10.1.0", row.root))
        build.record()
        build.write(member.manifest(row.holders[1], "11.0.0", row.root))
        build.record(discardHistory = row.discard)
        build.fields(member).assert().containsExactlyInAnyOrderElementsOf(row.fields)
        build.write(member.manifest(row.holders[2], "12.0.0", row.root))
        if (row.at == null) {
            // Recorded: the gate passes it, as a release that changed nothing else would.
            build.record()
            build.recordReport.readText().assert().doesNotContain("UNREADABLE")
            // And the next build, unchanged, passes the gate over what that release recorded.
            build.check()
            return
        }
        val message = assertThrows<IllegalStateException> { build.check() }.message
        message.assert().contains(UNREADABLE, "${member.path}.schema.${row.at}")
        row.names.forEach { message.assert().contains("field '$it' was previously removed") }
        // The refusal takes the place of the comparison's own line for the field.
        build.report.readText().assert().doesNotContain("ADDITIVE ${member.path}.schema.${row.at}:")
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Member::class)
    fun `a key a nullable one-subtype type's field was kept at before #8960 is still checked`(
        member: Member,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(member.manifest(NULLABLE_ONE, "10.1.0"))
        build.record()
        build.write(member.manifest(NULLABLE_LESS, "11.0.0"))
        build.record()
        // Named by its type id, as the baseline kept it before.
        val written = CARD_NUMBER.replace("\"", "\\\"")
        build.baseline.writeText(build.baseline.readText().replace("\"$NUMBER\"", "\"$written\""))
        build.fields(member).assert().containsExactly(CARD_NUMBER)
        build.write(member.manifest(NULLABLE_BACK, "12.0.0"))
        assertThrows<IllegalStateException> { build.check() }.message.assert()
            .contains(UNREADABLE, "${member.path}.schema.$CARD_AT", "field '$CARD_NUMBER' was previously removed")
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Member::class)
    fun `a lone subtype whose class holds one const grows to two with no field kept`(
        member: Member,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(member.manifest(GrowLoneEnumOneHolder::class.java, "10.1.0"))
        build.record()
        build.write(member.manifest(GrowLoneEnumTwoHolder::class.java, "11.0.0"))
        build.record()
        build.fields(member).assert().isEmpty()
        build.check().assert().isZero()
    }

    companion object {
        private const val NUMBER = "payment.number"
        private const val CARD_NUMBER = "payment.anyOf[kind=\"card\"].number"
        private const val INNER_X = "payment.anyOf[kind=\"card\"].inner.x"
        private const val INNERS_X = "payment.anyOf[kind=\"card\"].inners[].x"
        private const val INNER_I_X = "payment.anyOf[kind=\"card\"].inner.anyOf[kind=\"i\"].x"
        private const val INNERS_I_X = "payment.anyOf[kind=\"card\"].inners[].anyOf[kind=\"i\"].x"

        // The generator orders a sealed type's subtypes by name, `bank` before `card`, after a nullable value's `null`.
        private const val BANK_AT = "payment.anyOf[0].number"
        private const val CARD_AT = "payment.anyOf[1].number"
        private const val INNER_AT = "payment.anyOf[1].inner.x"
        private const val INNER_I_AT = "payment.anyOf[1].inner.anyOf[0].x"

        private val ONE = GrowFieldOneHolder::class.java
        private val ONE_LESS = GrowFieldLessHolder::class.java
        private val ONE_BACK = GrowFieldBackHolder::class.java
        private val CARD_BACK = GrowFieldTwoHolder::class.java
        private val BANK_BACK = GrowFieldBankTwoHolder::class.java
        private val PAIR = GrowPairOneHolder::class.java
        private val PAIR_LESS = GrowPairLessHolder::class.java
        private val PLAIN = GrowPlainFieldHolder::class.java
        private val PLAIN_LESS = GrowPlainHolderOfHolder::class.java
        private val PLAIN_BACK = GrowPlainBackHolder::class.java
        private val ENUM_ONE = GrowSchemeOneHolder::class.java
        private val ENUM_LESS = GrowSchemeLessHolder::class.java
        private val NULLABLE_ONE = GrowNullableFieldOneHolder::class.java
        private val NULLABLE_LESS = GrowNullableFieldLessHolder::class.java
        private val NULLABLE_BACK = GrowNullableFieldBackHolder::class.java
        private val OUTER_ONE = GrowOuterOneHolder::class.java
        private val OUTER_LESS = GrowOuterLessHolder::class.java
        private val OUTER_PAIR = GrowOuterPairOneHolder::class.java
        private val OUTER_PAIR_LESS = GrowOuterPairLessHolder::class.java
        private val OUTER_I_BACK = GrowOuterPairBackHolder::class.java
        private val OUTER_PLAIN = GrowOuterPlainHolder::class.java

        private val INNER_KEYS = listOf(INNER_X, INNERS_X)
        private val INNER_I_KEYS = listOf(INNER_I_X, INNERS_I_X)

        private fun row(name: String, holders: List<Class<*>>, field: String, at: String?) =
            Row(name, holders, listOf(field), at)

        /** Section 3 of the design on #8960, row by row. */
        private val ONE_LEVEL = listOf(
            row("1 one, one less, one back", listOf(ONE, ONE_LESS, ONE_BACK), NUMBER, NUMBER),
            row("2 one, one less, two with card back", listOf(ONE, ONE_LESS, CARD_BACK), NUMBER, CARD_AT),
            // No stored bank held `number`: the key the one subtype kept is read as `card`'s (#8980).
            row("3 one, one less, two with bank back", listOf(ONE, ONE_LESS, BANK_BACK), NUMBER, null),
            row("4 two, card less, card back", listOf(PAIR, PAIR_LESS, CARD_BACK), CARD_NUMBER, CARD_AT),
            row("5 two, card less, bank back", listOf(PAIR, PAIR_LESS, BANK_BACK), CARD_NUMBER, null),
            row("6 two, card less, one back", listOf(PAIR, PAIR_LESS, ONE_BACK), CARD_NUMBER, NUMBER),
            row("7 one, one less, plain back", listOf(ONE, ONE_LESS, PLAIN_BACK), NUMBER, NUMBER),
            row("8 two, card less, plain back", listOf(PAIR, PAIR_LESS, PLAIN_BACK), CARD_NUMBER, NUMBER),
            row(
                "9 plain, plain less, one back",
                listOf(PLAIN, PLAIN_LESS, GrowFieldDefaultBackHolder::class.java),
                NUMBER,
                NUMBER,
            ),
            row("10 plain, plain less, two with card back", listOf(PLAIN, PLAIN_LESS, CARD_BACK), NUMBER, CARD_AT),
            row("11 one, two with card less, card back", listOf(ONE, PAIR_LESS, CARD_BACK), CARD_NUMBER, CARD_AT),
            Row(
                "12 two, one less, one back",
                listOf(PAIR, ONE_LESS, ONE_BACK),
                listOf(CARD_NUMBER, "payment.anyOf[kind=\"bank\"].iban"),
                NUMBER,
                names = listOf(CARD_NUMBER),
                discard = true,
            ),
        )

        /**
         * Rows 2 and 3 where the one subtype holds a one-value enum beside its type id, a `const` too; and row 2 grown
         * into a union whose type id cannot be told, each subtype holding such an enum under the same name.
         */
        private val ENUM = listOf(
            // Fails open, worse than `main`, which refused the growth: the walk does not enter a union whose type id it
            // cannot tell. Reading the type id from the part the generator writes for it closes it (#8981).
            row(
                "2 enum, the type id not told",
                listOf(ENUM_ONE, ENUM_LESS, GrowSchemeBothTwoHolder::class.java),
                NUMBER,
                null
            ),
            row("2 enum", listOf(ENUM_ONE, ENUM_LESS, GrowSchemeTwoHolder::class.java), NUMBER, CARD_AT),
            row("3 enum", listOf(ENUM_ONE, ENUM_LESS, GrowSchemeBankTwoHolder::class.java), NUMBER, null),
        )

        /** Rows 1, 2, 3 and 7 with the one-subtype type nullable, and a type made nullable as the field comes back. */
        private val NULLABLE = listOf(
            row("1 nullable", listOf(NULLABLE_ONE, NULLABLE_LESS, NULLABLE_BACK), NUMBER, CARD_AT),
            row(
                "2 nullable",
                listOf(NULLABLE_ONE, NULLABLE_LESS, GrowNullableFieldTwoHolder::class.java),
                NUMBER,
                "payment.anyOf[2].number",
            ),
            // As `main` before #8960 answered, which keyed the field by `card`'s type id (#8980).
            row(
                "3 nullable",
                listOf(NULLABLE_ONE, NULLABLE_LESS, GrowNullableFieldBankTwoHolder::class.java),
                NUMBER,
                null
            ),
            row(
                "7 nullable",
                listOf(NULLABLE_ONE, NULLABLE_LESS, GrowNullablePlainBackHolder::class.java),
                NUMBER,
                NUMBER
            ),
            row("one, one less, nullable one back", listOf(ONE, ONE_LESS, NULLABLE_BACK), NUMBER, CARD_AT),
            row(
                "one, one less, nullable one back, enum",
                listOf(ENUM_ONE, ENUM_LESS, GrowNullableSchemeBackHolder::class.java),
                NUMBER,
                CARD_AT,
            ),
        )

        /**
         * Row 3 where a value with no type id is read as a subtype (`defaultImpl`): a key the one subtype kept is read as
         * its own unless such a value can be read as another subtype now (#8980).
         */
        private val DEFAULT_IMPL = listOf(
            // The one subtype was its type's `defaultImpl`, and `bank` is the union's: a value with no type id is a `bank`.
            row(
                "3, the one subtype the default, bank the union's",
                listOf(
                    GrowLoneDefaultOneHolder::class.java,
                    GrowLoneDefaultLessHolder::class.java,
                    GrowBankDefaultBackHolder::class.java,
                ),
                NUMBER,
                BANK_AT,
            ),
            row(
                "3, the one subtype the default, and the union's",
                listOf(
                    GrowLoneDefaultOneHolder::class.java,
                    GrowLoneDefaultLessHolder::class.java,
                    GrowCardDefaultBackHolder::class.java,
                ),
                NUMBER,
                null,
            ),
            // The one subtype required its type id: no value it read lacks one.
            row(
                "3, bank the union's default",
                listOf(ONE, ONE_LESS, GrowBankDefaultBackHolder::class.java),
                NUMBER,
                null,
            ),
        )

        /** Rows 1, 2, 3, 4, 5, 7 and 8 of a type in an alternative of `payment` (`inner`) and in a list there (`inners`). */
        private val NESTED = listOf(
            Row("1 nested", listOf(OUTER_ONE, OUTER_LESS, GrowOuterBackHolder::class.java), INNER_KEYS, INNER_AT),
            Row("2 nested", listOf(OUTER_ONE, OUTER_LESS, OUTER_I_BACK), INNER_KEYS, INNER_I_AT),
            // `j` never held `x`: the keys `i` kept are read as its, inside `card` (#8980).
            Row(
                "3 nested",
                listOf(OUTER_ONE, OUTER_LESS, GrowOuterPairJBackHolder::class.java),
                INNER_KEYS,
                null
            ),
            Row("4 nested", listOf(OUTER_PAIR, OUTER_PAIR_LESS, OUTER_I_BACK), INNER_I_KEYS, INNER_I_AT),
            Row(
                "5 nested",
                listOf(OUTER_PAIR, OUTER_PAIR_LESS, GrowOuterPairJBackHolder::class.java),
                INNER_I_KEYS,
                null
            ),
            Row("7 nested", listOf(OUTER_ONE, OUTER_LESS, OUTER_PLAIN), INNER_KEYS, INNER_AT),
            Row("8 nested", listOf(OUTER_PAIR, OUTER_PAIR_LESS, OUTER_PLAIN), INNER_I_KEYS, INNER_AT),
        )

        private const val ARRAY_KEY = "payment.anyOf[[0]=\"card\"][1].number"
        private const val OBJECT_KEY = "payment.anyOf[\"card\"].card.number"
        private const val MAP_KEY = "payment{}.anyOf[kind=\"card\"].number"

        /** Rows 1 (wrapper array), 2, 4 and 11 in the wrapper forms of type id, and 2 and 11 in a map's values and at the body's root. */
        private val FORMS = listOf(
            row(
                "1 wrapper array",
                listOf(
                    GrowArrayFieldOneHolder::class.java,
                    GrowArrayFieldLessHolder::class.java,
                    GrowArrayFieldBackHolder::class.java
                ),
                "payment[1].number",
                "payment[1].number",
            ),
            row(
                "2 wrapper array",
                listOf(
                    GrowArrayFieldOneHolder::class.java,
                    GrowArrayFieldLessHolder::class.java,
                    GrowArrayFieldTwoHolder::class.java
                ),
                "payment[1].number",
                "payment.anyOf[1][1].number",
            ),
            // At the position `card`'s value has in a wrapper array, which `bank`'s has too (#8980).
            row(
                "3 wrapper array",
                listOf(
                    GrowArrayFieldOneHolder::class.java,
                    GrowArrayFieldLessHolder::class.java,
                    GrowArrayFieldBankTwoHolder::class.java
                ),
                "payment[1].number",
                null,
            ),
            row(
                "4 wrapper array",
                listOf(
                    GrowArrayFieldPairOneHolder::class.java,
                    GrowArrayFieldPairLessHolder::class.java,
                    GrowArrayFieldTwoHolder::class.java
                ),
                ARRAY_KEY,
                "payment.anyOf[1][1].number",
            ),
            row(
                "11 wrapper array",
                listOf(
                    GrowArrayFieldOneHolder::class.java,
                    GrowArrayFieldPairLessHolder::class.java,
                    GrowArrayFieldTwoHolder::class.java
                ),
                ARRAY_KEY,
                "payment.anyOf[1][1].number",
            ),
            row(
                "2 wrapper object",
                listOf(
                    GrowObjectFieldOneHolder::class.java,
                    GrowObjectFieldLessHolder::class.java,
                    GrowObjectFieldTwoHolder::class.java
                ),
                "payment.card.number",
                "payment.anyOf[1].card.number",
            ),
            row(
                "4 wrapper object",
                listOf(
                    GrowObjectFieldPairOneHolder::class.java,
                    GrowObjectFieldPairLessHolder::class.java,
                    GrowObjectFieldTwoHolder::class.java
                ),
                OBJECT_KEY,
                "payment.anyOf[1].card.number",
            ),
            row(
                "11 wrapper object",
                listOf(
                    GrowObjectFieldOneHolder::class.java,
                    GrowObjectFieldPairLessHolder::class.java,
                    GrowObjectFieldTwoHolder::class.java
                ),
                OBJECT_KEY,
                "payment.anyOf[1].card.number",
            ),
            row(
                "2 map values",
                listOf(GrowMapOneHolder::class.java, GrowMapLessHolder::class.java, GrowMapTwoHolder::class.java),
                "payment{}.number",
                "payment{}.anyOf[1].number",
            ),
            row(
                "11 map values",
                listOf(GrowMapOneHolder::class.java, GrowMapPairLessHolder::class.java, GrowMapTwoHolder::class.java),
                MAP_KEY,
                "payment{}.anyOf[1].number",
            ),
            Row("2 root", listOf(ONE, ONE_LESS, CARD_BACK), listOf("number"), "anyOf[1].number", root = true),
            Row(
                "11 root",
                listOf(ONE, PAIR_LESS, CARD_BACK),
                listOf("anyOf[kind=\"card\"].number"),
                "anyOf[1].number",
                root = true
            ),
            // A nullable value that is no polymorphic type is read as its value with `null` among its types, as on `main`.
            Row(
                "nullable plain object",
                listOf(
                    GrowNullableAddressOneHolder::class.java,
                    GrowNullableAddressLessHolder::class.java,
                    GrowNullableAddressBackHolder::class.java,
                ),
                listOf("payment.zip"),
                "payment.zip",
            ),
            Row(
                "nullable list of plain objects",
                listOf(
                    GrowNullableAddressesOneHolder::class.java,
                    GrowNullableAddressesLessHolder::class.java,
                    GrowNullableAddressesBackHolder::class.java,
                ),
                listOf("payment[].zip"),
                "payment[].zip",
            ),
            Row(
                "nullable enum, unchanged",
                List(3) { GrowNullableSchemeHolder::class.java },
                emptyList(),
                null,
            ),
            // A nullable one-subtype type made plain as it loses `number`, kept at the type's own key; and its type id.
            Row(
                "nullable one made plain, plain back",
                listOf(NULLABLE_ONE, GrowNullablePlainLessHolder::class.java, GrowNullablePlainBackHolder::class.java),
                listOf(NUMBER, "payment.kind"),
                NUMBER,
                names = listOf(NUMBER),
                discard = true,
            ),
        )

        @JvmStatic
        fun rows(): List<Arguments> = (ONE_LEVEL + ENUM + NULLABLE + DEFAULT_IMPL + NESTED + FORMS).flatMap { row ->
            Member.entries.map { Arguments.of(row, it) }
        }
    }
}
