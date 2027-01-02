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

package me.ahoo.wow.elasticsearch.query.aggregation

import co.elastic.clients.elasticsearch._types.Script
import co.elastic.clients.elasticsearch._types.ScriptLanguage
import co.elastic.clients.elasticsearch._types.aggregations.ScriptedMetricAggregation
import co.elastic.clients.elasticsearch._types.mapping.Property
import co.elastic.clients.elasticsearch._types.mapping.RuntimeField
import co.elastic.clients.elasticsearch._types.mapping.RuntimeFieldType
import co.elastic.clients.json.JsonData
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.schema.Temporal

internal fun AggregationMetric.Derived.toDerivedPlan(
    expression: DerivedExpression,
    prior: Map<String, ElasticsearchAggregationMetric>,
    derivedRefIndexes: MutableMap<String, Int>,
): ElasticsearchAggregationMetric.Derived {
    val bucketsPath = linkedMapOf<String, String>()
    val source = "def value = ${expression.toScript(prior, derivedRefIndexes, bucketsPath)}; " +
        "value == null || !Double.isFinite(value) ? null : value + 0.0"
    return ElasticsearchAggregationMetric.Derived(
        alias,
        bucketsPath,
        Script.of { it.source { s -> s.scriptString(source) } },
    )
}

/**
 * Serializes a derived expression to its bucket_script Painless body while registering the
 * referenced sibling aggregations in [bucketsPath]. A [DerivedExpression.MetricRef] contributes
 * a `vN` value entry and — for metrics whose empty-set semantics differ from a missing value —
 * an additional `cN` value-count entry the script guards on.
 *
 * Guards use a NaN sentinel instead of null: Painless throws on null arithmetic operands, and an
 * empty-set sum is a value (0.0), not a gap, so the count guard must stay in double arithmetic
 * (`Double.NaN`). Every reference is cast `(double)` — Painless has no `as` cast operator, and
 * plain `_count` paths arrive as Longs (Long/Long division is integer division). Division relies
 * on IEEE semantics (x / 0.0 → ±Infinity) instead of an explicit zero guard, and the final
 * `!Double.isFinite` wrap unifies NaN and ±Infinity to null.
 */
private fun DerivedExpression.toScript(
    prior: Map<String, ElasticsearchAggregationMetric>,
    derivedRefIndexes: MutableMap<String, Int>,
    bucketsPath: MutableMap<String, String>,
): String = when (this) {
    is DerivedExpression.MetricRef -> {
        val target = prior.getValue(metric)
        val (valuePath, countPath) = target.referencePaths()
        val index = derivedRefIndexes.getOrPut(metric) { derivedRefIndexes.size }
        bucketsPath["v$index"] = valuePath
        if (countPath == null) {
            "((double) params.v$index)"
        } else {
            bucketsPath["c$index"] = countPath
            // empty-set guard: zero count -> NaN sentinel (null would throw in Painless arithmetic)
            "(((double) params.c$index) == 0.0 ? Double.NaN : ((double) params.v$index))"
        }
    }

    is DerivedExpression.Constant -> value.toString()

    is DerivedExpression.Binary -> {
        val leftScript = left.toScript(prior, derivedRefIndexes, bucketsPath)
        val rightScript = right.toScript(prior, derivedRefIndexes, bucketsPath)
        // all-double operands follow IEEE: x / 0.0 -> ±Infinity, unified to null by the final wrap
        "(${painlessBinary(leftScript, operator, rightScript)})"
    }

    is DerivedExpression.Window -> error("Windows are computed by the core and never sent to storage.")
}

/**
 * Resolves (valuePath, countPath?) of a referenced metric plan; a non-null countPath means the
 * script needs the empty-set guard. Filtered wrapper names are based on the referenced metric's
 * own alias: [metricFilterAggregationName] with that alias. Metrics under that wrapper are
 * referenced with the `>` separator — buckets_path resolves `a.b` against sibling aggregation
 * *names* (a dot would look for a sibling literally named `a.b`), while `a>b` descends into the
 * single-bucket wrapper [a]. Filtered Counts keep the filter aggregation named [alias] itself,
 * so their doc_count is `alias._count`.
 */
