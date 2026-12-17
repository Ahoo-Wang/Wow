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

package me.ahoo.wow.query.aggregation

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RunningFunction
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import kotlin.math.abs

/**
 * Verifies incremental [GroupWindows] running window evaluation across bounded frames, unbounded frames, nulls,
 * floating-point cancellation, extreme-value overflow, and large partition sizes (#9256).
 */
class SlidingWindowsTest {
    @Test
    fun `matches naive reference across frame sizes, directions, partitions and sparse nulls`() {
        val valuesA: List<Double?> = listOf(null, null, 10.0, null, 20.0, 30.0, null, null, null, 40.0, -5.0, null)
        val valuesB: List<Double?> = listOf(100.0, -50.0, null, 25.0, 0.0, 75.0)
        val frames = listOf(null, 1, 2, 3, 5, valuesA.size, valuesA.size + 4)

        for (direction in listOf(Sort.Direction.ASC, Sort.Direction.DESC)) {
            for (frame in frames) {
                for (function in listOf(RunningFunction.SUM, RunningFunction.AVG)) {
                    val rows = buildList {
                        valuesA.forEachIndexed { idx, value -> add(row("a", idx, value)) }
                        valuesB.forEachIndexed { idx, value -> add(row("b", idx, value)) }
                    }
                    // Shuffle input order deterministically so sorting within partitions is exercised.
                    val shuffled = rows.reversed()
                    val result = applyRunning(shuffled, frame, function, direction, within = listOf("part"))
                    val byKey = result.associateBy { it["part"].stringValue() to it["seq"].intValue() }

                    assertPartitionMatchesNaive("a", valuesA, frame, function, direction, byKey)
                    assertPartitionMatchesNaive("b", valuesB, frame, function, direction, byKey)
                }
            }
        }
    }

    @Test
    fun `avoids floating-point subtraction drift when a large value leaves a sliding frame`() {
        val values: List<Double?> = listOf(1e16, 1.0, 2.0, 3.0, 4.0)
        val rows = values.mapIndexed { idx, value -> row("p", idx, value) }

        val sumResult = applyRunning(rows, frame = 2, function = RunningFunction.SUM)
        val avgResult = applyRunning(rows, frame = 2, function = RunningFunction.AVG)

        sumResult.map { it["w"].doubleValue() }.assert()
            .containsExactly(1e16, 1e16 + 1.0, 3.0, 5.0, 7.0)
        avgResult.map { it["w"].doubleValue() }.assert()
            .containsExactly(1e16, (1e16 + 1.0) / 2.0, 1.5, 2.5, 3.5)
    }

    @Test
    fun `recovers cleanly after extreme values leave a sliding frame`() {
        val values: List<Double?> = listOf(HUGE, HUGE, 1.0, 2.0)
        val rows = values.mapIndexed { idx, value -> row("p", idx, value) }

        val sumResult = applyRunning(rows, frame = 2, function = RunningFunction.SUM)
        val avgResult = applyRunning(rows, frame = 2, function = RunningFunction.AVG)

        // Frame [HUGE, HUGE] overflows SUM to +Infinity, then later frames recover exact finite values.
        sumResult[0]["w"].doubleValue().assert().isEqualTo(HUGE)
        sumResult[1]["w"].doubleValue().isInfinite().assert().isTrue()
        sumResult[2]["w"].doubleValue().assert().isEqualTo(HUGE + 1.0)
        sumResult[3]["w"].doubleValue().assert().isEqualTo(3.0)

        // Moving average stays finite across every frame, including [HUGE, HUGE].
        avgResult[0]["w"].doubleValue().assert().isEqualTo(HUGE)
        avgResult[1]["w"].doubleValue().assert().isEqualTo(HUGE)
        avgResult[2]["w"].doubleValue().assert().isEqualTo((HUGE + 1.0) / 2.0)
        avgResult[3]["w"].doubleValue().assert().isEqualTo(1.5)
    }

