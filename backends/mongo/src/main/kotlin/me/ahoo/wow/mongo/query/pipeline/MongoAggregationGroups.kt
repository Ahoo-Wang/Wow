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

package me.ahoo.wow.mongo.query.pipeline

import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.Field
import com.mongodb.client.model.Filters
import com.mongodb.client.model.UnwindOptions
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryCardinality
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import org.bson.Document
import org.bson.conversions.Bson
import org.bson.types.Decimal128
import java.math.BigDecimal
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The `$match` a record must pass to join a group of this kind (`null`: every record joins), and the group's key
 * expression. As the reference semantics say: a record without a value forms the `null` group of a terms or histogram
 * key (or the terms' missing key), a record joins the terms group of each of its values ([termsValues] unwinds them
 * first), a value that is not a number forms the `null` histogram bucket, and a record without an instant joins no
 * date group.
 */
internal fun AggregationGroup.compile(admitted: AdmittedQuery<*>, index: Int): Pair<Bson?, Any> = when (this) {
    is AggregationGroup.Terms -> null to termsKey(admitted, index)
    is AggregationGroup.Histogram ->
        null to (expression?.let { histogramKey(it.toMongoExpression(admitted)) } ?: decimalHistogramKey(admitted))
    is AggregationGroup.DateHistogram -> dateHistogramKey(admitted)
    is AggregationGroup.DatePart -> datePartKey(admitted)
}

/**
 * An expression's bucket, in doubles: `floor(value / interval) * interval`, `null` without a value or when the bucket
 * overflows a double's range (#9387).
 */
private fun AggregationGroup.Histogram.histogramKey(input: Any): Any = finiteDouble(
    Document(
        "\$let",
        Document("vars", Document("value", input)).append(
            "in",
            Document(
                "\$cond",
                listOf(
                    Document("\$isNumber", "\$\$value"),
                    Document(
                        "\$multiply",
                        listOf(Document("\$floor", Document("\$divide", listOf("\$\$value", interval))), interval),
                    ),
                    null,
                ),
            ),
        ),
    ),
)

/**
 * A field's bucket in decimals, as the reference computes it (#7586): `value - ((value mod step) + step) mod step`,
 * exact in Decimal128 for an integer, a decimal or a double alike, with the step the interval's shortest decimal text.
 * A value that is not a number forms the `null` bucket.
 */
private fun AggregationGroup.Histogram.decimalHistogramKey(admitted: AdmittedQuery<*>): Any {
    val step = Decimal128(BigDecimal.valueOf(interval))
    val value = scalarOrSingleton("\$${admitted.path(checkNotNull(field))}")
    val decimal = Document("\$toDecimal", "\$\$value")
    val signed = Document("\$mod", listOf(decimal, step))
    val remainder = Document("\$mod", listOf(Document("\$add", listOf(signed, step)), step))
    return Document(
        "\$let",
        Document("vars", Document("value", value)).append(
            "in",
            Document(
                "\$cond",
                listOf(Document("\$isNumber", "\$\$value"), Document("\$subtract", listOf(decimal, remainder)), null),
            ),
        ),
    )
}

/**
 * Whether this group reads a field that may hold several values per record, so [termsValues] unwinds it before the
 * `$group`: a field of unknown cardinality too, since unwinding a single value keeps it as it is.
 */
internal fun AggregationGroup.multiValued(admitted: AdmittedQuery<*>): Boolean =
    this is AggregationGroup.Terms && expression == null &&
        admitted.field(checkNotNull(field)).cardinality != QueryCardinality.SINGLE

/**
 * The stages that give each record one copy per distinct non-null value of the terms field of group [index], in the
 * reserved field [termsValue]: an array's values, or its single value; a record without one (missing, `null`, an empty
 * array or only `null`s) is kept once without it, so it forms the `null` group.
 */