private fun ElasticsearchAggregationMetric.referencePaths(): Pair<String, String?> {
    val scope = if (filter == null) "" else "${metricFilterAggregationName(alias)}>"
    val name = metricAggregationName(alias)
    return when (this) {
        is ElasticsearchAggregationMetric.Count ->
            // unfiltered: the bucket's own doc_count; filtered: the doc_count of its internal filter aggregation
            (if (filter == null) "_count" else "${metricFilterAggregationName(alias)}._count") to null

        // every function answers one `value`, STDDEV and VARIANCE that of their scripted metric
        is ElasticsearchAggregationMetric.Numeric -> "$scope$name.value" to "$scope$valueCountAlias.value"
        is ElasticsearchAggregationMetric.Percentile -> "$scope$name[$percentile]" to "$scope$valueCountAlias.value"
        is ElasticsearchAggregationMetric.DistinctCount -> "$scope$name.value" to null // cardinality is never null (may be 0)
        is ElasticsearchAggregationMetric.Derived -> "$name.value" to null // prior bucket_script output; null -> gap -> skip
        is ElasticsearchAggregationMetric.Any -> error("Derived metric cannot reference ANY metric [$alias].")
        is ElasticsearchAggregationMetric.Edge -> error(
            "Derived metric cannot reference FIRST or LAST metric [$alias]."
        )
    }
}

/**
 * The population variance of this metric's field, or its standard deviation, from a running mean: each shard adds its
 * values up by Welford's method, and the shards' answers combine by Chan's. `extended_stats` subtracts one sum of
 * squares from another, and for values far from zero only the rounding of both is left: 1000000001 to 1000000005 have a
 * variance of 2, where the squares they add up to are 1024 apart from one double to the next.
 *
 * It answers a number whatever it was given, 0 for no value at all: a `null` fails the bucket script that reads it, and
 * the value count beside it says that there was none. A spread past the double range is not finite, and refused as every
 * metric's is.
 */
internal fun ElasticsearchAggregationMetric.Numeric.spread(): ScriptedMetricAggregation {
    val value = if (unsigned) UNSIGNED_VALUE else SIGNED_VALUE
    val variance = "count == 0L ? 0.0 : squares / count"
    val answer = if (function == AggregationFunction.STDDEV) "Math.sqrt($variance)" else variance
    return ScriptedMetricAggregation.of { metric ->
        metric.params("field", JsonData.of(field))
            .initScript(painless(SPREAD_INIT))
            .mapScript(painless(SPREAD_MAP.replace(VALUE_OF_ENTRY, value)))
            .combineScript(painless("return state;"))
            .reduceScript(painless("$SPREAD_REDUCE\nreturn $answer;"))
    }
}

private fun painless(source: String): Script = Script.of { script ->
    script.lang(ScriptLanguage.Painless).source { it.scriptString(source) }
}

private const val SPREAD_INIT = "state.count = 0L; state.mean = 0.0; state.squares = 0.0;"

/** Where [SPREAD_MAP] reads the double of an entry, a number's doc value. */
private const val VALUE_OF_ENTRY = "VALUE_OF_ENTRY"

/**
 * An `unsigned_long`'s doc value is the signed long of its bits: convert values >= 2^63 to the nearest binary64
 * without double rounding by shifting right one bit with a sticky LSB before widening and multiplying by 2.0.
 */
private fun unsignedLongToDouble(bits: String): String =
    "$bits < 0L ? (double) (($bits >>> 1) | ($bits & 1L)) * 2.0 : (double) $bits"

private val UNSIGNED_VALUE =
    "long bits = entry.longValue(); double number = ${unsignedLongToDouble("bits")};"

private const val SIGNED_VALUE = "double number = entry.doubleValue();"

/** Each value the document has, as `extended_stats` reads them: none of an unmapped field, or of one it lacks. */
private const val SPREAD_MAP = """if (doc.containsKey(params.field)) {
    def entries = doc[params.field];
    for (int i = 0; i < entries.size(); i++) {
        Number entry = (Number) entries.get(i);
        $VALUE_OF_ENTRY
        long count = (long) state.count + 1L;
        double before = number - (double) state.mean;
        double mean = (double) state.mean + before / count;
        state.count = count;
        state.mean = mean;
        state.squares = (double) state.squares + before * (number - mean);
    }
}"""

/** A shard that collected no bucket of the metric answers `null`, and one without a value a count of 0. */
private const val SPREAD_REDUCE = """long count = 0L;
double mean = 0.0;
double squares = 0.0;
for (def shard : states) {
    if (shard != null && (long) shard.count > 0L) {
        long added = (long) shard.count;
        if (count == 0L) {
            mean = (double) shard.mean;
            squares = (double) shard.squares;
        } else {
            double between = (double) shard.mean - mean;
            double share = (double) added / (double) (count + added);
            mean += between * share;
            squares += (double) shard.squares + between * between * (double) count * share;
        }
        count += added;
    }
}"""

