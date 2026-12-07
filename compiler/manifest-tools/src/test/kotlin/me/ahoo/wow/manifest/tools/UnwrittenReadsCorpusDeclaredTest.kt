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
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * [UnwrittenReads] on the comparison corpus's axes below a value read `as` another class that
 * [UnwrittenReadsCorpusAxesTest] does not hold (`UnwrittenReadsCorpusDeclaredFixtures.kt`) answers as `main` did, or as
 * listed where it changed, in [UnwrittenReadsModelTest]'s terms: the order the declared type's listing is walked in
 * against the listed property's type, of the value, of a list's elements and of a map's values, of a polymorphic type,
 * and a listing of the property's own type; the declared type written as another object, by its `@JsonValue` and by
 * its class's converter; a property no member of the class read as reads, which the declared type itself reads by its
 * builder.
 */
class UnwrittenReadsCorpusDeclaredTest {
    companion object {
        private const val BASE = "a constructor parameter of UcBase"
        private const val SUB = "a constructor parameter of UcSub"
        private const val BUILT = "UcBuiltInstantiatedHeld"

        private val SAME: List<Row> = Writer.entries.flatMap {
            listOf(
                // The declared type's getter lists a subclass of its concrete type: the type's own object first, then the
                // subclass, as `main` checked a property's type before the subtypes it lists, of the value and of a list's
                // elements. And a listing of the getter's own type: its object at the getter's own path.
                Row(UcHoldsBaseListed::class.java, it, listOf("held.base.pin, $BASE", "held.base<UcSub>.pin, $SUB")),
                Row(UcBaseListedImpl::class.java, it, listOf("base.pin, $BASE", "base<UcSub>.pin, $SUB")),
                Row(
                    UcHoldsBasesListed::class.java,
                    it,
                    listOf("held.bases[].pin, $BASE", "held.bases[]<UcSub>.pin, $SUB")
                ),
                Row(UcBasesListedImpl::class.java, it, listOf("bases[].pin, $BASE", "bases[]<UcSub>.pin, $SUB")),
                Row(
                    UcHoldsBaseMapListed::class.java,
                    it,
                    listOf("held.bases{}.pin, $BASE", "held.bases{}<UcSub>.pin, $SUB")
                ),
                Row(UcBaseMapListedImpl::class.java, it, listOf("bases{}.pin, $BASE", "bases{}<UcSub>.pin, $SUB")),
                Row(UcHoldsSelfListed::class.java, it, listOf("held.knock.pin, $KNOCK")),
                // The same of a polymorphic class, whose own object is a branch of its union.
                Row(
                    UcHoldsTaggedListed::class.java,
                    it,
                    listOf(
                        "held.tagged.pin, a constructor parameter of UcTagged",
                        "held.tagged<UcTaggedSub>.pin, a constructor parameter of UcTaggedSub",
                    )
                ),
                // The declared type written as a bean by its `@JsonValue` or its class's converter, which the class read
                // as turns off: the bean's values walked at the held value's path, as `main`'s visit of what the type
                // writes was handed on to the bean's.
                Row(UcHoldsValuedBox::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(UcHoldsConvertedBox::class.java, it, listOf("held.knock.pin, $KNOCK")),
                // A property no member of the class read as reads, named as the declared type itself reads it, by its
                // builder, as `main` named each property by the type's own description.
                Row(
                    UcHoldsBuiltInstantiated::class.java,
                    it,
                    listOf("held.extra, a property of its builder $BUILT\$Builder")
                ),
            )
        }

        /** Step 4's rows of [KeptAtMain.OWN_DECLARATIONS]: where it keeps `main`'s answer, the model's answer there. */
        private val OWN_DECLARATIONS: List<Row> = Writer.entries.flatMap {
            listOf(
                // The class read as's own getter, which lists no subclass.
                Row(UcHoldsBaseListed::class.java, it, emptyList(), listOf("held.base.pin, $BASE")),
                Row(UcHoldsBasesListed::class.java, it, emptyList(), listOf("held.bases[].pin, $BASE")),
                Row(UcHoldsBaseMapListed::class.java, it, emptyList(), listOf("held.bases{}.pin, $BASE")),
                // The class read as writes and reads its own `note`.
                Row(UcHoldsValuedBox::class.java, it, emptyList(), emptyList()),
                Row(UcHoldsConvertedBox::class.java, it, emptyList(), emptyList()),
                // Named by the class read as, whose own instantiator reads it.
                Row(
                    UcHoldsBuiltInstantiated::class.java,
                    it,
                    emptyList(),
                    listOf("held.extra, a constructor parameter of $BUILT\$Impl")
                ),
            )
        }

        /** Step 4's rows of [KeptAtMain.UNTYPED_SUBTYPES]: concrete property listings with no type id are not walked. */
        private val UNTYPED_SUBTYPES: List<Row> = Writer.entries.flatMap {
            listOf(
                Row(UcBaseListedImpl::class.java, it, emptyList(), listOf("base.pin, $BASE")),
                Row(UcBasesListedImpl::class.java, it, emptyList(), listOf("bases[].pin, $BASE")),
                Row(UcBaseMapListedImpl::class.java, it, emptyList(), listOf("bases{}.pin, $BASE")),
            )
        }

        /** Step 4's rows: where a mechanism keeps `main`'s answer, the model's answer there. */
        private val STEP_4: Map<KeptAtMain, List<Row>> = mapOf(
            KeptAtMain.OWN_DECLARATIONS to OWN_DECLARATIONS,
            KeptAtMain.UNTYPED_SUBTYPES to UNTYPED_SUBTYPES,
        )

        @JvmStatic
        fun rows(): List<Arguments> = UnwrittenReadsModelTest.table(emptyList(), SAME).map { Arguments.of(it) }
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

    @Test
    fun `each label that names how the declared type itself reads names a value Wow's JSON loses`() {
        // The class read as's own instantiator reads `extra`, not the declared type's builder, and Wow's JSON writes none
        // of it.
        val read = """{"sku":"s","held":{"sku":"a","extra":"e"}}"""
        StateJson.mapper.readValue(read, UcHoldsBuiltInstantiated::class.java).held.hasExtra().assert().isTrue()
        StateJson.mapper.writeValueAsString(UcHoldsBuiltInstantiated("s", UcBuiltInstantiatedHeld.Impl("a", "e")))
            .assert().isEqualTo("""{"sku":"s","held":{"sku":"a"}}""")
    }
}
