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

package me.ahoo.wow.query.resolve

import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RelativeTimeFilter
import me.ahoo.wow.api.query.fields
import me.ahoo.wow.api.query.inputExpression
import me.ahoo.wow.query.aggregation.PreviousStep
import me.ahoo.wow.query.aggregation.conditions
import me.ahoo.wow.query.aggregation.requireSupported
import me.ahoo.wow.query.aggregation.withFilter
import me.ahoo.wow.query.filter.requiredCapability
import me.ahoo.wow.query.filter.withPredicateField
import me.ahoo.wow.query.resolve.QueryResolver.At
import me.ahoo.wow.query.resolve.QueryResolver.Companion.ROOT
import me.ahoo.wow.query.resolve.QueryResolver.Scope
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryCardinality
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.firstLastOrderBy
import me.ahoo.wow.query.schema.requireValid
import me.ahoo.wow.query.schema.temporal
import me.ahoo.wow.query.spec.spec
import java.time.Instant

/**
 * Admission steps 5 and 6 for an [AggregationQuery]: its elements, groups and metrics, resolved through [resolver],
 * whose field binding, filters and expressions they share with every other query kind. `QueryAdmission` builds one
 * per aggregation query, with that query's resolver and [now], the moment it resolves relative time against.
 */
internal class AggregationResolution(private val resolver: QueryResolver, private val now: Instant) {
    fun aggregate(query: AggregationQuery): AggregationQuery {
        // What the storage cannot run at all is rejected first; the field records then assume it can.
        requireSupported(query, resolver.schema.storage)
        val filter = resolver.rootFilter(query.filter, aggregation = true)
        var scope = ROOT
        // What each element's expansion keeps besides its own filter: the events an inner element or a group reads.
        val guards = ArrayList<MutableList<FilterExpression>>()
        val containers = ArrayList<QueryField<*>>()
        val elements = query.elements.mapIndexed { index, element ->
            val reference = resolver.reference(element.path, scope, QueryCapability.ELEMENT_SCOPE)
            requireValid(!reference.definition.purelyProtected) {
                QueryViolation.ProtectedAggregation(reference.logical)
            }
            val path = resolver.register(reference, scope)
            // An expansion below a body array expands only the events that declare it.
            resolver.declaredBodies(scope)?.guard(listOf(path))?.let { guards[index - 1] += it }
            scope = resolver.elementScope(reference, path)
            containers += reference.logical
            guards += ArrayList<FilterExpression>()
            AggregationElement(
                path,
                resolver.storedEvents(resolver.filter(element.filter, At(scope, aggregation = true)), scope),
            )
        }
        val inner = scope
        // A ROOT group reads its field on the record the elements belong to (AggregationGroup.scope).
        val groupBy = query.groupBy.map { group(it, if (it.scope == AggregationGroupScope.ROOT) ROOT else inner) }
        // A group over a body path groups only the events that declare it: the others hold no key, not the null one.
        resolver.declaredBodies(inner)?.let { bodies ->
            groupBy.filter { it.scope != AggregationGroupScope.ROOT }
                .mapNotNull { bodies.guard(it.reads()) }
                .let(guards.last()::addAll)
        }
        val aggregation = query.copy(
            filter = filter,
            elements = elements.mapIndexed { index, element ->
                if (guards[index].isEmpty()) {
                    element
                } else {
                    AggregationElement(
                        element.path,
                        QueryResolver.normalizer.simplifyAnd(listOf(element.filter) + guards[index]),
                    )
                }
            },
            groupBy = groupBy,
            metrics = query.metrics.map { metric(it, inner) },
        )
        val steps = PreviousStep.of(aggregation)
        steps.map { resolver.fields.getValue(it.field) }.distinctBy { it.logicalField }.forEach { along ->
            keepWindows(query.filter, resolver.clientFilter, along, ROOT)
            query.metrics.zip(aggregation.metrics).forEach { (asked, own) ->
                keepWindows(asked.filter, own.filter, along, inner)
            }
        }
        requireShiftable(aggregation, steps, containers)
        return aggregation
    }