internal class RuntimeExpressionCompiler(private val admitted: AdmittedQuery<*>) {
    private val source = StringBuilder()
    private val params = linkedMapOf<String, JsonData>()
    private var nextId = 0

    /**
     * A script query that matches the documents whose [ExpressionFilter.expression] has a value comparing to
     * [ExpressionFilter.value] as [ExpressionFilter.comparison] asks; a document without a value never matches.
     */
    fun compileCondition(filter: ExpressionFilter): Script {
        val result = append(filter.expression)
        params["__value"] = JsonData.of(filter.value)
        val operator = when (filter.comparison) {
            ComparisonOperator.EQ -> "=="
            ComparisonOperator.NE -> "!="
            ComparisonOperator.GT -> ">"
            ComparisonOperator.GTE -> ">="
            ComparisonOperator.LT -> "<"
            ComparisonOperator.LTE -> "<="
        }
        source.append(
            "return $result != null && $result.doubleValue() $operator ((Number)params.__value).doubleValue();",
        )
        return Script.of { script ->
            script.lang(ScriptLanguage.Painless)
                .source { it.scriptString(source.toString()) }
                .params(params)
        }
    }

    fun compile(expression: AggregationExpression): RuntimeField {
        val result = append(expression)
        // Adding 0.0 canonicalizes IEEE-754 -0.0 to +0.0 so Elasticsearch terms, histogram, and cardinality
        // aggregations (which hash double bits) do not split -0.0 and +0.0 into separate buckets or distinct values.
        source.append("if ($result != null) { emit($result.doubleValue() + 0.0); }")
        return RuntimeField.of { runtime ->
            runtime.type(RuntimeFieldType.Double)
                .script(
                    Script.of { script ->
                        script.lang(ScriptLanguage.Painless)
                            .source { it.scriptString(source.toString()) }
                            .params(params)
                    },
                )
        }
    }

    private fun append(expression: AggregationExpression): String = when (expression) {
        is AggregationExpression.Field -> appendField(expression.field)
        is AggregationExpression.Constant -> appendConstant(expression.value)
        is AggregationExpression.Binary -> appendBinary(expression)
        is AggregationExpression.DateDiff -> appendDateDiff(expression)
    }

    /** `to − from` in the unit, from each field's single value in its own temporal encoding. */
    private fun appendDateDiff(dateDiff: AggregationExpression.DateDiff): String {
        val from = appendInstant(dateDiff.from)
        val to = appendInstant(dateDiff.to)
        val id = nextId++
        val value = "v$id"
        val parameter = "u$id"
        params[parameter] = JsonData.of(dateDiff.unit.millis)
        source.append("def $value=null;")
        source.append("if ($from != null && $to != null) {")
        source.append("$value=($to.doubleValue() - $from.doubleValue()) / ((Number)params.$parameter).doubleValue();")
        source.append("}")
        return value
    }

    /**
     * The epoch milliseconds of [field]'s single value, or `null`. An epoch decodes as the date groups decode it
     * ([epochMillisScript]), and as MongoDB does: floored to whole milliseconds, and `null` when it is fractional
     * or overflows.
     */
    private fun appendInstant(field: QueryField<*>): String {
        val resolved = admitted.field(field)
        val id = nextId++
        val value = "v$id"
        val fieldVariable = "f$id"
        val parameter = "f$id"
        params[parameter] = JsonData.of(admitted.physicalPath(field))
        source.append("def $value=null;")
        source.append("String $fieldVariable=params.$parameter;")
        source.append("if(doc.containsKey($fieldVariable)&&doc[$fieldVariable].size() == 1){")
        when (val temporal = resolved.temporal) {
            Temporal.Date -> source.append("$value=(double)doc[$fieldVariable].value.toInstant().toEpochMilli();")
            is Temporal.Epoch -> {
                val (multiplier, divisor) = temporal.timeUnit.epochFactors
                params["m$id"] = JsonData.of(multiplier)
                params["d$id"] = JsonData.of(divisor)
                source.append(
                    epochMillisScript(
                        onMillis = "$value=(double)epochMillis;",
                        field = fieldVariable,
                        multiplier = "params.m$id",
                        divisor = "params.d$id",
                    ),
                )
            }
            is Temporal.Formatted, null -> resolved.noInstantEncoding()
        }
        source.append("}")
        return value
    }

