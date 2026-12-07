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
import me.ahoo.wow.manifest.tools.UnwrittenReads.KeptAtMain
import me.ahoo.wow.manifest.tools.UnwrittenReads.Writer
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Companion.KNOCK
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Row
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * [UnwrittenReads] on the places fixtures (`UnwrittenReadsCorpusPlacesFixtures.kt`) and the root/implementation
 * classes of the corpus's axes (`UnwrittenReadsCorpusAxesFixtures.kt`, `UnwrittenReadsCorpusDeclaredFixtures.kt`,
 * `UnwrittenReadsCorpusBoundFixtures.kt`) where `main`'s answer and the check's differ: label differences (C), walks
 * `main` could not finish that the check now refuses (E+), and walks `main` could not finish that pass here and fail
 * in an earlier build check (E−).
 */
class UnwrittenReadsCorpusPlacesTest {
    companion object {
        private const val PLAIN = "a constructor parameter of UnwrittenReadsTest\$Plain"
        private const val SOE = "THROWS StackOverflowError"
        private const val DATABIND = "THROWS DatabindException"
        private const val IAE = "THROWS IllegalArgumentException"
        private const val INVALID_DEF = "THROWS InvalidDefinitionException"

        private val LABEL_CHANGED: List<Row> = Writer.entries.flatMap {
            listOf(
                // Roots of `UcHoldsIgnoredPin` and `UcHoldsRenamedPin`: named by the override Jackson reads.
                Row(
                    UcIgnoredPin::class.java,
                    it,
                    listOf("pin, a setter of UcIgnoredPin"),
                    listOf("code, a setter of UcIgnoredPinImpl"),
                ),
                Row(
                    UcRenamedPin::class.java,
                    it,
                    listOf("pin, a setter of UcRenamedPin"),
                    listOf("code, a setter of UcRenamedPinImpl"),
                ),
                // Sealed middle (`UrOuter.Mid`) flattened to `<Leaf>`, as `UrOuter` / `UrHoldsOuter`.
                Row(
                    UpBelowSealed::class.java,
                    it,
                    listOf("box<Mid><Leaf>.knock.pin, $KNOCK"),
                    listOf("box<Leaf>.knock.pin, $KNOCK"),
                ),
                Row(
                    UpBelowSealedImpl::class.java,
                    it,
                    listOf("box<Mid><Leaf>.knock.pin, $KNOCK"),
                    listOf("box<Leaf>.knock.pin, $KNOCK"),
                ),
                Row(
                    UpHoldsBelowSealed::class.java,
                    it,
                    listOf("held.box<Mid><Leaf>.knock.pin, $KNOCK"),
                    listOf("held.box<Leaf>.knock.pin, $KNOCK"),
                ),
            )
        }

        private val MAIN_THREW_HEAD_REFUSED: List<Row> = Writer.entries.flatMap {
            listOf(
                // Roots/impls of `UcHoldsGrowPair` and `UcHoldsStrayListed`.
                Row(
                    UcGrowPair::class.java,
                    it,
                    listOf(SOE),
                    listOf("first.next.value[].pin, $KNOCK", "second.next.value[].pin, $PLAIN"),
                ),
                Row(
                    UcGrowPairImpl::class.java,
                    it,
                    listOf(SOE),
                    listOf("first.next.value[].pin, $KNOCK", "second.next.value[].pin, $PLAIN"),
                ),
                Row(UcStrayListed::class.java, it, listOf(IAE), listOf("purse<UrNote>.knock.pin, $KNOCK")),
                Row(UcStrayListedImpl::class.java, it, listOf(IAE), listOf("purse<UrNote>.knock.pin, $KNOCK")),
                // P3 growing-type holders in `UnwrittenReadsCorpusPlacesFixtures.kt`: `main` overflowed or threw, and
                // the bounded walk now reaches `Knock`.
                Row(UpHoldsGrowArray::class.java, it, listOf(DATABIND), listOf("held.value.pin, $KNOCK")),
                Row(UpHoldsGrowContent::class.java, it, listOf(SOE), listOf("held.next[].value[].pin, $KNOCK")),
                Row(UpHoldsGrowConverted::class.java, it, listOf(SOE), listOf("held.next.value[].pin, $KNOCK")),
                Row(UpHoldsGrowFlat::class.java, it, listOf(SOE), listOf("held.value.pin, $KNOCK")),
                Row(UpHoldsGrowKeyed::class.java, it, listOf(SOE), listOf("held.next.value{key}.pin, $KNOCK")),
                Row(UpHoldsGrowListed::class.java, it, listOf(SOE), listOf("held.next.value[].pin, $KNOCK")),
                Row(UpHoldsGrowMap::class.java, it, listOf(SOE), listOf("held.next.value{}.pin, $KNOCK")),
                Row(
                    UpHoldsGrowOverClassConverted::class.java,
                    it,
                    listOf(SOE),
                    listOf("held.next.value[].knock.pin, $KNOCK"),
                ),
                Row(UpHoldsGrowPair::class.java, it, listOf(SOE), listOf("held.next.value.pin, $KNOCK")),
                Row(
                    UpHoldsGrowSealed::class.java,
                    it,
                    listOf(SOE),
                    listOf("held<UpGrowSealedCard>.value.pin, $KNOCK"),
                ),
                Row(UpHoldsGrowValued::class.java, it, listOf(SOE), listOf("held.value.pin, $KNOCK")),
            )
        }

        private val MAIN_THREW_HEAD_PASSED: List<Row> = Writer.entries.flatMap {
            listOf(
                // Conflicting getters and unwrapped conflicting getters (refused earlier in a build).
                Row(UcFlatConflict::class.java, it, listOf(DATABIND), emptyList()),
                Row(UcFlatConflictImpl::class.java, it, listOf(DATABIND), emptyList()),
                Row(UcOpenConflicting::class.java, it, listOf(INVALID_DEF), emptyList()),
                // Growing types as roots (erased `T = Object`, no `Knock`) or holding a class's own serializer.
                Row(UcGrowFace::class.java, it, listOf(SOE), emptyList()),
                Row(UcSpinFace::class.java, it, listOf(SOE), emptyList()),
                Row(UcSpinCard::class.java, it, listOf(SOE), emptyList()),
                Row(UpFlatStep::class.java, it, listOf(SOE), emptyList()),
                Row(UpGrowArray::class.java, it, listOf(DATABIND), emptyList()),
                Row(UpGrowContent::class.java, it, listOf(SOE), emptyList()),
                Row(UpGrowConverted::class.java, it, listOf(SOE), emptyList()),
                Row(UpGrowFlat::class.java, it, listOf(SOE), emptyList()),
                Row(UpGrowKeyed::class.java, it, listOf(SOE), emptyList()),
                Row(UpGrowListed::class.java, it, listOf(SOE), emptyList()),
                Row(UpGrowListedLeaf::class.java, it, listOf(SOE), emptyList()),
                Row(UpGrowMap::class.java, it, listOf(SOE), emptyList()),
                Row(UpGrowPair::class.java, it, listOf(SOE), emptyList()),
                Row(UpGrowSealed::class.java, it, listOf(SOE), emptyList()),
                Row(UpGrowSealedLeaf::class.java, it, listOf(SOE), emptyList()),
                Row(UpGrowValued::class.java, it, listOf(SOE), emptyList()),
                Row(UpHoldsGrowOverClassStringed::class.java, it, listOf(SOE), emptyList()),
                Row(UpValuedStep::class.java, it, listOf(SOE), emptyList()),
            )
        }

        private val STEP_4: Map<KeptAtMain, List<Row>> = mapOf(
            KeptAtMain.OWN_DECLARATIONS to Writer.entries.flatMap {
                listOf(
                    Row(
                        UcGrowPair::class.java,
                        it,
                        emptyList(),
                        listOf("first.value.pin, $KNOCK", "second.value.pin, $PLAIN"),
                    ),
                    Row(
                        UcGrowPairImpl::class.java,
                        it,
                        emptyList(),
                        listOf("first.value.pin, $KNOCK", "second.value.pin, $PLAIN"),
                    ),
                    Row(UpHoldsGrowContent::class.java, it, emptyList(), listOf("held.value.pin, $KNOCK")),
                    Row(UpHoldsGrowConverted::class.java, it, emptyList(), listOf("held.value.pin, $KNOCK")),
                    Row(UpHoldsGrowFlat::class.java, it, emptyList(), emptyList()),
                    Row(UpHoldsGrowKeyed::class.java, it, emptyList(), listOf("held.value.pin, $KNOCK")),
                    Row(UpHoldsGrowListed::class.java, it, emptyList(), listOf("held.value.pin, $KNOCK")),
                    Row(UpHoldsGrowMap::class.java, it, emptyList(), listOf("held.value.pin, $KNOCK")),
                    Row(
                        UpHoldsGrowOverClassConverted::class.java,
                        it,
                        emptyList(),
                        listOf("held.value.knock.pin, $KNOCK"),
                    ),
                    Row(UpHoldsGrowPair::class.java, it, emptyList(), listOf("held.value.pin, $KNOCK")),
                    Row(UpHoldsGrowValued::class.java, it, emptyList(), emptyList()),
                )
            },
            KeptAtMain.DECLARED_VALUES to Writer.entries.flatMap {
                listOf(
                    Row(UpHoldsGrowKeyed::class.java, it, emptyList(), listOf("held.value.pin, $KNOCK")),
                    Row(UpHoldsGrowOverClassConverted::class.java, it, emptyList(), emptyList()),
                )
            },
        )

        @JvmStatic
        fun rows(): List<Arguments> =
            (LABEL_CHANGED + MAIN_THREW_HEAD_REFUSED + MAIN_THREW_HEAD_PASSED).map { Arguments.of(it) }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    internal fun `each fixture's answer is main's, or the one listed where it changed`(row: Row) {
        UnwrittenReadsModelTest.answer(row, KeptAtMain.entries.toSet(), WrittenModels()).assert().isEqualTo(row.now)
    }

    @Test
    fun `each mechanism that keeps main's answer, deleted, changes its own rows to the model's answer and no other`() {
        UnwrittenReadsModelTest.deletedDiffers(rows().map { it.get()[0] as Row }, STEP_4).assert().isEmpty()
    }
}
