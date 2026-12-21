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

import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsEmptyStringFilter
import me.ahoo.wow.api.query.IsNotEmptyStringFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RelativeTimeFilter
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.backend.withUniqueSort
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetQueryModelProfile
import me.ahoo.wow.query.filter.predicateField
import me.ahoo.wow.query.filter.requiredCapability
import me.ahoo.wow.query.filter.withPredicateField
import me.ahoo.wow.query.schema.BuiltInQueryModelProfile
import me.ahoo.wow.query.schema.EventsQueryModelProfile
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldCapabilities
import me.ahoo.wow.query.schema.QueryFieldSchema
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.absoluteLogicalField
import me.ahoo.wow.query.schema.accepts
import me.ahoo.wow.query.schema.requireSorts
import me.ahoo.wow.query.schema.requireValid
import me.ahoo.wow.query.schema.systemField
import me.ahoo.wow.query.schema.temporal
import me.ahoo.wow.query.spec.ValueRule
import me.ahoo.wow.query.spec.spec
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.IdentityHashMap

/**
 * Admission steps 5 and 6 in one traversal: every field reference of a query is canonicalized
 * (an alias replaced by its canonical field), looked up once, checked against the capability table and the value
 * rules, normalized with the value it resolved to (relative time encoded as the field stores time, derived operators
 * lowered, logical nodes simplified), and registered as a fresh node with its [ResolvedField].
 *
 * Every rejection is a [QueryViolation] naming the absolute logical field. Fresh instances make node identity unique
 * by construction, so the registration is keyed by identity: two equal conditions in different element scopes, or
 * one [QueryField] a caller reused, become distinct keys.
 *
 * Conditions in [trustedFilters] were appended by admission itself (caller scope, route selection, policies and model
 * default). Resolved separately from the client's filter so post-admission transforms rewrite only the client's part,
 * they skip the gates that protect a field from callers: a policy may compare a field callers cannot.
 *
 * One resolver serves one admitted query; [now] is the moment every relative time of it resolves against.
 */
