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

package me.ahoo.wow.query.backend

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.error.QueryExecutionException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.random.Random

class KeysetPlanTest {
    @Test
    fun `rejects position size mismatch and null on non-nullable keys`() {
        val keys = listOf(
            KeysetPlan.Key(Sort.Direction.ASC, mayHoldNull = false),
            KeysetPlan.Key(Sort.Direction.DESC, mayHoldNull = true),
        )
        assertThrows<QueryExecutionException> { KeysetPlan.of(keys, listOf(1)) }
            .message.assert().contains("does not match its sort")
        assertThrows<QueryExecutionException> { KeysetPlan.of(keys, listOf(null, "a")) }
            .message.assert().contains("holds a null value")
    }

    @Test
    fun `produces no branches when every key is nullable descending at null`() {
        val keys = listOf(
            KeysetPlan.Key(Sort.Direction.DESC, mayHoldNull = true),
            KeysetPlan.Key(Sort.Direction.DESC, mayHoldNull = true),
        )
        KeysetPlan.of(keys, listOf(null, null)).branches.assert().isEmpty()
    }

    @Test
    fun `joined keyset pages equal the full sorted list across random nulls, ties and directions`() {
        val random = Random(2026_04_04)
        val directionCombos = listOf(
            listOf(Sort.Direction.ASC, Sort.Direction.ASC, Sort.Direction.ASC),
            listOf(Sort.Direction.ASC, Sort.Direction.DESC, Sort.Direction.ASC),
            listOf(Sort.Direction.DESC, Sort.Direction.ASC, Sort.Direction.DESC),
            listOf(Sort.Direction.DESC, Sort.Direction.DESC, Sort.Direction.ASC),
        )
        val nullabilityCombos = listOf(
            listOf(true, true, false),
            listOf(true, false, false),
            listOf(false, true, false),
            listOf(false, false, false),
        )
        for (directions in directionCombos) {
            for (nullables in nullabilityCombos) {
                val keys = directions.zip(nullables) { d, n -> KeysetPlan.Key(d, n) }
                val rows = List(40) { id ->
                    val k0 = if (nullables[0] && random.nextInt(4) == 0) null else random.nextInt(-2, 3)
                    val k1 = if (nullables[1] && random.nextInt(4) == 0) null else random.nextInt(-2, 3)
                    listOf<Any?>(k0, k1, id)
                }
                val comparator = comparatorOf(directions)
                val expected = rows.sortedWith(comparator)
                for (pageSize in listOf(1, 3, 7)) {
                    val walked = walk(expected, keys, pageSize)
                    walked.assert()
                        .describedAs("dirs=$directions nullables=$nullables pageSize=$pageSize")
                        .isEqualTo(expected)
                }
            }
        }
    }

    private fun walk(
        sortedRows: List<List<Any?>>,
        keys: List<KeysetPlan.Key>,
        pageSize: Int,
    ): List<List<Any?>> {
        val collected = ArrayList<List<Any?>>()
        var after: List<Any?>? = null
        while (true) {
            val page = if (after == null) {
                sortedRows.take(pageSize)
            } else {
                val plan = KeysetPlan.of(keys, after)
                sortedRows.filter { row -> matches(plan, keys, row, after) }.take(pageSize)
            }
            if (page.isEmpty()) break
            collected.addAll(page)
            after = page.last()
            check(collected.size <= sortedRows.size) { "Keyset walk repeated rows." }
        }
        return collected
    }

    private fun matches(
        plan: KeysetPlan,
        keys: List<KeysetPlan.Key>,
        row: List<Any?>,
        cursor: List<Any?>,
    ): Boolean = plan.branches.any { branch ->
        val tiesOk = branch.ties.all { tie ->
            if (tie.isNull) row[tie.key] == null else row[tie.key] == cursor[tie.key]
        }
        tiesOk && matchesStep(branch.step, keys, row, cursor)
    }

    private fun matchesStep(
        step: KeysetPlan.Step,
        keys: List<KeysetPlan.Key>,
        row: List<Any?>,
        cursor: List<Any?>,
    ): Boolean = when (step) {
        is KeysetPlan.Step.NotNull -> row[step.key] != null
        is KeysetPlan.Step.After -> {
            val value = row[step.key] as Int?
            val bound = cursor[step.key] as Int
            if (value == null) {
                step.orNull
            } else if (keys[step.key].direction == Sort.Direction.ASC) {
                value > bound
            } else {
                value < bound
            }
        }
    }

    private fun comparatorOf(directions: List<Sort.Direction>): Comparator<List<Any?>> = Comparator { left, right ->
        directions.indices.firstNotNullOfOrNull { i ->
            val a = left[i] as Int?
            val b = right[i] as Int?
            val cmp = when {
                a == null && b == null -> 0
                a == null -> if (directions[i] == Sort.Direction.ASC) -1 else 1
                b == null -> if (directions[i] == Sort.Direction.ASC) 1 else -1
                else -> if (directions[i] == Sort.Direction.ASC) a.compareTo(b) else b.compareTo(a)
            }
            cmp.takeIf { it != 0 }
        } ?: 0
    }
}
