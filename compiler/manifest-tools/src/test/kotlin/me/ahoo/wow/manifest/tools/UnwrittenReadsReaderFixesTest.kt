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
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Companion.KNOCK
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Row
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads.Writer
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.provider.Arguments

/**
 * Regression tests for the independent review findings on #8035 under Step 4's [WrittenModel]-backed [UnwrittenReads].
 */
class UnwrittenReadsReaderFixesTest {
    @Test
    fun `each reader-finding regression row takes its step-4 WrittenModel answer`() {
        try {
            UnwrittenReadsModelTest.step4Differs(rows().map { it.get()[0] as Row }, STEP_4).assert().isEmpty()
        } finally {
            StateJson.mapper.clearCaches()
            WowJson.mapper.clearCaches()
        }
    }

    @Test
    fun `overlapping step-4 rows take their WrittenModel answers`() {
        val models = WrittenModels()
        try {
            for (writer in CORPUS_WRITERS) {
                UnwrittenReads.problems("x", UcHoldsKnockConverted::class.java, writer, models)
                    .assert().isEmpty()
                UnwrittenReads.problems("x", UcHoldsKnockStringed::class.java, writer, models)
                    .assert().isEmpty()
                UnwrittenReads.problems("x", WmContexts::class.java, writer, models)
                    .map { it.what.replace(UnwrittenReadsModelTest.PACKAGE, "") }
                    .assert().isEqualTo(
                        if (writer == Writer.WOW_JSON) {
                            listOf(
                                "opens[].b, a constructor parameter of WmOpenTwo",
                                "maybe.b, a constructor parameter of WmTwo",
                                "plain<WmPlainA>.a, a constructor parameter of WmPlainA",
                            )
                        } else {
                            emptyList()
                        },
                    )
            }
        } finally {
            StateJson.mapper.clearCaches()
            WowJson.mapper.clearCaches()
        }
    }

    companion object {
        private const val SOE = "THROWS StackOverflowError"
        private const val SUB = "a constructor parameter of UcSub"

        private val SAME: List<Row> = CORPUS_WRITERS.flatMap {
            listOf(
                Row(UpHoldsFaceBean::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(UpHoldsFaceValued::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(
                    UpPrefixedListed::class.java,
                    it,
                    listOf("p_base.pin, a constructor parameter of UcBase", "p_base<UcSub>.pin, $SUB"),
                ),
                Row(UpHoldsRaw::class.java, it, listOf("raw.pin, $KNOCK")),
                Row(UpHoldsFuture::class.java, it, listOf("future.pin, $KNOCK")),
                Row(UpHoldsListedValued::class.java, it, listOf("held<UpListedValuedSub>.knock.pin, $KNOCK")),
                Row(UpHoldsOrderedListed::class.java, it, listOf("base<UpOrderedSub>.knock.pin, $KNOCK")),
                Row(UpHoldsResult::class.java, it, listOf("held.pin, $KNOCK")),
                Row(UpHoldsClearedConverter::class.java, it, emptyList()),
                Row(UpHoldsClearedDeserializer::class.java, it, emptyList()),
                Row(
                    UpHoldsUnwrappedAnyGetter::class.java,
                    it,
                    emptyList(),
                    if (it == Writer.WOW_JSON) listOf("pin, a setter of UpAnyGetterInner") else emptyList(),
                ),
                Row(UpHoldsUnwrappedDelegating::class.java, it, emptyList()),
            )
        }

        private val CHANGED: List<Row> = CORPUS_WRITERS.flatMap {
            listOf(
                Row(UpGrowRaw::class.java, it, listOf(SOE), emptyList()),
                Row(UpHoldsGrowRaw::class.java, it, listOf(SOE), listOf("held.value.pin, $KNOCK")),
                Row(UpGrowArrayList::class.java, it, listOf(SOE), emptyList()),
                Row(UpHoldsGrowArrayList::class.java, it, listOf(SOE), listOf("held.value.pin, $KNOCK")),
            )
        }

        private val STEP_4: List<Row> = CORPUS_WRITERS.flatMap {
            listOf(
                Row(UpHoldsFaceBean::class.java, it, emptyList(), emptyList()),
                Row(UpHoldsFaceValued::class.java, it, emptyList(), emptyList()),
                Row(
                    UpHoldsClearedConverter::class.java,
                    it,
                    emptyList(),
                    listOf("held.pin, a setter of UpClearedConverterSub"),
                ),
                Row(UpHoldsRaw::class.java, it, emptyList(), emptyList()),
                Row(UpHoldsFuture::class.java, it, emptyList(), emptyList()),
                Row(UpHoldsResult::class.java, it, emptyList(), emptyList()),
                Row(
                    UpPrefixedListed::class.java,
                    it,
                    emptyList(),
                    listOf("p_base.pin, a constructor parameter of UcBase"),
                ),
                Row(UpHoldsListedValued::class.java, it, emptyList(), emptyList()),
                Row(UpHoldsOrderedListed::class.java, it, emptyList(), listOf("base.knock.pin, $KNOCK")),
            )
        }

        @JvmStatic
        fun rows(): List<Arguments> = (SAME + CHANGED).map { Arguments.of(it) }
    }
}