internal fun AggregationGroup.Terms.termsValues(admitted: AdmittedQuery<*>, index: Int): List<Bson> {
    val value = "\$${admitted.path(checkNotNull(field))}"
    val values = Document(
        "\$cond",
        listOf(
            Document("\$isArray", value),
            Document(
                "\$setUnion",
                listOf(
                    Document(
                        "\$filter",
                        Document("input", value).append("cond", Document("\$ne", listOf("\$\$this", null))),
                    ),
                ),
            ),
            value,
        ),
    )
    return listOf(
        Aggregates.set(Field(termsValue(index), values)),
        Aggregates.unwind("\$${termsValue(index)}", UnwindOptions().preserveNullAndEmptyArrays(true)),
    )
}

/** The reserved field one value of group [index]'s terms field is unwound into. */
internal fun termsValue(index: Int): String = "__wow_terms_$index"

/** A terms key: the expression's value, or the field's value (one of them, unwound), `null` or the missing key without. */
private fun AggregationGroup.Terms.termsKey(admitted: AdmittedQuery<*>, index: Int): Any {
    // An expression's key is its double, a bare field's too, as the reference keys it.
    expression?.let { return it.toMongoExpression(admitted) }
    val value = if (multiValued(admitted)) "\$${termsValue(index)}" else "\$${admitted.path(checkNotNull(field))}"
    // A missing key is a value: `$literal` keeps one starting with `$` from reading a field.
    return Document("\$ifNull", listOf(value, missingKey?.let { Document("\$literal", it) }))
}

/**
 * Date-histogram bucket key expression. For `DAY` and coarser units, MongoDB `$dateTrunc` groups each local calendar
 * period cleanly while resolving an ambiguous repeated DST midnight to its later offset; core aggregation re-keys
 * those buckets to the period's first instant via `DateBuckets` before dense fill and `PREVIOUS` windows run.
 */
private fun AggregationGroup.DateHistogram.dateHistogramKey(admitted: AdmittedQuery<*>): Pair<Bson?, Any> {
    val input = dateInput(admitted)
    val effectiveZone = effectiveTimeZone()
    val zone = mongoTimeZone(effectiveZone)
    val key = if (unit == AggregationDateUnit.HOUR) {
        wallHourTruncation(input, zone, region = ZoneId.of(effectiveZone).normalized() !is ZoneOffset)
    } else {
        val truncation = Document("date", input)
            .append("unit", unit.name.lowercase())
            .append("timezone", zone)
            .apply { if (unit == AggregationDateUnit.WEEK) append("startOfWeek", "Monday") }
        Document("\$dateTrunc", truncation)
    }
    return Filters.expr(Document("\$ne", listOf(input, null))) to Document("\$toLong", key)
}

/** The calendar part of the field's date in the group's time zone; records without a date form no group. */
private fun AggregationGroup.DatePart.datePartKey(admitted: AdmittedQuery<*>): Pair<Bson?, Any> {
    val input = dateInput(admitted)
    val operator = when (part) {
        // ISO weekday (1 = Monday); `$dayOfWeek` would number Sunday 1.
        AggregationDatePart.DAY_OF_WEEK -> "\$isoDayOfWeek"
        AggregationDatePart.DAY_OF_MONTH -> "\$dayOfMonth"
        AggregationDatePart.HOUR_OF_DAY -> "\$hour"
        AggregationDatePart.MONTH_OF_YEAR -> "\$month"
    }
    return Filters.expr(Document("\$ne", listOf(input, null))) to
        Document(operator, Document("date", input).append("timezone", mongoTimeZone(effectiveTimeZone())))
}

/**
 * Truncates [input] onto the LOCAL wall-clock hour grid. MongoDB aligns `$dateTrunc`
 * (unit `hour`) to UTC hour boundaries, so a zone with a sub-hour offset (e.g.
 * Australia/Lord_Howe, +10:30) would key its buckets at local :30 instead of the wall
 * hour — diverging the `DateBuckets` semantics. Subtracting the wall minute-of-hour from
 * minute truncation lands on the local hour for normal whole-minute offsets and preserves
 * both halves of a full-hour fall-back. In a region zone, a partial-hour offset shift or
 * historical sub-minute offset can land mid-hour or in the previous hour, so we check that
 * the subtracted instant keeps the same local hour at `minute = 0, second = 0` and
 * otherwise resolve that local hour start via `$dateFromParts` when it is `<= input`.
 */
