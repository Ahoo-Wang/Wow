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

/** Axis values some selected case holds together; [fastPath] when that case is to be [CorpusCase.isFastPathShaped]. */
internal data class Goal(val values: List<Enum<*>>, val fastPath: Boolean = false)

/**
 * The cases the corpus generates: every pair of axis values a fixture can hold together, the triples in which a mark's
 * reader has gone wrong before, and each form at each level in the shape a node publishes without a mask.
 *
 * The selection is greedy and deterministic: again and again the case that meets most goals not met yet, the first one
 * of the product on a tie, until every goal is met. A new axis value extends it with no list to edit.
 */
internal object CorpusSelection {
    private val TRIPLES: List<(CorpusCase) -> List<Enum<*>>> = listOf(
        { listOf(it.form, it.kind, it.place) },
        { listOf(it.nesting, it.poly, it.kind) },
        { listOf(it.kind, it.place, it.container) },
        { listOf(it.form, it.omission, it.container) },
        { listOf(it.nesting, it.kind, it.container) },
        { listOf(it.nesting, it.kind, it.level) },
        { listOf(it.form, it.nesting, it.kind) },
    )

    /** Every combination of axis values, the last axis varying fastest. */
    val product: List<CorpusCase> by lazy {
        val axes: List<List<Enum<*>>> = listOf(
            Form.entries,
            Rename.entries,
            Omission.entries,
            Nesting.entries,
            Poly.entries,
            Kind.entries,
            Place.entries,
            Container.entries,
            Level.entries,
        )
        axes.fold(listOf(emptyList<Enum<*>>())) { tuples, axis ->
            tuples.flatMap { tuple -> axis.map { tuple + it } }
        }.map(::caseOf)
    }

    /** The combinations a fixture can be of ([undeclarable]). */
    val declarable: List<CorpusCase> by lazy { product.filter { undeclarable(it) == null } }

    /** Every goal some declarable case meets. */
    val goals: Set<Goal> by lazy { declarable.flatMapTo(LinkedHashSet(), ::goalsOf) }

    /** The selected cases, numbered from 1 in the order they were taken. */
    val selected: List<CorpusCase> by lazy(::select)

    /** The goals [case] meets. */
    fun goalsOf(case: CorpusCase): List<Goal> {
        val values = case.values
        val pairs = values.indices.flatMap { first ->
            (first + 1 until values.size).map { second -> Goal(listOf(values[first], values[second])) }
        }
        val triples = TRIPLES.map { Goal(it(case)) }
        val valueType = Goal(listOf(case.form, case.place, case.container)).takeIf { case.place == Place.VALUE_TYPE }
        val fastPath = Goal(listOf(case.form, case.level), fastPath = true).takeIf { case.isFastPathShaped }
        return pairs + triples + listOfNotNull(valueType, fastPath)
    }

    private fun select(): List<CorpusCase> {
        val numbers = goals.withIndex().associate { (number, goal) -> goal to number }
        val met = declarable.map { case -> goalsOf(case).map { numbers.getValue(it) }.toIntArray() }
        val open = BooleanArray(numbers.size) { true }
        val taken = mutableListOf<CorpusCase>()
        while (open.any { it }) {
            // The first one on a tie.
            val best = met.indices.maxBy { index -> met[index].count { open[it] } }
            met[best].forEach { open[it] = false }
            taken += declarable[best].copy(number = taken.size + 1)
        }
        return taken
    }

    private fun caseOf(values: List<Enum<*>>): CorpusCase {
        val next = values.iterator()
        return CorpusCase(
            form = next.next() as Form,
            rename = next.next() as Rename,
            omission = next.next() as Omission,
            nesting = next.next() as Nesting,
            poly = next.next() as Poly,
            kind = next.next() as Kind,
            place = next.next() as Place,
            container = next.next() as Container,
            level = next.next() as Level,
        )
    }
}