internal class QueryResolver(
    internal val schema: QueryModelSchema,
    private val now: Instant,
    private val trustedFilters: Collection<FilterExpression> = emptyList(),
) {
    val fields = IdentityHashMap<Any, ResolvedField>()
    var clientFilter: FilterExpression = MatchAllFilter
        private set
    var trustedFilter: FilterExpression = MatchAllFilter
        private set

    /** An element scope: its canonical logical container, its physical container and the ancestors it requires. */
    internal class Scope(val logical: QueryField<*>?, val physical: QueryField<*>?, val ancestors: List<QueryField<*>>?)

    /**
     * Where a filter node sits: its scope, whether admission appended it, whether it is a metric filter, and whether
     * it belongs to an aggregation (root, element, or metric filter).
     */
    internal class At(
        val scope: Scope,
        val trusted: Boolean = false,
        val metric: Boolean = false,
        val aggregation: Boolean = metric,
    )

    /** A field reference looked up once: its canonical name as written, and the model's record of it. */
    internal class Reference(
        val name: QueryField<*>,
        val logical: QueryField<*>,
        val definition: QueryFieldSchema,
        val capability: QueryCapability,
    ) {
        /** The field's compiled capabilities, which every value rule below reads. */
        val effective: QueryFieldCapabilities
            get() = definition.effective
    }

    fun single(query: SingleQuery): SingleQuery =
        SingleQuery(rootFilter(query.filter), projection(query.projection), sort(query.sort, cursor = false))

    fun list(query: ListQuery): ListQuery {
        val filter = rootFilter(query.filter)
        val list = ListQuery(filter, projection(query.projection), sort(query.sort, cursor = false), query.limit)
        requireValid(query.limit != null || schema.storage.paging.unboundedStream != SupportMode.NONE) {
            QueryViolation.StorageUnsupported("listing without a limit")
        }
        return list
    }

    fun paged(query: PagedQuery): PagedQuery {
        val paged = PagedQuery(
            rootFilter(query.filter),
            projection(query.projection),
            sort(query.sort, cursor = false),
            query.pagination,
            query.total,
        )
        schema.storage.paging.maxOffsetWindow?.let { max ->
            val window = query.pagination.index.toLong() * query.pagination.size
            requireValid(window <= max) {
                QueryViolation.SizeOutOfRange("Storage", "page window", window, null, max.toLong(), PAGINATION)
            }
        }
        return paged
    }

    /**
     * A cursor query of pages of [size], its sort completed by the fields of [uniqueKey] as tie-breakers
     * ([withUniqueSort]).
     */
    fun cursor(query: CursorQuery, uniqueKey: List<QueryField<*>>, size: Int): CursorQuery {
        val effectiveSort = query.sort.withUniqueSort(uniqueKey)
        requireCursorSort(effectiveSort)
        val filter = rootFilter(query.filter)
        val projection = projection(query.projection)
        val cursor = CursorQuery(filter, projection, sort(effectiveSort, cursor = true), size, query.cursor)
        requireValid(schema.storage.paging.keyset != SupportMode.NONE) {
            QueryViolation.StorageUnsupported("cursor queries")
        }
        return cursor
    }

    /** Resolves the client's [client] filter and [trustedFilters] apart, then returns their simplified conjunction. */
    internal fun rootFilter(client: FilterExpression, aggregation: Boolean = false): FilterExpression {
        clientFilter = filter(client, At(ROOT, aggregation = aggregation))
        trustedFilter = normalizer.simplifyAnd(
            trustedFilters.map { filter(it, At(ROOT, trusted = true, aggregation = aggregation)) },
        )
        return normalizer.simplifyAnd(listOf(clientFilter, trustedFilter))
    }

    fun filter(expression: FilterExpression): FilterExpression = filter(expression, At(ROOT))

    /** A count, its filter resolved, counting at most [limit] matches (`null`: exactly). */
    fun count(query: CountQuery, limit: Int?): CountQuery = CountQuery(rootFilter(query.filter), limit)

    /** The canonical form of [field], which is relative to [scope]'s canonical container. */
    private fun canonical(field: QueryField<*>, scope: Scope): QueryField<*> =
        if (!schema.hasAliases) field else schema.definition.canonical(field, scope.logical)

    /**
     * Looks [field] up once: canonical, known, granting the first of [capabilities] it has, and in its declared
     * element scope.
     */
    internal fun reference(field: QueryField<*>, scope: Scope, vararg capabilities: QueryCapability): Reference =
        reference(field, scope, capabilities.asList())

    private fun reference(field: QueryField<*>, scope: Scope, capabilities: List<QueryCapability>): Reference {
        val name = canonical(field, scope)
        val logical = absoluteLogicalField(name, scope.logical)
        val definition = schema.field(logical) ?: throw QueryViolation.UnknownField(logical).rejection()
        val capability = capabilities.firstOrNull { definition.binding(it) != null }
            ?: throw QueryViolation.UnsupportedCapability(logical, capabilities.toSet()).rejection()
        requireValid(definition.elementAncestors != null && definition.elementAncestors == scope.ancestors) {
            QueryViolation.ElementScopeRequired(logical)
        }
        return Reference(name, logical, definition, capability)
    }

    /** A fresh instance of [reference]'s name, registered with its physical binding for [capability]. */
    internal fun register(
        reference: Reference,
        scope: Scope,
        capability: QueryCapability = reference.capability,
    ): QueryField<*> = QueryField(reference.name.path).also { fields[it] = bind(reference, scope, capability) }

    private fun bind(reference: Reference, scope: Scope, capability: QueryCapability): ResolvedField {
        val physical = reference.definition.binding(capability)?.physicalField
            ?: throw QueryViolation.UnsupportedCapability(reference.logical, setOf(capability)).rejection()
        requireValid(scope.physical == null || physical.relativeTo(scope.physical) != null) {
            QueryViolation.ElementScopeRequired(reference.logical)
        }
        return ResolvedField(reference.logical, reference.definition, scope.physical, capability, physical)
    }

    internal fun elementScope(container: Reference, path: QueryField<*>): Scope = Scope(
        container.logical,
        checkNotNull(fields[path]).physicalField,
        container.definition.elementAncestors?.plus(container.logical),
    )

    /** A field whose raw value is compared; callers may not compare a protected field, admission itself may. */
    private fun compared(reference: Reference, at: At): Reference = reference.also {
        val allowed = if (at.aggregation) it.definition.aggregationFilterable else it.definition.comparable
        requireValid(at.trusted || allowed) { QueryViolation.ProtectedComparison(it.logical) }
    }

    /** A field whose values are aggregated; a protected field never is. */
    internal fun aggregated(field: QueryField<*>, scope: Scope, capabilities: List<QueryCapability>): Reference =
        reference(field, scope, capabilities).also {
            requireValid(!it.effective.protected) { QueryViolation.ProtectedAggregation(it.logical) }
        }

    internal fun aggregated(field: QueryField<*>, scope: Scope, capability: QueryCapability): Reference =
        aggregated(field, scope, listOf(capability))

    /** A field whose instants are aggregated (date groups, date differences): it must store a date or an epoch. */
    private fun instants(reference: Reference): Reference = reference.also {
        requireValid(it.effective.instant) { QueryViolation.TemporalAggregationUnsupported(it.logical) }
    }

    @Suppress("CyclomaticComplexMethod")
    internal fun filter(expression: FilterExpression, at: At): FilterExpression = when (expression) {
        MatchAllFilter, MatchNoneFilter -> expression
        is AndFilter -> normalizer.simplifyAnd(expression.operands.map { filter(it, at) })
        is OrFilter -> normalizer.simplifyOr(expression.operands.map { filter(it, at) })
        is NorFilter -> normalizer.simplifyNor(expression.operands.map { filter(it, at) })
        is IdFilter -> system(expression.copy(), expression, at)
        is IdsFilter -> system(expression.copy(), expression, at)
        is AggregateIdFilter -> system(expression.copy(), expression, at)
        is AggregateIdsFilter -> system(expression.copy(), expression, at)
        is TenantIdFilter -> schema.profile?.fixedTenantId?.let { tenant ->
            if (expression.value == tenant) MatchAllFilter else MatchNoneFilter
        } ?: system(expression.copy(), expression, at)
        is OwnerIdFilter -> system(expression.copy(), expression, at)
        is SpaceIdFilter -> system(expression.copy(), expression, at)
        is DeletionFilter -> system(expression.copy(), expression, at)
        is SearchFilter -> search(expression, at)
        is ExpressionFilter -> expression.copy(
            expression = expression(expression.expression, at.scope, at.trusted, scalarOnly = at.metric),
        )
        is ElementMatchFilter -> elementMatch(expression, at)
        is EqualFilter, is NotEqualFilter, is GreaterThanFilter, is GreaterThanOrEqualFilter, is LessThanFilter,
        is LessThanOrEqualFilter, is ContainsFilter, is StartsWithFilter, is EndsWithFilter, is InFilter,
        is NotInFilter, is BetweenFilter, is ContainsAllFilter, is IsEmptyFilter, is IsEmptyStringFilter,
        is IsNotEmptyStringFilter, is IsNullFilter, is IsNotNullFilter, is ExistsFilter, is NotExistsFilter,
        is RelativeTimeFilter,
        -> predicate(expression, at)
    }

    /** A system-field filter (ID, TENANT_ID, DELETION, ...), compared as a predicate is: keyed by its fresh node. */
    private fun system(fresh: FilterExpression, original: FilterExpression, at: At): FilterExpression {
        val field = schema.systemField(checkNotNull(original.spec.systemField))
        val reference = compared(reference(field, at.scope, original.requiredCapability()), at)
        requireValid(systemValues(original).none { it.hasUnpairedSurrogate() }) {
            QueryViolation.ValueMismatch(reference.logical)
        }
        fields[fresh] = bind(reference, at.scope, reference.capability)
        return fresh
    }

    private fun search(expression: SearchFilter, at: At): FilterExpression {
        val capability = expression.requiredCapability()
        if (expression.fields.isEmpty()) {
            val incomparable = if (at.aggregation) schema.hasAggregationIncomparableFields else schema.hasIncomparableFields
            requireValid(schema.supports(capability) && !incomparable) {
                QueryViolation.ModelSearchUnsupported
            }
        }
        val fields = expression.fields.mapTo(LinkedHashSet()) {
            register(compared(reference(it, at.scope, capability), at), at.scope)
        }
        requireValid(!at.metric) { QueryViolation.MetricFilterSearch }
        return expression.copy(fields = fields)
    }

    private fun elementMatch(expression: ElementMatchFilter, at: At): FilterExpression {
        if (expression.field == DatasetAccess.FIELD || DatasetAccess.aliasOf(expression.field) != null) {
            return datasetAccess(expression, at)
        }
        val reference = reference(expression.field, at.scope, expression.requiredCapability())
        requireValid(!at.metric) { QueryViolation.MetricFilterElementMatch }
        val container = register(reference, at.scope)
        val inner = At(elementScope(reference, container), at.trusted, at.metric, at.aggregation)
        val predicate = filter(expression.predicate, inner)
        if (predicate === MatchAllFilter || predicate === MatchNoneFilter) compared(reference, at)
        return ElementMatchFilter(container, storedEvents(predicate, inner.scope))
    }

    /**
     * A dataset's access restriction ([DatasetAccess]): only admission appends it, at the root of a query of a dataset
     * bound to an aggregate (`@access`) or with the governed source it names (`@access.<alias>`), and only a storage
     * that declares it ([me.ahoo.wow.query.schema.StorageSupport]'s `datasetAccess` and `datasetSources`) reads it; any
     * other is an unknown field, so a caller never names `@access`. Its predicate
     * compares the access record's attributes, not the dataset's fields: it is checked to be in the restriction's
     * vocabulary and passed on as the policy compiled it.
     */
    private fun datasetAccess(expression: ElementMatchFilter, at: At): FilterExpression {
        val dataset = (schema.profile as? DatasetQueryModelProfile)?.dataset
        val alias = DatasetAccess.aliasOf(expression.field)
        val recognized = if (alias == null) {
            dataset?.scope?.access != null
        } else {
            dataset?.scope?.accessSources?.any { it.alias == alias } == true
        }
        requireValid(at.trusted && !at.metric && at.scope === ROOT && recognized) {
            QueryViolation.UnknownField(expression.field)
        }
        val (support, what) = if (alias == null) {
            schema.storage.datasetAccess to "the access attributes of a dataset's aggregate"
        } else {
            schema.storage.datasetSources to "the access attributes of a dataset's governed sources"
        }
        requireValid(support != SupportMode.NONE) { QueryViolation.StorageUnsupported(what) }
        return ElementMatchFilter(expression.field, DatasetAccess.requireComparisons(expression.predicate))
    }

    /**
     * [predicate], resolved in [scope], as the events model's log stores the events when [scope] is its `events`
     * array ([EventsQueryModelProfile]): a condition on an event's name also matches the names the event is stored
     * under (its aliases), a condition on its body reads only the events that declare the path, at a revision this
     * node knows ([DeclaredBodies]), and an event of a retired name never matches, since a record never shows
     * one. Any other scope keeps [predicate].
     */
    internal fun storedEvents(predicate: FilterExpression, scope: Scope): FilterExpression {
        val bodies = declaredBodies(scope) ?: return predicate
        val profile = schema.profile as EventsQueryModelProfile
        val named = bodies.filter(storedNames(predicate, profile))
        if (profile.retired.isEmpty()) return named
        val name = reference(profile.nameField, scope, QueryCapability.EXACT_MATCH)
        val retired = NotInFilter(register(name, scope), profile.retired.toList())
        return normalizer.simplifyAnd(listOf(named, retired))
    }

    /** [filter], in the `events` element scope, with each event-name comparison widened to its stored names. */
    internal fun storedNames(filter: FilterExpression): FilterExpression =
        storedNames(filter, schema.profile as EventsQueryModelProfile)

    /** The rule of the `events` model's body paths in [scope] ([DeclaredBodies]); `null` in any other scope or model. */
    internal fun declaredBodies(scope: Scope): DeclaredBodies? {
        val bodies = schema.eventBodies ?: return null
        if (scope.logical != bodies.events) return null
        return DeclaredBodies(this, bodies, scope)
    }

    /** [filter] with each equality of an event's name widened to the names the event is stored under. */
    @Suppress("CyclomaticComplexMethod") // One branch per logical node and per name comparison.
    private fun storedNames(filter: FilterExpression, profile: EventsQueryModelProfile): FilterExpression {
        if (filter is AndFilter) return AndFilter(filter.operands.map { storedNames(it, profile) })
        if (filter is OrFilter) return OrFilter(filter.operands.map { storedNames(it, profile) })
        if (filter is NorFilter) return NorFilter(filter.operands.map { storedNames(it, profile) })
        val field = (filter as? FieldPredicate)?.field?.takeIf { isEventName(it, profile) } ?: return filter
        fun names(values: List<Any?>): List<Any?> = storedNameValues(values, profile)
        return when (filter) {
            is EqualFilter -> names(listOf(filter.value)).let { if (it.size > 1) InFilter(field, it) else filter }
            is NotEqualFilter -> names(listOf(filter.value)).let { if (it.size > 1) NotInFilter(field, it) else filter }
            is InFilter -> InFilter(field, names(filter.values))
            is NotInFilter -> NotInFilter(field, names(filter.values))
            else -> filter
        }
    }

    /** Whether [field], a resolved reference, is the name of an event of [profile]'s `events`. */
    private fun isEventName(field: QueryField<*>, profile: EventsQueryModelProfile): Boolean =
        fields[field]?.logicalField?.relativeTo(profile.eventsField) == profile.nameField

    /** Each event name of [values] as the names it is stored under; any other value kept. */
    private fun storedNameValues(values: List<Any?>, profile: EventsQueryModelProfile): List<Any?> =
        values.flatMap { value ->
            val name = value as? String ?: value.jsonValueOrNull()?.takeIf { it.isString }?.stringValue()
            name?.let { profile.storedNamesOf(it).toList() } ?: listOf(value)
        }.distinct()

    /** A predicate on one field: checked by its value rule, then lowered with the resolved value and registered. */
    private fun predicate(expression: FilterExpression, at: At): FilterExpression {
        val reference = compared(
            reference(checkNotNull(expression.predicateField()), at.scope, expression.requiredCapability()),
            at,
        )
        requireWellFormedText(expression, reference.logical)
        val rule = expression.spec.valueRule
        var temporal: Temporal? = null
        when (rule) {
            ValueRule.NONE -> Unit
            // Equality with null asks for presence instead and carries no domain value.
            ValueRule.DOMAIN -> domainValues(expression)?.let { values(reference, it, rule) }
            ValueRule.COLLECTION_DOMAIN -> {
                requireValid(reference.effective.collection) { QueryViolation.NotCollection(reference.logical) }
                values(reference, checkNotNull(domainValues(expression)), rule)
            }
            ValueRule.COLLECTION -> requireValid(reference.effective.satisfies(rule)) {
                QueryViolation.NotCollection(reference.logical)
            }
            ValueRule.SINGLE_STRING -> requireValid(reference.effective.satisfies(rule)) {
                QueryViolation.NotSingleString(reference.logical)
            }
            ValueRule.TEMPORAL ->
                temporal = (expression as RelativeTimeFilter).temporal(reference.effective.temporal, reference.logical)
            ValueRule.ELEMENT_SCOPE -> error("ELEMENT_MATCH is resolved as an element scope.")
        }
        if (at.metric) {
            requireValid(
                reference.effective.inMetricFilter
            ) { QueryViolation.MetricFilterArrayField(reference.logical) }
        }
        builtInField(expression, reference, at.scope)?.let { return it }
        val date = reference.effective.temporal == Temporal.Date
        val named = expression.withPredicateField(reference.name)
        // A metric's own filter compares a date at its millisecond as the query's does (#10166).
        val lowered = normalizer.lower(named, now, temporal, reference.logical, date)
        // Each operand reaches a backend as an instant every backend reads, whatever form it was sent in (#10151).
        return registered(lowered, reference, at.scope)
    }

    /**
     * `EXISTS` true and `NOT_EXISTS` false of a field every built-in model's record holds
     * ([BuiltInQueryModelProfile.systemDeclaration]: a snapshot's or event stream's owner, space, operators and access
     * among them), null where the record has none, as the reference reads it (#7587, #8033): a store that leaves a null
     * out (MongoDB), indexes none for it (Elasticsearch) or keeps it in a nullable column (PostgreSQL) would answer
     * whether it has a value, which `IS_NULL` and `IS_NOT_NULL` ask. `null` for any other predicate, model or field, a
     * path below one included (`access.region`), so the field is still checked, and refused, as any other first.
     */
    private fun builtInField(expression: FilterExpression, reference: Reference, scope: Scope): FilterExpression? {
        if (expression !is ExistsFilter && expression !is NotExistsFilter) return null
        if (scope.logical != null) return null
        val profile = schema.profile as? BuiltInQueryModelProfile ?: return null
        if (reference.logical !in profile.systemDeclaration.fields) return null
        return if (expression is ExistsFilter) MatchAllFilter else MatchNoneFilter
    }

    /** Registers each predicate [lowered] consists of, for the capability that predicate itself requires. */
    private fun registered(lowered: FilterExpression, reference: Reference, scope: Scope): FilterExpression {
        lowered.mapLogical { registered(it, reference, scope) }?.let { return it }
        val field = register(reference, scope, lowered.requiredCapability())
        when (lowered) {
            is EqualFilter -> requireScalarEquality(lowered.value, reference)
            is NotEqualFilter -> requireScalarEquality(lowered.value, reference)
            else -> Unit
        }
        return lowered.withPredicateField(field)
    }

    /** An equality operand must be a scalar when the storage cannot compare whole arrays. */
    private fun requireScalarEquality(value: Any?, reference: Reference) {
        if (schema.storage.arrayEquality != SupportMode.NONE) return
        requireValid(value.jsonValueOrNull()?.isArray != true) { QueryViolation.ArrayEquality(reference.logical) }
    }

    /** The values checked against the field's domain; `null` when equality asks for presence instead. */
    private fun domainValues(expression: FilterExpression): Iterable<Any?>? = when (expression) {
        is EqualFilter -> equalityValues(expression.value)
        is NotEqualFilter -> equalityValues(expression.value)
        is InFilter -> expression.values
        is NotInFilter -> expression.values
        is ContainsAllFilter -> expression.values
        is GreaterThanFilter -> listOf(expression.value)
        is GreaterThanOrEqualFilter -> listOf(expression.value)
        is LessThanFilter -> listOf(expression.value)
        is LessThanOrEqualFilter -> listOf(expression.value)
        is BetweenFilter -> listOf(expression.lowerBound, expression.upperBound)
        MatchAllFilter, MatchNoneFilter, is AndFilter, is OrFilter, is NorFilter, is IdFilter, is IdsFilter,
        is AggregateIdFilter, is AggregateIdsFilter, is TenantIdFilter, is OwnerIdFilter, is SpaceIdFilter,
        is DeletionFilter, is SearchFilter, is ExpressionFilter, is ElementMatchFilter, is ContainsFilter,
        is StartsWithFilter, is EndsWithFilter, is IsEmptyFilter, is IsEmptyStringFilter, is IsNotEmptyStringFilter,
        is IsNullFilter, is IsNotNullFilter, is ExistsFilter, is NotExistsFilter, is RelativeTimeFilter,
        -> error("Filter [${expression.operator}] carries no domain values.")
    }

    /**
     * Refuses a text operand of [expression] holding an unpaired surrogate (a `"\ud800"` of a JSON body), as [system]
     * refuses one of a system field's (an id, an owner, a space): no store holds one, since every one keeps text as
     * UTF-8, and a store's driver writes it as `?` (PostgreSQL's, ClickHouse's),
     * which a pattern reads as a quantifier and a comparison as a character the operand never held. The value matches
     * no text of [field], so it is the request's to mend, `wow.query.invalid` with a value mismatch, on every store.
     */
    private fun requireWellFormedText(expression: FilterExpression, field: QueryField<*>) {
        val texts = when (expression) {
            is ContainsFilter -> listOf(expression.value)
            is StartsWithFilter -> listOf(expression.value)
            is EndsWithFilter -> listOf(expression.value)
            else -> when (expression.spec.valueRule) {
                ValueRule.DOMAIN, ValueRule.COLLECTION_DOMAIN -> domainValues(expression) ?: emptyList()
                else -> emptyList()
            }
        }
        requireValid(texts.none(::holdsUnpairedSurrogate)) { QueryViolation.ValueMismatch(field) }
    }

    /** The texts a system-field filter compares its column with, which [requireWellFormedText] reads for a field's. */
    private fun systemValues(filter: FilterExpression): List<String> = when (filter) {
        is IdFilter -> listOf(filter.value)
        is IdsFilter -> filter.values
        is AggregateIdFilter -> listOf(filter.value)
        is AggregateIdsFilter -> filter.values
        is TenantIdFilter -> listOf(filter.value)
        is OwnerIdFilter -> listOf(filter.value)
        is SpaceIdFilter -> listOf(filter.value)
        else -> emptyList()
    }

    private fun holdsUnpairedSurrogate(value: Any?): Boolean = when (value) {
        is String -> value.hasUnpairedSurrogate()
        is JsonNode -> when {
            value.isString -> value.stringValue().hasUnpairedSurrogate()
            value.isContainer -> value.values().any(::holdsUnpairedSurrogate)
            else -> false
        }
        else -> false
    }

    private fun String.hasUnpairedSurrogate(): Boolean {
        var index = 0
        while (index < length) {
            val char = this[index]
            when {
                Character.isHighSurrogate(char) && index + 1 < length && Character.isLowSurrogate(this[index + 1]) ->
                    index += 2
                Character.isSurrogate(char) -> return true
                else -> index++
            }
        }
        return false
    }

    private fun equalityValues(value: Any?): Iterable<Any?>? {
        if (value.isNullValue) return null
        val canonical = value.jsonValueOrNull() ?: return listOf(value)
        return if (canonical.isArray) canonical else listOf(canonical)
    }

    /**
     * The request's values must fall within the field's declared domain, checked per request, and the field must
     * offer a scalar domain to compare them with ([rule], as the descriptor lists the operator): an object-valued
     * field has none, whatever runtime value an in-process caller passes.
     */
    private fun values(reference: Reference, values: Iterable<Any?>, rule: ValueRule) {
        requireValid(
            reference.effective.satisfies(rule) && reference.definition.value.accepts(values) &&
                DateOperands.accepts(reference.effective.temporal, values)
        ) { QueryViolation.ValueMismatch(reference.logical) }
        values.forEach { it.requireStoredDigits(reference.logical) }
    }

    private fun projection(projection: Projection): Projection {
        requireValid(projection.include.isNotEmpty() || schema.fullProjectionAvailable) {
            QueryViolation.IncompleteProjection
        }
        // A repeated entry, as written or by another name of the same field, asks nothing more: kept once, so no
        // backend copies a record's subtree once per repetition (#7074).
        val resolved = if (projection.include.isEmpty() && projection.exclude.isEmpty()) {
            projection
        } else {
            Projection(projection.include.map(::projected).distinct(), projection.exclude.map(::projected).distinct())
        }
        schema.profile?.validateProjection(resolved)
        return resolved
    }

    private fun projected(field: QueryField<*>): QueryField<*> {
        val canonical = canonical(field, ROOT)
        val definition = schema.field(canonical)
        val physical = definition?.projectionField
            ?: throw QueryViolation.NotProjectable(canonical).rejection()
        return QueryField(canonical.path).also {
            fields[it] = ResolvedField(canonical, definition, null, null, physical)
        }
    }

    /**
     * Every sort: at most [Sort.MAX_FIELDS] fields, each sortable by its caller, no two independent
     * arrays when the storage cannot sort by both, and no two fields bound to one physical field. A cursor's sort
     * passed [requireCursorSort] first.
     */
    private fun sort(sort: List<Sort>, cursor: Boolean): List<Sort> {
        requireValid(sort.size <= Sort.MAX_FIELDS) {
            QueryViolation.SortTooMany(Sort.MAX_FIELDS)
        }
        val capability = if (cursor) QueryCapability.CURSOR_SORT else QueryCapability.SORT
        val resolved = sort.map {
            val reference = reference(it.field, ROOT, capability)
            if (cursor) {
                requireValid(reference.effective.cursorSortable) { QueryViolation.CursorNotAllowed(reference.logical) }
            } else {
                compared(reference, At(ROOT))
            }
            schema.storage.requireSorts(reference.definition.value, reference.logical)
            Sort(register(reference, ROOT), it.direction)
        }
        val references = resolved.map { checkNotNull(fields[it.field]) }
        if (schema.storage.parallelArraySort == SupportMode.NONE) {
            requireNoParallelArrays(references)
        }
        references.groupBy { it.physicalField }.values.firstOrNull { it.size > 1 }?.let { duplicates ->
            throw QueryViolation.DuplicateSortField(duplicates.last().logicalField).rejection()
        }
        return resolved
    }

    /**
     * A cursor's effective sort (its tie-breaker appended) names no field twice and fits
     * [Sort.MAX_FIELDS], checked before anything is resolved and rejected with the cursor's own codes.
     */
    private fun requireCursorSort(sort: List<Sort>) {
        sort.groupingBy { canonical(it.field, ROOT) }.eachCount().entries.firstOrNull { it.value > 1 }
            ?.let { (duplicate) -> throw QueryViolation.CursorSortDuplicate(duplicate).rejection() }
        requireValid(sort.size <= Sort.MAX_FIELDS) {
            QueryViolation.CursorSortTooMany(Sort.MAX_FIELDS)
        }
    }

    /** Two array-valued sort fields may combine only on one array path, one nested in the other. */
    private fun requireNoParallelArrays(sort: List<ResolvedField>) {
        val arrays = sort.filter { it.definition.effective.arrayValued }
        arrays.forEachIndexed { index, left ->
            arrays.drop(index + 1).firstOrNull { right -> left.physicalField.independentOf(right.physicalField) }
                ?.let { right ->
                    throw QueryViolation.ParallelArraySort(right.logicalField, left.logicalField).rejection()
                }
        }
    }

    private fun QueryField<*>.independentOf(other: QueryField<*>): Boolean =
        this != other && !path.startsWith("${other.path}.") && !other.path.startsWith("$path.")

    /**
     * An aggregation expression: numeric fields and temporal date-difference operands, never protected unless
     * admission appended it ([trusted]); in a metric filter ([scalarOnly]) every field must be scalar.
     */
    internal fun expression(
        expression: AggregationExpression,
        scope: Scope,
        trusted: Boolean = false,
        scalarOnly: Boolean = false,
    ): AggregationExpression {
        fun field(field: QueryField<*>, capability: QueryCapability): QueryField<*> {
            val reference = if (trusted) {
                reference(field, scope, capability)
            } else {
                aggregated(field, scope, capability)
            }
            if (scalarOnly) {
                requireValid(
                    reference.effective.inMetricFilter
                ) { QueryViolation.MetricFilterArrayField(reference.logical) }
            }
            if (capability == QueryCapability.AGGREGATE_TEMPORAL) instants(reference)
            return register(reference, scope)
        }
        return when (expression) {
            is AggregationExpression.Field ->
                AggregationExpression.Field(field(expression.field, QueryCapability.AGGREGATE_NUMERIC))
            is AggregationExpression.Constant -> expression
            is AggregationExpression.Binary -> expression.copy(
                left = expression(expression.left, scope, trusted, scalarOnly),
                right = expression(expression.right, scope, trusted, scalarOnly),
            )
            is AggregationExpression.DateDiff -> expression.copy(
                from = field(expression.from, QueryCapability.AGGREGATE_TEMPORAL),
                to = field(expression.to, QueryCapability.AGGREGATE_TEMPORAL),
            )
        }
    }

    internal companion object {
        val ROOT = Scope(null, null, emptyList())
        val normalizer = FilterNormalizer()

        /** The request part a storage's offset window bounds. */
        const val PAGINATION = "pagination"
    }
}