private fun wallHourTruncation(input: Any, zone: String, region: Boolean): Document {
    val minuteTrunc = Document("\$dateTrunc", Document("date", input).append("unit", "minute").append("timezone", zone))
    if (!region) {
        return Document(
            "\$dateSubtract",
            Document("startDate", minuteTrunc)
                .append("unit", "minute")
                .append("amount", Document("\$minute", Document("date", input).append("timezone", zone))),
        )
    }
    val parts = Document("\$dateToParts", Document("date", input).append("timezone", zone))
    val candidate = Document(
        "\$dateSubtract",
        Document("startDate", minuteTrunc).append("unit", "minute").append("amount", "\$\$p.minute"),
    )
    val candidateParts = Document("\$dateToParts", Document("date", "\$\$c").append("timezone", zone))
    val sameLocalHour = Document(
        "\$and",
        listOf(
            Document("\$eq", listOf("\$\$cp.hour", "\$\$p.hour")),
            Document("\$eq", listOf("\$\$cp.minute", 0)),
            Document("\$eq", listOf("\$\$cp.second", 0)),
        ),
    )
    // Accept the resolved local hour start only when it is <= input so an off-hour spring-forward gap
    // (e.g. Pacific/Chatham 02:45 -> 03:45) never produces a bucket key after its record.
    val resolvedOrCandidate = letExpr("r", wallHourFromParts(zone)) {
        Document("\$cond", listOf(Document("\$lte", listOf("\$\$r", input)), "\$\$r", "\$\$c"))
    }
    return letExpr("p", parts) {
        letExpr("c", candidate) {
            letExpr("cp", candidateParts) {
                Document("\$cond", listOf(sameLocalHour, "\$\$c", resolvedOrCandidate))
            }
        }
    }
}

private fun letExpr(name: String, value: Any, body: () -> Any): Document =
    Document("\$let", Document("vars", Document(name, value)).append("in", body()))

private fun wallHourFromParts(zone: String): Document = Document(
    "\$dateFromParts",
    Document("year", "\$\$p.year")
        .append("month", "\$\$p.month")
        .append("day", "\$\$p.day")
        .append("hour", "\$\$p.hour")
        .append("minute", 0)
        .append("second", 0)
        .append("millisecond", 0)
        .append("timezone", zone),
)

/** The field of a temporal group as a BSON date, decoded from its declared temporal encoding. */
private fun AggregationGroup.dateInput(admitted: AdmittedQuery<*>): Any = checkNotNull(field).dateInput(admitted)

/**
 * This temporal field as a BSON date, decoded from its epoch; `null` when absent. A snapshot document stores a date
 * string as text ([me.ahoo.wow.mongo.ExactBson]), so the storage facts grant temporal aggregation to epochs alone.
 */
internal fun QueryField<*>.dateInput(admitted: AdmittedQuery<*>): Any {
    val resolved = admitted.field(this)
    return when (val temporal = resolved.temporal) {
        is Temporal.Epoch -> epochDate(admitted.path(this), temporal.timeUnit)
        Temporal.Date, is Temporal.Formatted, null -> throw QueryExecutionException(
            "Admission resolved [${resolved.logicalField}] without an instant encoding."
        )
    }
}

internal fun mongoTimeZone(timeZone: String): String {
    val zone = ZoneId.of(timeZone).normalized()
    if (zone !is ZoneOffset) return timeZone
    if (zone.totalSeconds % 60 != 0) {
        throw QueryViolation.StorageUnsupported("time zone offsets with seconds").rejection()
    }
    return if (zone == ZoneOffset.UTC) "UTC" else zone.id
}
