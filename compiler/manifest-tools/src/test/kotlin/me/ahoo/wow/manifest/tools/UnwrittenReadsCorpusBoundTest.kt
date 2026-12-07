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
import me.ahoo.wow.manifest.tools.UnwrittenReads.Writer
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Companion.KNOCK
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Row
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.provider.Arguments

/**
 * [UnwrittenReads] on the comparison corpus's axes of where the walk below a value read `as` another class stops
 * (`UnwrittenReadsCorpusBoundFixtures.kt`) answers as `main` did, or as listed where it changed, in
 * [UnwrittenReadsModelTest]'s terms: a recursive type held directly or in a list; a type whose arguments grow through
 * what its reader reads against through what its writer writes, each held directly, in a list and below another
 * declared type; through a getter written whole and ignored for reading; a type written over a fixed argument that
 * holds its holder's argument beside another class, or beside none it does not, directly or through a wrap of it.
 */
class UnwrittenReadsCorpusBoundTest {
    companion object {
        private const val PLAIN = "a constructor parameter of UnwrittenReadsTest\$Plain"

        private val SAME: List<Row> = Writer.entries.flatMap {
            listOf(
                // A recursive abstract type read as one class, held directly, in a list, or over the argument its getter
                // writes it over: held from its first entry, so the value of its own type it writes is not walked, as
                // `main` walked each type once, and its other value is checked at its own path.
                Row(UcHoldsChain::class.java, it, listOf("held.value.pin, $KNOCK")),
                Row(UcHoldsChains::class.java, it, listOf("held[].value.pin, $KNOCK")),
                Row(UcHoldsLinkDirect::class.java, it, listOf("held.value.pin, $PLAIN")),
                // A type whose arguments grow through what its reader reads only, which `main`'s walk of what is written
                // finished: its getter's type over a fixed other argument walked once, as on `main`, held directly, in
                // a list or below another declared type.
                Row(
                    UcHoldsReadGrow::class.java,
                    it,
                    listOf("held.next.value.pin, $PLAIN", "held.value.pin, $KNOCK")
                ),
                Row(
                    UcHoldsReadGrows::class.java,
                    it,
                    listOf("held[].next.value.pin, $PLAIN", "held[].value.pin, $KNOCK")
                ),
                Row(
                    UcHoldsReadGrowOuter::class.java,
                    it,
                    listOf("held.link.next.value.pin, $PLAIN", "held.link.value.pin, $KNOCK")
                ),
                // A type written over a fixed argument that holds its holder's argument and another class: walked, as on
                // `main`, no deeper than its holder for the class it names beside.
                Row(
                    UcHoldsDuoLink::class.java,
                    it,
                    listOf("held.next.value.first.pin, $KNOCK", "held.next.value.second.pin, $PLAIN")
                ),
                // A type its getter declares over no type variable, which holds its holder's argument and no class it
                // does not: walked, as `main` went into each type once, so its classes are named at its own path first,
                // and `Knock`, which the holder names only as the argument of a class that writes none of it, is named,
                // directly or through a wrap the getter writes over the fixed argument that writes the type over it.
                Row(
                    UcHoldsDuoDeep::class.java,
                    it,
                    listOf("held.next.value.first.first.pin, $KNOCK", "held.next.value.first.second.pin, $PLAIN")
                ),
                Row(
                    UcHoldsGhost::class.java,
                    it,
                    listOf("held.next.value.first.second.pin, $PLAIN", "held.next.value.second.pin, $KNOCK")
                ),
                Row(
                    UcHoldsWrapFace::class.java,
                    it,
                    listOf("held.link.face.value.first.second.pin, $PLAIN", "held.link.face.value.second.pin, $KNOCK")
                ),
                // Two types over a variable written beside each other, the second deeper than the first and naming no class
                // it does not: the first is no longer held once walked, so the second is walked and its `Knock` named.
                Row(
                    UcHoldsFacePair::class.java,
                    it,
                    listOf("held.first.value.second.pin, $PLAIN", "held.second.value.second.pin, $KNOCK")
                ),
            )
        }

        private val CHANGED: List<Row> = Writer.entries.flatMap {
            listOf(
                // A type whose arguments grow through what its writer writes, held directly or in a list: `main`'s walk
                // overflowed its stack, as on `UnwrittenReadsModelTest`'s growing types; the walk goes into a type of
                // its class that names a class it did not (`List`), and stops at a deeper one.
                Row(
                    UcHoldsGrowFace::class.java,
                    it,
                    listOf("THROWS StackOverflowError"),
                    listOf("held.next.value[].pin, $KNOCK"),
                ),
                Row(
                    UcHoldsGrowFaces::class.java,
                    it,
                    listOf("THROWS StackOverflowError"),
                    listOf("held[].next.value[].pin, $KNOCK"),
                ),
                // The same through a getter written by a serializer of its own and ignored for reading, which the model's
                // analysis of growing types does not see: `main`'s walk overflowed its stack; the walk stops the same way.
                Row(
                    UcHoldsSpin::class.java,
                    it,
                    listOf("THROWS StackOverflowError"),
                    listOf("held.deeper.value[].pin, $KNOCK"),
                ),
            )
        }

        /** Step 4's rows of [KeptAtMain.OWN_DECLARATIONS]: where it keeps `main`'s answer, the model's answer there. */
        private val OWN_DECLARATIONS: List<Row> = Writer.entries.flatMap {
            listOf(
                // The model's object of the class read as at its own value of its type, one of its own there, walked
                // once below its first.
                Row(UcHoldsChain::class.java, it, emptyList(), listOf("held.next.value.pin, $KNOCK")),
                Row(UcHoldsChains::class.java, it, emptyList(), listOf("held[].next.value.pin, $KNOCK")),
                // The class read as's own values, in the model's order: the getter's type over the fixed argument once.
                Row(
                    UcHoldsReadGrow::class.java,
                    it,
                    emptyList(),
                    listOf("held.value.pin, $KNOCK", "held.next.value.pin, $PLAIN")
                ),
                Row(
                    UcHoldsReadGrows::class.java,
                    it,
                    emptyList(),
                    listOf("held[].value.pin, $KNOCK", "held[].next.value.pin, $PLAIN")
                ),
                Row(
                    UcHoldsReadGrowOuter::class.java,
                    it,
                    emptyList(),
                    listOf("held.link.value.pin, $KNOCK", "held.link.next.value.pin, $PLAIN")
                ),
                // The class read as writes no `next`, which only the declared type writes.
                Row(UcHoldsGrowFace::class.java, it, emptyList(), listOf("held.value.pin, $KNOCK")),
                Row(UcHoldsGrowFaces::class.java, it, emptyList(), listOf("held[].value.pin, $KNOCK")),
                // Nor `deeper`, which the declared type writes as a text.
                Row(UcHoldsSpin::class.java, it, emptyList(), listOf("held.value.pin, $KNOCK")),
                // The class read as's own `value` first, in the model's order.
                Row(
                    UcHoldsDuoLink::class.java,
                    it,
                    emptyList(),
                    listOf("held.value.pin, $KNOCK", "held.next.value.second.pin, $PLAIN")
                ),
                // The class read as's own `next`, of the fixed type, walked once below its first.
                Row(
                    UcHoldsDuoDeep::class.java,
                    it,
                    emptyList(),
                    listOf(
                        "held.next.next.value.first.first.pin, $KNOCK",
                        "held.next.next.value.first.second.pin, $PLAIN",
                    )
                ),
                Row(
                    UcHoldsGhost::class.java,
                    it,
                    emptyList(),
                    listOf("held.next.next.value.first.second.pin, $PLAIN", "held.next.next.value.second.pin, $KNOCK")
                ),
            )
        }

        /** Step 4's rows: the model's answer on each fixture. */
        private val STEP_4: List<Row> = OWN_DECLARATIONS + Writer.entries.flatMap {
            listOf(
                Row(UcHoldsChain::class.java, it, emptyList(), listOf("held.value.pin, $KNOCK")),
                Row(UcHoldsChains::class.java, it, emptyList(), listOf("held[].value.pin, $KNOCK")),
                Row(
                    UcHoldsDuoDeep::class.java,
                    it,
                    emptyList(),
                    listOf("held.next.value.first.first.pin, $KNOCK", "held.next.value.first.second.pin, $PLAIN"),
                ),
                Row(
                    UcHoldsGhost::class.java,
                    it,
                    emptyList(),
                    listOf("held.next.value.first.second.pin, $PLAIN", "held.next.value.second.pin, $KNOCK"),
                ),
            )
        }

        @JvmStatic
        fun rows(): List<Arguments> =
            UnwrittenReadsModelTest.table(emptyList(), SAME + CHANGED).map { Arguments.of(it) }
    }

    @Test
    fun `each fixture takes its step-4 WrittenModel answer`() {
        UnwrittenReadsModelTest.step4Differs(rows().map { it.get()[0] as Row }, STEP_4).assert().isEmpty()
    }
}