    /**
     * Keeps with each bound on the date group's field [along] in [resolved], what [asked] resolved to in [scope], the
     * window of the relative-time filter it was lowered from ([ResolvedField.window]): a PREVIOUS step moves the window,
     * whose moments the bound rounded to the field's unit no longer tells.
     *
     * Resolution keeps the order of the conditions, so the equal ones of the two pair up in it. Where it dropped some of
     * them, beside a constant, the pairs are not known, and the bounds stay as if the caller had written them.
     */
    private fun keepWindows(asked: FilterExpression, resolved: FilterExpression, along: ResolvedField, scope: Scope) {
        val field = along.logicalField
        val expected = asked.leaves().filterIsInstance<FieldPredicate>().flatMap { boundsOf(it, along, scope) }
        if (expected.all { it.window == null }) return
        val found = resolved.leaves().filterIsInstance<FieldPredicate>()
            .filter { resolver.fields[it.field]?.logicalField == field }
            .groupBy { it.withPredicateField(field) }
        expected.groupBy { it.condition }.forEach { (condition, bounds) ->
            val own = found[condition].orEmpty()
            if (own.size == bounds.size) {
                own.zip(
                    bounds
                ).forEach { (node, bound) -> keepWindow(node.field, bound.window) }
            }
        }
    }

    private fun keepWindow(node: QueryField<*>, window: TimeWindow?) {
        if (window != null) resolver.fields[node] = resolver.fields.getValue(node).bounding(window)
    }

    /** A [condition] resolution makes of a caller's, on the field's absolute name, and the [window] it bounds, if any. */
    private class Bound(val condition: FilterExpression, val window: TimeWindow?)

    /** What [predicate], named in [scope], asks of the field [along]; nothing when it is on another field. */
    private fun boundsOf(predicate: FieldPredicate, along: ResolvedField, scope: Scope): List<Bound> {
        val field = along.logicalField
        val reference = resolver.reference(predicate.field, scope, predicate.requiredCapability())
        val temporal = along.temporal
        if (reference.logical != field || temporal == null) return emptyList()
        if (predicate !is RelativeTimeFilter) return listOf(Bound(predicate.withPredicateField(field), null))
        val window = TimeWindow.of(predicate, now)
        return window.on(field, temporal, reference.effective.arrayValued).leaves().map { Bound(it, window) }
    }

    /**
     * Checks that each PREVIOUS step of [query], of its [steps], reads its earlier period: the steps move the range of the
     * root filter and of the filters of the metrics they read, and nothing else, so no filter of an element, whose array
     * is of [containers], conditions the date group's field.
     */
    private fun requireShiftable(
        query: AggregationQuery,
        steps: List<PreviousStep>,
        containers: List<QueryField<*>>,
    ) {
        val windowOf = { bound: QueryField<*> -> resolver.fields.getValue(bound).window }
        steps.forEach { step ->
            val resolved = resolver.fields.getValue(step.field)
            val field = resolved.logicalField
            val inElement = query.elements.zip(containers).any { (element, container) ->
                field.relativeTo(container)?.let(element.filter::conditions) == true
            }
            val movable = !inElement &&
                step.shift(resolver.clientFilter, resolved.temporal, field, windowOf) != null &&
                step.shiftMetrics(query, resolved.temporal, windowOf, resolver.clientFilter) != null
            requireValid(movable) {
                QueryViolation.PreviousUnshiftable(field)
            }
        }
    }

    private fun group(group: AggregationGroup, scope: Scope): AggregationGroup {
        group.inputExpression?.let { input ->
            val resolved = resolver.expression(input, scope)
            return when (group) {
                is AggregationGroup.Terms -> group.copy(expression = resolved)
                is AggregationGroup.Histogram -> group.copy(expression = resolved)
                is AggregationGroup.DateHistogram, is AggregationGroup.DatePart -> error("No expression input.")
            }
        }
        val reference = resolver.aggregated(checkNotNull(group.field), scope, group.spec.capability)
        when (group) {
            is AggregationGroup.Terms -> if (group.missingKey != null) {
                requireValid(
                    reference.effective.missingKey
                ) { QueryViolation.MissingKeyRequiresString(reference.logical) }
            }
            is AggregationGroup.Histogram -> Unit
            // The field's record lists the groups it admits; a date group also needs instants.
            is AggregationGroup.DateHistogram, is AggregationGroup.DatePart -> requireValid(
                group.spec in reference.effective.groups
            ) { QueryViolation.TemporalAggregationUnsupported(reference.logical) }
        }
        val field = resolver.register(reference, scope)
        return when (group) {
            is AggregationGroup.Terms -> group.copy(field = field)
            is AggregationGroup.Histogram -> group.copy(field = field)
            is AggregationGroup.DateHistogram -> group.copy(field = field)
            is AggregationGroup.DatePart -> group.copy(field = field)
        }
    }

