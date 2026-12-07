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
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.introspect.AnnotatedField
import tools.jackson.databind.type.TypeFactory

/**
 * Regression tests for the independent review findings on #8035, plus direct unit tests for [DeeperTypes].
 */
class UnwrittenReadsReaderFixesTest {
    private class FieldHolder<T> {
        @JvmField
        val fixedField: List<String> = emptyList()

        @JvmField
        val variableField: List<T>? = null

        @JvmField
        val arrayField: Array<T>? = null

        @JvmField
        val wildcardField: MutableList<out T>? = null

        inner class Inner<U>

        @JvmField
        val ownerVarField: FieldHolder<T>.Inner<String>? = null
    }

    private class RecursiveSelf<T : RecursiveSelf<T>>

    @Test
    fun `DeeperTypes treats arrays uniformly and inspects fields, wildcards, owner types and recursive bounds`() {
        val types = TypeFactory.createDefaultInstance()
        val array1 = types.constructArrayType(String::class.java)
        val array2 = types.constructArrayType(array1)
        DeeperTypes.isAtLeast(array2, array1).assert().isTrue()
        DeeperTypes.isAtLeast(array1, array2).assert().isFalse()

        val writing = StateJson.mapper._serializationContext()
        val holder = writing.introspectBeanDescription(types.constructType(FieldHolder::class.java))
        fun fieldOf(name: String): AnnotatedField = holder.findProperties().first { it.name == name }.field
        DeeperTypes.isFixed(fieldOf("fixedField")).assert().isTrue()
        DeeperTypes.isFixed(fieldOf("variableField")).assert().isFalse()
        DeeperTypes.isFixed(fieldOf("arrayField")).assert().isFalse()
        DeeperTypes.isFixed(fieldOf("wildcardField")).assert().isFalse()
        DeeperTypes.isFixed(fieldOf("ownerVarField")).assert().isFalse()
        DeeperTypes.isFixed(null).assert().isFalse()
        DeeperTypes.isFixed(holder.findDefaultConstructor()).assert().isFalse()

        val recursive = types.constructType(RecursiveSelf::class.java)
        DeeperTypes.isAtLeast(recursive, recursive).assert().isTrue()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    internal fun `each reader-finding regression row matches its recorded answer`(row: Row) {
        try {
            UnwrittenReadsModelTest.answer(row, KeptAtMain.entries.toSet(), WrittenModels()).assert().isEqualTo(row.now)
            val main = onSmallStack {
                runCatching {
                    MainUnwrittenReads.problems("x", row.type, MainUnwrittenReads.Writer.valueOf(row.writer.name))
                        .map { it.what.replace(UnwrittenReadsModelTest.PACKAGE, "") }
                }.getOrElse { listOf("THROWS ${it.javaClass.simpleName}") }
            }
            main.assert().describedAs("main for $row").isEqualTo(row.main)
        } finally {
            StateJson.mapper.clearCaches()
            WowJson.mapper.clearCaches()
        }
    }

    @Test
    fun `each mechanism that keeps main's answer, deleted, changes its own rows to the model's answer and no other`() {
        try {
            UnwrittenReadsModelTest.deletedDiffers(rows().map { it.get()[0] as Row }, STEP_4).assert().isEmpty()
        } finally {
            StateJson.mapper.clearCaches()
            WowJson.mapper.clearCaches()
        }
    }

    @Test
    fun `deleting every KeptAtMain switch together pins overlapping rows' step-4 answers`() {
        val models = WrittenModels()
        try {
            for (writer in Writer.entries) {
                UnwrittenReads.problems("x", UcHoldsKnockConverted::class.java, writer, models, emptySet())
                    .assert().isEmpty()
                UnwrittenReads.problems("x", UcHoldsKnockStringed::class.java, writer, models, emptySet())
                    .assert().isEmpty()
                UnwrittenReads.problems("x", WmContexts::class.java, writer, models, emptySet())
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

        private val SAME: List<Row> = Writer.entries.flatMap {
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
                Row(UpHoldsUnwrappedAnyGetter::class.java, it, emptyList()),
                Row(UpHoldsUnwrappedDelegating::class.java, it, emptyList()),
            )
        }

        private val CHANGED: List<Row> = Writer.entries.flatMap {
            listOf(
                Row(UpGrowRaw::class.java, it, listOf(SOE), emptyList()),
                Row(UpHoldsGrowRaw::class.java, it, listOf(SOE), listOf("held.value.pin, $KNOCK")),
                Row(UpGrowArrayList::class.java, it, listOf(SOE), emptyList()),
                Row(UpHoldsGrowArrayList::class.java, it, listOf(SOE), listOf("held.value.pin, $KNOCK")),
            )
        }

        private val STEP_4: Map<KeptAtMain, List<Row>> = mapOf(
            KeptAtMain.OWN_DECLARATIONS to Writer.entries.flatMap {
                listOf(
                    Row(UpHoldsFaceBean::class.java, it, emptyList(), emptyList()),
                    Row(
                        UpHoldsFaceValued::class.java,
                        it,
                        emptyList(),
                        listOf("held.plain.pin, a constructor parameter of UnwrittenReadsTest\$Plain"),
                    ),
                    Row(
                        UpHoldsClearedConverter::class.java,
                        it,
                        emptyList(),
                        listOf("held.pin, a setter of UpClearedConverterSub"),
                    ),
                )
            },
            KeptAtMain.DECLARED_VALUES to Writer.entries.flatMap {
                listOf(
                    Row(UpHoldsRaw::class.java, it, emptyList(), emptyList()),
                    Row(UpHoldsFuture::class.java, it, emptyList(), emptyList()),
                    Row(UpHoldsResult::class.java, it, emptyList(), emptyList()),
                )
            },
            KeptAtMain.UNTYPED_SUBTYPES to Writer.entries.flatMap {
                listOf(
                    Row(
                        UpPrefixedListed::class.java,
                        it,
                        emptyList(),
                        listOf("p_base.pin, a constructor parameter of UcBase"),
                    ),
                    Row(UpHoldsListedValued::class.java, it, emptyList(), emptyList()),
                    Row(UpHoldsOrderedListed::class.java, it, emptyList(), listOf("base.knock.pin, $KNOCK")),
                )
            },
        )

        @JvmStatic
        fun rows(): List<Arguments> = (SAME + CHANGED).map { Arguments.of(it) }
    }
}
