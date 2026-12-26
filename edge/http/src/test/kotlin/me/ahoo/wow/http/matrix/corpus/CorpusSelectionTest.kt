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

package me.ahoo.wow.http.matrix.corpus

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/**
 * What the corpus covers, held by exact counts, so that no edit of an axis or an exclusion narrows it unseen (#10368).
 * Nothing is compiled here: a count that changed is told before the generated classes are.
 */
class CorpusSelectionTest {
    private val selected = CorpusSelection.selected

    @Test
    fun `the product, the declarable cases and the goals are counted`() {
        CorpusSelection.product.size.assert().isEqualTo(77_760)
        CorpusSelection.declarable.size.assert().isEqualTo(22_275)
        CorpusSelection.goals.size.assert().isEqualTo(706)
        CorpusSelection.goals.count { it.fastPath }.assert().isEqualTo(12)
        CorpusSelection.goals.count { !it.fastPath && it.values.size == 2 }.assert().isEqualTo(465)
        CorpusSelection.goals.count { it.values.size == 3 }.assert().isEqualTo(229)
    }

    @Test
    fun `the selected cases are counted, by their kind and by what a node does with them`() {
        selected.size.assert().isEqualTo(59)
        selected.count { it.kind == Kind.SENSITIVE }.assert().isEqualTo(33)
        selected.count { it.kind == Kind.WRITE_ONLY }.assert().isEqualTo(26)
        selected.count { it.isAnsweredNull }.assert().isEqualTo(8)
        selected.count { it.isFastPathShaped }.assert().isEqualTo(12)
        selected.count { it.place == Place.VALUE_TYPE && !it.form.isJava }.assert().isEqualTo(9)
        selected.count {
            it.place == Place.VALUE_TYPE && !it.form.isJava && it.container == Container.SCALAR
        }.assert().isEqualTo(2)
        selected.count {
            it.place == Place.VALUE_TYPE && !it.form.isJava && it.container != Container.SCALAR
        }.assert().isEqualTo(7)
        selected.sumOf { leavesOf(it).size }.assert().isEqualTo(118)
        selected.sumOf { if (it.isSparse) 2 else 1 }.assert().isEqualTo(97)
        selected.map { it.number }.assert().isEqualTo((1..59).toList())
    }

    @Test
    fun `every goal is met by a selected case that can be declared`() {
        selected.mapNotNull(::undeclarable).assert().isEmpty()
        (CorpusSelection.goals - selected.flatMapTo(HashSet(), CorpusSelection::goalsOf)).assert().isEmpty()
    }

    /** Counted again from the names of the values alone, without the goals the selection works on. */
    @Test
    fun `every pair of axis values is held by a selected case, but the pairs no fixture can hold`() {
        val possible = CorpusSelection.product.flatMapTo(sortedSetOf(), ::pairsOf)
        possible.size.assert().isEqualTo(478)
        (possible - selected.flatMapTo(HashSet(), ::pairsOf)).toList().assert().isEqualTo(
            listOf(
                "form=JAVA_BEAN omission=REQUIRED",
                "form=JAVA_BEAN place=PARAM",
                "form=JAVA_RECORD omission=DEFAULTED",
                "form=JAVA_RECORD omission=NON_EMPTY",
                "form=JAVA_RECORD place=PARAM",
                "form=KOTLIN_BODY omission=REQUIRED",
                "form=KOTLIN_BODY place=PARAM",
                "kind=SENSITIVE place=PARAM",
                "kind=WRITE_ONLY place=VALUE_TYPE",
                "nesting=ROOT poly=PROPERTY",
                "nesting=ROOT poly=WRAPPER_OBJECT",
                "nesting=UNWRAPPED poly=PROPERTY",
                "nesting=UNWRAPPED poly=WRAPPER_OBJECT",
            ),
        )
    }

    @Test
    fun `every form is there at every level in the shape a node publishes without a mask`() {
        val held = selected.filter { it.isFastPathShaped }.map { it.form to it.level }.toSet()
        val every = Form.entries.flatMap { form -> Level.entries.map { form to it } }.toSet()
        held.assert().isEqualTo(every)
    }

    @Test
    fun `the marked values are told apart, none within another`() {
        val sentinels = selected.flatMap(::leavesOf).flatMap { it.sentinels + listOfNotNull(it.defaultSentinel) }
        sentinels.toSet().size.assert().isEqualTo(sentinels.size)
        sentinels.map { it.length }.toSet().assert().isEqualTo(setOf(9))
    }

    private fun pairsOf(case: CorpusCase): List<String> {
        val named = listOf(
            "form=${case.form}",
            "rename=${case.rename}",
            "omission=${case.omission}",
            "nesting=${case.nesting}",
            "poly=${case.poly}",
            "kind=${case.kind}",
            "place=${case.place}",
            "container=${case.container}",
            "level=${case.level}",
        )
        return named.flatMapIndexed { index, first -> named.drop(index + 1).map { "$first $it" } }
    }
}