    @Test
    fun `keeps moving average finite under same-sign and opposite-sign overflow`() {
        val negative = listOf(-HUGE, -HUGE, -HUGE).mapIndexed { idx, value -> row("p", idx, value) }
        val negAvg = applyRunning(negative, frame = 2, function = RunningFunction.AVG)
        negAvg.map { it["w"].doubleValue() }.assert().containsExactly(-HUGE, -HUGE, -HUGE)

        val mixed = listOf(HUGE, HUGE, -HUGE, -HUGE, 2.0).mapIndexed { idx, value -> row("p", idx, value) }
        val boundedAvg = applyRunning(mixed, frame = 3, function = RunningFunction.AVG)
        val unboundedAvg = applyRunning(mixed, frame = null, function = RunningFunction.AVG)

        boundedAvg[0]["w"].doubleValue().assert().isEqualTo(HUGE)
        boundedAvg[1]["w"].doubleValue().assert().isEqualTo(HUGE)
        assertClose(boundedAvg[2]["w"].doubleValue(), HUGE / 3.0)
        assertClose(boundedAvg[3]["w"].doubleValue(), -HUGE / 3.0)
        assertClose(boundedAvg[4]["w"].doubleValue(), (-HUGE / 3.0) + (-HUGE / 3.0) + (2.0 / 3.0))

        unboundedAvg[0]["w"].doubleValue().assert().isEqualTo(HUGE)
        unboundedAvg[1]["w"].doubleValue().assert().isEqualTo(HUGE)
        assertClose(unboundedAvg[2]["w"].doubleValue(), HUGE / 3.0)
        unboundedAvg[3]["w"].doubleValue().assert().isEqualTo(0.0)
        assertClose(unboundedAvg[4]["w"].doubleValue(), 2.0 / 5.0)
    }

    @Test
    fun `computes large bounded and unbounded windows accurately in linear time`() {
        val count = 10_000
        val frame = 1_000
        val rows = (1..count).map { seq -> row("p", seq, seq.toDouble()) }

        val boundedSum = applyRunning(rows, frame = frame, function = RunningFunction.SUM)
        val boundedAvg = applyRunning(rows, frame = frame, function = RunningFunction.AVG)
        val unboundedSum = applyRunning(rows, frame = null, function = RunningFunction.SUM)
        val unboundedAvg = applyRunning(rows, frame = null, function = RunningFunction.AVG)

        // Last bounded window covers 9001..10000: sum = 1000 * 19001 / 2 = 9_500_500, avg = 9500.5.
        boundedSum.last()["w"].doubleValue().assert().isEqualTo(9_500_500.0)
        boundedAvg.last()["w"].doubleValue().assert().isEqualTo(9_500.5)

        // Unbounded window covers 1..10000: sum = 10000 * 10001 / 2 = 50_005_000, avg = 5000.5.
        unboundedSum.last()["w"].doubleValue().assert().isEqualTo(50_005_000.0)
        unboundedAvg.last()["w"].doubleValue().assert().isEqualTo(5_000.5)
    }

    private fun applyRunning(
        rows: List<ObjectNode>,
        frame: Int?,
        function: RunningFunction,
        direction: Sort.Direction = Sort.Direction.ASC,
        within: List<String> = emptyList(),
    ): List<ObjectNode> {
        val query = AggregationQuery(
            groupBy = listOf(
                AggregationGroup.Terms(QueryField("part"), "part"),
                AggregationGroup.Terms(QueryField("seq"), "seq"),
            ),
            metrics = listOf(
                AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(QueryField("v")), "v"),
                AggregationMetric.Derived(
                    "w",
                    DerivedExpression.Running(
                        metric = "v",
                        order = Sort(QueryField("seq"), direction),
                        within = within,
                        frame = frame,
                        function = function,
                    ),
                ),
            ),
        )
        return GroupWindows(query, setOf("w"), emptyMap()).apply(rows.map { it.deepCopy() })
    }

    private fun assertPartitionMatchesNaive(
        part: String,
        values: List<Double?>,
        frame: Int?,
        function: RunningFunction,
        direction: Sort.Direction,
        byKey: Map<Pair<String, Int>, ObjectNode>,
    ) {
        val ordered = if (direction == Sort.Direction.ASC) values.indices.toList() else values.indices.reversed()
        val window = ArrayDeque<Double?>()
        for (seq in ordered) {
            window.addLast(values[seq])
            if (frame != null && window.size > frame) {
                window.removeFirst()
            }
            val present = window.filterNotNull()
            val expected = when {
                present.isEmpty() -> null
                function == RunningFunction.SUM -> present.sum()
                else -> present.average()
            }
            val actualNode = byKey.getValue(part to seq)["w"]
            val actual = actualNode.takeUnless { it.isNull }?.doubleValue()
            if (expected == null) {
                actual.assert().describedAs("$part@$seq frame=$frame fn=$function dir=$direction").isNull()
            } else {
                actual.assert().describedAs("$part@$seq frame=$frame fn=$function dir=$direction").isNotNull()
                assertClose(actual!!, expected)
            }
        }
    }

    private fun assertClose(actual: Double, expected: Double) {
        val tolerance = maxOf(1e-12, abs(expected) * 1e-12)
        (abs(actual - expected) <= tolerance)
            .assert()
            .describedAs("expected=$expected actual=$actual tolerance=$tolerance")
            .isTrue()
    }

    private fun row(part: String, seq: Int, value: Double?): ObjectNode = WowJson.mapper.createObjectNode().apply {
        put("part", part)
        put("seq", seq)
        if (value == null) putNull("v") else put("v", value)
    }

    private companion object {
        const val HUGE: Double = 1e308
    }
}