    /**
     * A metric: its filter first, then its inputs; in the `events` scope, its filter widens event names to their stored
     * names (aliases) and holds body paths to the events that declare them ([DeclaredBodies]).
     */
    private fun metric(metric: AggregationMetric, scope: Scope): AggregationMetric {
        val resolved = inputs(metric, scope)
        val bodies = resolver.declaredBodies(scope) ?: return resolved
        val own = if (resolved.filter === MatchAllFilter) {
            resolved.filter
        } else {
            bodies.filter(resolver.storedNames(resolved.filter))
        }
        val filter = bodies.guard(resolved.reads())?.let { QueryResolver.normalizer.simplifyAnd(listOf(own, it)) } ?: own
        return if (filter === resolved.filter) resolved else resolved.withFilter(filter)
    }

    private fun inputs(metric: AggregationMetric, scope: Scope): AggregationMetric {
        val filter = if (metric.filter === MatchAllFilter) {
            metric.filter
        } else {
            resolver.filter(metric.filter, At(scope, metric = true))
        }
        return when (metric) {
            is AggregationMetric.Count -> metric.copy(filter = filter)
            is AggregationMetric.AnyValue -> {
                val reference = resolver.aggregated(metric.field, scope, metric.spec.fieldCapabilities)
                requireValid(metric.spec in reference.effective.metrics) { QueryViolation.AnyRequiresSingleValue }
                metric.copy(field = resolver.register(reference, scope), filter = filter)
            }
            is AggregationMetric.Numeric -> metric.copy(
                expression = resolver.expression(metric.expression, scope),
                filter = filter
            )
            is AggregationMetric.Percentile ->
                metric.copy(expression = resolver.expression(metric.expression, scope), filter = filter)
            is AggregationMetric.DistinctCount -> metric.copy(
                expression = when (val expression = metric.expression) {
                    is AggregationExpression.Field -> AggregationExpression.Field(
                        resolver.register(
                            resolver.aggregated(expression.field, scope, metric.spec.fieldCapabilities),
                            scope,
                        ),
                    )
                    else -> resolver.expression(expression, scope)
                },
                filter = filter,
            )
            is AggregationMetric.First -> {
                val (field, orderBy) = edge(metric, scope)
                metric.copy(field = field, orderBy = orderBy, filter = filter)
            }
            is AggregationMetric.Last -> {
                val (field, orderBy) = edge(metric, scope)
                metric.copy(field = field, orderBy = orderBy, filter = filter)
            }
            is AggregationMetric.Derived -> metric
        }
    }

    /** The fields this resolved group reads its keys from. */
    private fun AggregationGroup.reads(): List<QueryField<*>> =
        inputExpression?.fields ?: listOfNotNull(field)

    /** The fields this resolved metric reads its values from (an edge's order among them). */
    private fun AggregationMetric.reads(): List<QueryField<*>> = when (this) {
        is AggregationMetric.Count, is AggregationMetric.Derived -> emptyList()
        is AggregationMetric.AnyValue -> listOf(field)
        is AggregationMetric.Numeric -> expression.fields
        is AggregationMetric.Percentile -> expression.fields
        is AggregationMetric.DistinctCount -> expression.fields
        is AggregationMetric.Edge -> listOfNotNull(field, orderBy)
    }

    /** FIRST / LAST read one single value and order by one single sortable value, neither of them protected. */
    private fun edge(metric: AggregationMetric.Edge, scope: Scope): Pair<QueryField<*>, QueryField<*>> {
        val spec = metric.spec
        val value = resolver.aggregated(metric.field, scope, spec.fieldCapabilities)
        requireValid(spec in value.effective.metrics) { QueryViolation.FirstLastRequiresSingleValue(value.logical) }
        val orderBy = resolver.aggregated(
            resolver.schema.firstLastOrderBy(metric, scope.logical),
            scope,
            checkNotNull(spec.orderCapability)
        )
        requireValid(orderBy.effective.cardinality == QueryCardinality.SINGLE) {
            QueryViolation.FirstLastRequiresSingleValue(orderBy.logical)
        }
        return resolver.register(value, scope) to resolver.register(orderBy, scope)
    }
}
