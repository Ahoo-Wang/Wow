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
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.io.File

/**
 * A field a polymorphic type lost keeps its name taken whether the type has one subtype, several or none, before and
 * after (#8960, #10491). Given-up names live in `$defs` (`x-wow-given-up`); removed type ids and fields of subtypes
 * removed whole live in `lostNames`. Each row: `number` (or `x`) a string in the first release, given up in the
 * second, back as an object in the third; and what the gate answers the third.
 */
class OneSubtypeTombstonesTest {
    /**
     * A row of three releases ([holders]): the place [at] where the gate refuses the third, or null where it passes.
     * The second loses what no longer reads when [discard]: its stored values are given up
     * (`-Pwow.manifest.discardHistory`). The type is the body's own when [root], not its `payment`. When [additiveAt]
     * is true, `ALTERNATIVE_ADDED` is also expected at [at].
     */
    class Row(
        val name: String,
        val holders: List<Class<*>>,
        val at: String?,
        val discard: Boolean = false,
        val root: Boolean = false,
        val additiveAt: Boolean = false,
        val pinned: Boolean = false,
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
        message.assert().contains("${member.path}.schema.${row.at}")
        if (!row.additiveAt) {
            build.report.readText().assert().doesNotContain("ADDITIVE ${member.path}.schema.${row.at}:")
        }
        if (row.pinned) {
            assertThrows<IllegalStateException> { build.record(discardHistory = true) }.message.assert()
                .contains("${member.path}.schema.${row.at}", "no version and no flag allows")
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Member::class)
    fun `a lone subtype whose class holds one const grows to two with no lost name kept`(
        member: Member,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(member.manifest(GrowLoneEnumOneHolder::class.java, "10.1.0"))
        build.record()
        build.write(member.manifest(GrowLoneEnumTwoHolder::class.java, "11.0.0"))
        build.record()
        build.lostNames().isEmpty().assert().isTrue()
        build.check().assert().isZero()
    }

    companion object {
        private const val NUMBER = "payment.number"

        // A type of one subtype is a union of it (#10484), whose fields are at its one alternative.
        private const val ONE_AT = "payment.anyOf[0].number"

        // The generator orders a sealed type's subtypes by name, `bank` before `card`, after a nullable value's `null`.
        private const val BANK_AT = "payment.anyOf[0]"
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

        private fun row(
            name: String,
            holders: List<Class<*>>,
            at: String?,
            additiveAt: Boolean = false,
            pinned: Boolean = false,
        ) = Row(name, holders, at, additiveAt = additiveAt, pinned = pinned)

        /** Section 3 of the design on #8960, row by row (#10491). */
        private val ONE_LEVEL = listOf(
            row("1 one, one less, one back", listOf(ONE, ONE_LESS, ONE_BACK), ONE_AT, pinned = true),
            row("2 one, one less, two with card back", listOf(ONE, ONE_LESS, CARD_BACK), CARD_AT),
            row("3 one, one less, two with bank back", listOf(ONE, ONE_LESS, BANK_BACK), null),
            row("4 two, card less, card back", listOf(PAIR, PAIR_LESS, CARD_BACK), CARD_AT),
            row("5 two, card less, bank back", listOf(PAIR, PAIR_LESS, BANK_BACK), null),
            row("6 two, card less, one back", listOf(PAIR, PAIR_LESS, ONE_BACK), ONE_AT),
            row("7 one, one less, plain back", listOf(ONE, ONE_LESS, PLAIN_BACK), NUMBER, pinned = true),
            row("8 two, card less, plain back", listOf(PAIR, PAIR_LESS, PLAIN_BACK), NUMBER, pinned = true),
            // The class stands at the one subtype that reads it now, so what it gave up is refused by name, for good.
            row(
                "9 plain, plain less, one back",
                listOf(PLAIN, PLAIN_LESS, GrowFieldDefaultBackHolder::class.java),
                ONE_AT,
                pinned = true,
            ),
            row(
                "10 plain, plain less, two with card back",
                listOf(PLAIN, PLAIN_LESS, CARD_BACK),
                CARD_AT,
                additiveAt = true,
                pinned = true,
            ),
            row("11 one, two with card less, card back", listOf(ONE, PAIR_LESS, CARD_BACK), CARD_AT),
            Row(
                "12 two, one less, one back",
                listOf(PAIR, ONE_LESS, ONE_BACK),
                ONE_AT,
                discard = true,
            ),
        )

        private val ENUM = listOf(
            row(
                "2 enum in each subtype, type id read where the union says (#8981, #10484)",
                listOf(ENUM_ONE, ENUM_LESS, GrowSchemeBothTwoHolder::class.java),
                CARD_AT,
            ),
            row("2 enum", listOf(ENUM_ONE, ENUM_LESS, GrowSchemeTwoHolder::class.java), CARD_AT),
            row("3 enum", listOf(ENUM_ONE, ENUM_LESS, GrowSchemeBankTwoHolder::class.java), null),
        )

        private val NULLABLE = listOf(
            row("1 nullable", listOf(NULLABLE_ONE, NULLABLE_LESS, NULLABLE_BACK), CARD_AT),
            row(
                "2 nullable",
                listOf(NULLABLE_ONE, NULLABLE_LESS, GrowNullableFieldTwoHolder::class.java),
                "payment.anyOf[2].number",
            ),
            row("3 nullable", listOf(NULLABLE_ONE, NULLABLE_LESS, GrowNullableFieldBankTwoHolder::class.java), null),
            row("7 nullable", listOf(NULLABLE_ONE, NULLABLE_LESS, GrowNullablePlainBackHolder::class.java), NUMBER),
            row("one, one less, nullable one back", listOf(ONE, ONE_LESS, NULLABLE_BACK), CARD_AT),
            row(
                "one, one less, nullable one back, enum",
                listOf(ENUM_ONE, ENUM_LESS, GrowNullableSchemeBackHolder::class.java),
                CARD_AT,
            ),
        )

        private val DEFAULT_IMPL = listOf(
            // Card was defaultImpl (kind optional), now kind is required on card -> alternative no longer accepted.
            row(
                "3, the one subtype the default, bank the union's",
                listOf(
                    GrowLoneDefaultOneHolder::class.java,
                    GrowLoneDefaultLessHolder::class.java,
                    GrowBankDefaultBackHolder::class.java,
                ),
                BANK_AT,
                additiveAt = true,
            ),
            row(
                "3, the one subtype the default, and the union's",
                listOf(
                    GrowLoneDefaultOneHolder::class.java,
                    GrowLoneDefaultLessHolder::class.java,
                    GrowCardDefaultBackHolder::class.java,
                ),
                null,
            ),
            row(
                "3, bank the union's default",
                listOf(ONE, ONE_LESS, GrowBankDefaultBackHolder::class.java),
                null,
            ),
        )

        private val NESTED = listOf(
            Row("1 nested", listOf(OUTER_ONE, OUTER_LESS, GrowOuterBackHolder::class.java), INNER_I_AT),
            Row("2 nested", listOf(OUTER_ONE, OUTER_LESS, OUTER_I_BACK), INNER_I_AT),
            Row("3 nested", listOf(OUTER_ONE, OUTER_LESS, GrowOuterPairJBackHolder::class.java), null),
            Row("4 nested", listOf(OUTER_PAIR, OUTER_PAIR_LESS, OUTER_I_BACK), INNER_I_AT),
            Row("5 nested", listOf(OUTER_PAIR, OUTER_PAIR_LESS, GrowOuterPairJBackHolder::class.java), null),
            Row("7 nested", listOf(OUTER_ONE, OUTER_LESS, OUTER_PLAIN), INNER_AT),
            Row("8 nested", listOf(OUTER_PAIR, OUTER_PAIR_LESS, OUTER_PLAIN), INNER_AT, pinned = true),
        )

        private val FORMS = listOf(
            row(
                "1 wrapper array",
                listOf(
                    GrowArrayFieldOneHolder::class.java,
                    GrowArrayFieldLessHolder::class.java,
                    GrowArrayFieldBackHolder::class.java,
                ),
                "payment.anyOf[0][1].number",
            ),
            row(
                "2 wrapper array",
                listOf(
                    GrowArrayFieldOneHolder::class.java,
                    GrowArrayFieldLessHolder::class.java,
                    GrowArrayFieldTwoHolder::class.java,
                ),
                "payment.anyOf[1][1].number",
            ),
            row(
                "3 wrapper array",
                listOf(
                    GrowArrayFieldOneHolder::class.java,
                    GrowArrayFieldLessHolder::class.java,
                    GrowArrayFieldBankTwoHolder::class.java,
                ),
                null,
            ),
            row(
                "4 wrapper array",
                listOf(
                    GrowArrayFieldPairOneHolder::class.java,
                    GrowArrayFieldPairLessHolder::class.java,
                    GrowArrayFieldTwoHolder::class.java,
                ),
                "payment.anyOf[1][1].number",
            ),
            row(
                "11 wrapper array",
                listOf(
                    GrowArrayFieldOneHolder::class.java,
                    GrowArrayFieldPairLessHolder::class.java,
                    GrowArrayFieldTwoHolder::class.java,
                ),
                "payment.anyOf[1][1].number",
            ),
            row(
                "2 wrapper object",
                listOf(
                    GrowObjectFieldOneHolder::class.java,
                    GrowObjectFieldLessHolder::class.java,
                    GrowObjectFieldTwoHolder::class.java,
                ),
                "payment.anyOf[1].card.number",
            ),
            row(
                "4 wrapper object",
                listOf(
                    GrowObjectFieldPairOneHolder::class.java,
                    GrowObjectFieldPairLessHolder::class.java,
                    GrowObjectFieldTwoHolder::class.java,
                ),
                "payment.anyOf[1].card.number",
            ),
            row(
                "11 wrapper object",
                listOf(
                    GrowObjectFieldOneHolder::class.java,
                    GrowObjectFieldPairLessHolder::class.java,
                    GrowObjectFieldTwoHolder::class.java,
                ),
                "payment.anyOf[1].card.number",
            ),
            row(
                "2 map values",
                listOf(GrowMapOneHolder::class.java, GrowMapLessHolder::class.java, GrowMapTwoHolder::class.java),
                "payment{}.anyOf[1].number",
            ),
            row(
                "11 map values",
                listOf(GrowMapOneHolder::class.java, GrowMapPairLessHolder::class.java, GrowMapTwoHolder::class.java),
                "payment{}.anyOf[1].number",
            ),
            Row("2 root", listOf(ONE, ONE_LESS, CARD_BACK), "anyOf[1].number", root = true),
            Row("11 root", listOf(ONE, PAIR_LESS, CARD_BACK), "anyOf[1].number", root = true),
            Row(
                "nullable plain object",
                listOf(
                    GrowNullableAddressOneHolder::class.java,
                    GrowNullableAddressLessHolder::class.java,
                    GrowNullableAddressBackHolder::class.java,
                ),
                "payment.zip",
            ),
            Row(
                "nullable list of plain objects",
                listOf(
                    GrowNullableAddressesOneHolder::class.java,
                    GrowNullableAddressesLessHolder::class.java,
                    GrowNullableAddressesBackHolder::class.java,
                ),
                "payment[].zip",
            ),
            Row("nullable enum, unchanged", List(3) { GrowNullableSchemeHolder::class.java }, null),
            Row(
                "nullable one made plain, plain back",
                listOf(NULLABLE_ONE, GrowNullablePlainLessHolder::class.java, GrowNullablePlainBackHolder::class.java),
                NUMBER,
            ),
        )

        @JvmStatic
        fun rows(): List<Arguments> = (ONE_LEVEL + ENUM + NULLABLE + DEFAULT_IMPL + NESTED + FORMS).flatMap { row ->
            Member.entries.map { Arguments.of(row, it) }
        }
    }
}
