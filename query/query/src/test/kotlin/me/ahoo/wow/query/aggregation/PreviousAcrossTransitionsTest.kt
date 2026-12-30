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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.epochOf
import me.ahoo.wow.query.schema.instantOf
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * PREVIOUS along an hourly histogram in a zone with daylight saving time (#5482): a step is one bucket of the
 * histogram's own sequence, so it reaches the bucket before across both transitions, never its own, and the range it
 * reads moves with it.
 */
class PreviousAcrossTransitionsTest {
    private val at = QueryField("at")
    private val hour = AggregationGroup.DateHistogram(at, "hour", AggregationDateUnit.HOUR, "America/New_York")

    private fun epoch(text: String): Long = Instant.parse(text).toEpochMilli()

    @Test
    fun `a step reaches the bucket before across a spring gap and a repeated hour`() {
        val step = PreviousStep(hour, 1, null)
        // 03:00 EDT follows 01:00 EST: 02:00 never happened.
        step.previousKey(epoch("2025-03-09T07:00:00Z")).assert().isEqualTo(epoch("2025-03-09T06:00:00Z"))
        // The second 01:00 (EST) follows the first (EDT).
        step.previousKey(epoch("2025-11-02T06:00:00Z")).assert().isEqualTo(epoch("2025-11-02T05:00:00Z"))
        step.previousKey(epoch("2025-11-02T07:00:00Z")).assert().isEqualTo(epoch("2025-11-02T06:00:00Z"))
        PreviousStep(hour, 2, null).previousKey(epoch("2025-11-02T07:00:00Z")).assert()
            .isEqualTo(epoch("2025-11-02T05:00:00Z"))
        // A step of a period keeps the local time: 01:30 the day before is in that day's 01:00.
        PreviousStep(hour, 1, AggregationDateUnit.DAY).previousKey(epoch("2025-11-03T06:00:00Z")).assert()
            .isEqualTo(epoch("2025-11-02T05:00:00Z"))
    }

    @Test
    fun `a step from a key a store placed off the core's sequence reaches an earlier bucket and ends`() {
        // Africa/Monrovia, 1972-01-07: keys at :00 where the core's -00:44:30 minutes start at :30 (a store whose
        // offsets are whole minutes). Each step lands on the core's bucket before the key, strictly earlier.
        val minute = AggregationGroup.DateHistogram(at, "minute", AggregationDateUnit.MINUTE, "Africa/Monrovia")
        val step = PreviousStep(minute, 1, null)
        step.previousKey(epoch("1972-01-07T00:44:00Z")).assert().isEqualTo(epoch("1972-01-07T00:43:30Z"))
        step.previousKey(epoch("1972-01-07T00:43:00Z")).assert().isEqualTo(epoch("1972-01-07T00:42:30Z"))
        // Three steps from 00:46: 00:45, the transition's 30-second minute, then 23:59 -00:44:30.
        PreviousStep(minute, 3, null).previousKey(epoch("1972-01-07T00:46:00Z")).assert()
            .isEqualTo(epoch("1972-01-07T00:43:30Z"))
    }

    @Test
    fun `the range a step reads moves with its buckets`() {
        val step = PreviousStep(hour, 1, null)
        // The 03:00 EDT hour of 2025-03-09, and its own half hour: back by one bucket is the 01:00 EST hour.
        val range = AndFilter(
            listOf(
                GreaterThanOrEqualFilter(at, epoch("2025-03-09T07:00:00Z")),
                LessThanFilter(at, epoch("2025-03-09T07:30:00Z")),
            ),
        )
        val shifted = step.shift(range, null) as AndFilter
        (shifted.operands[0] as GreaterThanOrEqualFilter).value.assert().isEqualTo(epoch("2025-03-09T06:00:00Z"))
        (shifted.operands[1] as LessThanFilter).value.assert().isEqualTo(epoch("2025-03-09T06:30:00Z"))
        // ISO text moves alike and keeps its form.
        (step.shift(GreaterThanOrEqualFilter(at, "2025-11-02T06:00:00Z"), null) as GreaterThanOrEqualFilter).value
            .assert().isEqualTo("2025-11-02T05:00:00Z")
    }

    @Test
    fun `a bound in epoch days moves to the first day at or after its moved instant`() {
        val day = AggregationGroup.DateHistogram(at, "day", AggregationDateUnit.DAY, "America/New_York")
        val step = PreviousStep(day, 1, AggregationDateUnit.MONTH)
        val epochDays = Temporal.Epoch(TimeUnit.DAYS)
        // 2026-11-30T00:00:00Z (day 20787) is 2026-11-29 19:00 EST -> minus 1 month is 2026-10-29 19:00 EDT (2026-10-29T23:00:00Z),
        // so >= must ceiling to 2026-10-30T00:00:00Z (day 20756), not floor to 20755.
        val shifted = step.shift(GreaterThanOrEqualFilter(at, 20787L), epochDays) as GreaterThanOrEqualFilter
        shifted.value.assert().isEqualTo(20756L)
        // Equality on a day whose shifted instant is not a whole UTC day cannot be represented and returns null.
        step.shift(EqualFilter(at, 20787L), epochDays).assert().isNull()
        step.shift(NotEqualFilter(at, 20787L), epochDays).assert().isNull()
        step.shift(InFilter(at, listOf(20786L, 20787L)), epochDays).assert().isNull()
        step.shift(NotInFilter(at, listOf(20787L)), epochDays).assert().isNull()
        // A range within the one day is that equality; a longer one, or one empty as the caller wrote it, moves.
        step.shift(BetweenFilter(at, 20787L, 20787L), epochDays).assert().isNull()
        step.shift(BetweenFilter(at, 20786L, 20787L), epochDays).assert().isEqualTo(BetweenFilter(at, 20755L, 20755L))
        step.shift(BetweenFilter(at, 20787L, 20786L), epochDays).assert().isEqualTo(BetweenFilter(at, 20756L, 20754L))
        // A step that crosses no transition lands on a whole day, and an equality moves with it.
        step.shift(EqualFilter(at, 20680L), epochDays).assert().isEqualTo(EqualFilter(at, 20649L))
    }

    @Test
    fun `a count is in a moved range exactly when its instant is, in every unit`() {
        // Bounds on both sides of the transitions of 2026, and of Monrovia's of 1972 (-00:44:30 to 0).
        val zones = mapOf(
            "America/New_York" to listOf("2026-03-08T12:00:00Z", "2026-11-30T00:00:00Z", "2026-08-22T00:00:00Z"),
            "Africa/Monrovia" to listOf("1972-01-07T12:00:00Z", "1972-02-01T00:00:00Z"),
        )
        for ((zone, moments) in zones) for (unit in TimeUnit.entries) for (moment in moments) {
            val epoch = Temporal.Epoch(unit)
            val step = PreviousStep(
                AggregationGroup.DateHistogram(at, "day", AggregationDateUnit.DAY, zone),
                1,
                AggregationDateUnit.MONTH,
            )
            for (bound in checkNotNull(epoch.epochOf(Instant.parse(moment))).let { it - 1..it + 1 }) {
                val moved = checkNotNull(epoch.instantOf(bound)).atZone(ZoneId.of(zone)).toLocalDateTime()
                    .minusMonths(1).atZone(ZoneId.of(zone)).toInstant()
                val counts = checkNotNull(epoch.epochOf(moved)).let { it - 2..it + 2 }
                fun compare(filter: FieldPredicate, value: (FieldPredicate) -> Any?, holds: (Int) -> Boolean) {
                    val end = value(step.shift(filter, epoch) as FieldPredicate) as Long
                    counts.filter { holds(it.compareTo(end)) }.assert().describedAs("$filter in $unit, $zone")
                        .isEqualTo(counts.filter { holds(checkNotNull(epoch.instantOf(it)).compareTo(moved)) })
                }
                compare(GreaterThanOrEqualFilter(at, bound), { (it as GreaterThanOrEqualFilter).value }) { it >= 0 }
                compare(GreaterThanFilter(at, bound), { (it as GreaterThanFilter).value }) { it > 0 }
                compare(LessThanFilter(at, bound), { (it as LessThanFilter).value }) { it < 0 }
                compare(LessThanOrEqualFilter(at, bound), { (it as LessThanOrEqualFilter).value }) { it <= 0 }
                val equal = step.shift(EqualFilter(at, bound), epoch) as EqualFilter?
                (equal?.value as Long?)?.let(epoch::instantOf).assert().describedAs("eq $bound in $unit, $zone")
                    .isEqualTo(moved.takeIf { instant -> counts.any { epoch.instantOf(it) == instant } })
            }
        }
    }

    @Test
    fun `an hourly PREVIOUS reads the earlier hour across both transitions`(): Unit = runBlocking {
        val spring = previous(listOf("2025-03-09T06:30:00Z" to 10, "2025-03-09T07:30:00Z" to 20))
        spring.getValue(epoch("2025-03-09T07:00:00Z")).assert().isEqualTo(10.0)
        val fall = previous(listOf("2025-11-02T05:30:00Z" to 10, "2025-11-02T06:30:00Z" to 20))
        fall.getValue(epoch("2025-11-02T06:00:00Z")).assert().isEqualTo(10.0)
    }

    /** Each hour's PREVIOUS amount, by bucket key, over records of [amounts] at their instants. */
    private suspend fun previous(amounts: List<Pair<String, Int>>): Map<Long, Double?> {
        val storage = InMemoryDatasetStorage()
        val rows = amounts.mapIndexed { index, (instant, amount) ->
            WowJson.mapper.createObjectNode().put("id", "r$index").put("tenant", "t")
                .put("at", epoch(instant)).put("amount", amount) as ObjectNode
        }
        val dataset = QueryDataset.of(DatasetName.of("dst", "previous")) {
            tenant("tenant")
            identity("id")
            storage(storage.put("previous", rows))
            field("id") { types(QueryValueType.STRING) }
            field("tenant") { types(QueryValueType.STRING) }
            field("at") {
                types(QueryValueType.INTEGER)
                temporalEpoch()
            }
            field("amount") { types(QueryValueType.INTEGER) }
        }
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val schema = catalog.schema(QueryModelRef.Dataset(dataset.name))
        val query = AggregationQuery(
            groupBy = listOf(hour),
            metrics = listOf(
                AggregationMetric.Numeric(
                    AggregationFunction.SUM,
                    AggregationExpression.Field(QueryField("amount")),
                    "amount",
                ),
                AggregationMetric.Derived("previous", DerivedExpression.Previous("amount", "hour")),
            ),
            sort = listOf(Sort(QueryField("hour"), Sort.Direction.ASC)),
        )
        val backend = checkNotNull(storage.binding(dataset)).backend
        return backend.aggregate(QueryAdmission.Trusted.aggregate(query, schema)).toList().associate { row ->
            row.path("hour").longValue() to row.path("previous").takeUnless { it.isNull }?.doubleValue()
        }
    }
}