    private fun appendField(field: QueryField<*>): String {
        val id = nextId++
        val value = "v$id"
        val fieldVariable = "f$id"
        val raw = "r$id"
        val candidate = "c$id"
        val parameter = "f$id"
        val unsigned = admitted.isUnsignedLong(field)
        params[parameter] = JsonData.of(admitted.physicalPath(field))
        source.append("def $value=null;")
        source.append("String $fieldVariable=params.$parameter;")
        source.append("if(doc.containsKey($fieldVariable)&&doc[$fieldVariable].size() == 1){")
        if (unsigned) {
            // Elasticsearch runtime_mappings expose unsigned_long doc values as a List without the `.value` shortcut.
            source.append("def $raw=doc[$fieldVariable].get(0);")
            source.append("if ($raw instanceof Number) {")
            source.append("long b$id=((Number)$raw).longValue();")
            source.append("double $candidate=${unsignedLongToDouble("b$id")};")
            source.append("if(Double.isFinite($candidate)){$value=$candidate;}")
            source.append("}")
        } else {
            source.append("def $raw=doc[$fieldVariable].value;")
            source.append("if ($raw instanceof Number) {")
            source.append("double $candidate=((Number)$raw).doubleValue();")
            source.append("if(Double.isFinite($candidate)){$value=$candidate;}")
            source.append("}")
        }
        source.append("}")
        return value
    }

    private fun appendConstant(constant: Double): String {
        val id = nextId++
        val value = "v$id"
        val parameter = "n$id"
        params[parameter] = JsonData.of(constant)
        source.append("def $value=((Number)params.$parameter).doubleValue();")
        return value
    }

    private fun appendBinary(binary: AggregationExpression.Binary): String {
        val left = append(binary.left)
        val right = append(binary.right)
        val id = nextId++
        val value = "v$id"
        val candidate = "c$id"
        val divisionGuard = if (binary.operator == AggregationExpressionOperator.DIVIDE) {
            " && $right.doubleValue() != 0.0"
        } else {
            ""
        }
        source.append("def $value=null;")
        source.append("if ($left != null && $right != null$divisionGuard) {")
        source.append(
            "double $candidate=${painlessBinary("$left.doubleValue()", binary.operator, "$right.doubleValue()")};",
        )
        source.append("if(Double.isFinite($candidate)){$value=$candidate;}")
        source.append("}")
        return value
    }
}

/**
 * `left operator right` over two double operands, the one arithmetic both script forms share: a derived
 * bucket_script carries a missing operand as the NaN sentinel, a runtime script guards `null` before it.
 */
private fun painlessBinary(left: String, operator: AggregationExpressionOperator, right: String): String {
    val symbol = when (operator) {
        AggregationExpressionOperator.ADD -> "+"
        AggregationExpressionOperator.SUBTRACT -> "-"
        AggregationExpressionOperator.MULTIPLY -> "*"
        AggregationExpressionOperator.DIVIDE -> "/"
    }
    return "$left $symbol $right"
}

internal fun AdmittedQuery<*>.isUnsignedLong(field: QueryField<*>): Boolean =
    field(field).storageTypes?.any { it.value == Property.Kind.UnsignedLong.jsonValue() } == true

/**
 * Emits every finite numeric doc value of [physicalPath] canonicalized with `+ 0.0` so IEEE-754 `-0.0` and `+0.0`
 * share one bucket and distinct value across `terms`, `composite`, `histogram`, and `cardinality` aggregations.
 */
internal fun canonicalFloatRuntimeField(physicalPath: String): RuntimeField = RuntimeField.of { runtime ->
    runtime.type(RuntimeFieldType.Double)
        .script(
            Script.of { script ->
                script.lang(ScriptLanguage.Painless)
                    .source { it.scriptString(CANONICAL_FLOAT_SCRIPT) }
                    .params(mapOf("field" to JsonData.of(physicalPath)))
            },
        )
}

private const val CANONICAL_FLOAT_SCRIPT = """String field = params.field;
if (doc.containsKey(field) && doc[field].size() == 1) {
    double value = ((Number) doc[field].value).doubleValue();
    if (Double.isFinite(value)) { emit(value + 0.0); }
}"""
