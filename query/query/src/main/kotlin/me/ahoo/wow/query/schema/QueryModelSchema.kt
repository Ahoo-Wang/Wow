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

package me.ahoo.wow.query.schema

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.descriptor.QueryModelDescriptor
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.mask.DeclaredOnly
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

private val EMPTY_VALUE_BINDINGS = QueryValueBindings()

private val QUERY_STORAGE_TYPE_PATTERN = Regex("[A-Za-z_][A-Za-z0-9_-]*")

/**
 * A storage's own name for a native type, such as a PostgreSQL `jsonb` cast or a MongoDB BSON type ([of]): a letter
 * or `_`, then letters, digits, `_` and `-`.
 */
@WowSpi
class QueryStorageType @InternalWowApi constructor(val value: String) {
    init {
        require(QUERY_STORAGE_TYPE_PATTERN.matches(value)) { "Query storage type is invalid: [$value]." }
    }

    override fun equals(other: Any?): Boolean = this === other || other is QueryStorageType && value == other.value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = "QueryStorageType(value=$value)"

    companion object {
        @JvmStatic
        fun of(value: String): QueryStorageType = QueryStorageType(value)
    }
}

/**
 * Where a logical field is stored for one capability. [physicalScope] is the physical container [physicalField] lies
 * in whose elements storage indexes as separate documents, such as an Elasticsearch `nested` mapping, so a backend
 * addresses the field through it; `null` when there is none.
 *
 * [indexed] is the storage's fact that an index backs the field for this capability (a sort or a cursor read in index
 * order): `true` when the field leads, after the tenant, an index the model declares ([LogicalQuerySchema.indexes]) or
 * one the storage creates of its own, `false` when it leads none, `null` when the storage does not say (Elasticsearch,
 * whose doc values sort every field, and the in-memory reference). A declared index counts whether or not the store
 * holds it yet: `ddl: validate` refuses a start while one is missing, `auto` creates it, and under `none` nothing
 * checks it. It never gates a capability: a storage grants what it can run correctly, indexed or not. The descriptor
 * publishes it, and a budget may treat an unindexed sort as expensive
 * ([me.ahoo.wow.query.admission.QueryBudget.unindexedSortExpensive]).
 */
@InternalWowApi
class QueryFieldBinding(
    val physicalField: QueryField<*>,
    storageTypes: Set<QueryStorageType>?,
    val physicalScope: QueryField<*>? = null,
    val indexed: Boolean? = null,
) {
    val storageTypes: Set<QueryStorageType>? = storageTypes?.let { Collections.unmodifiableSet(LinkedHashSet(it)) }

    init {
        require(this.storageTypes == null || this.storageTypes.isNotEmpty()) { "Known storage types cannot be empty." }
    }

    override fun equals(other: Any?): Boolean = other is QueryFieldBinding &&
        physicalField == other.physicalField && storageTypes == other.storageTypes &&
        physicalScope == other.physicalScope && indexed == other.indexed

    override fun hashCode(): Int =
        31 * (31 * (31 * physicalField.hashCode() + (storageTypes?.hashCode() ?: 0)) + (physicalScope?.hashCode() ?: 0)) +
            (indexed?.hashCode() ?: 0)
}

/**
 * The logical definition of a model: the merged value tree of every source, shared unchanged with every
 * native binding snapshot, with the [sensitivity] policy its masked values are protected under. The core builds it; a
 * storage adapter reads its [values], each logical path template with its value, to report its facts, and its
 * [indexes], the indexes the model declares, each by its logical keys in order (a state's `x-wow-index`, an access
 * attribute's), whether or not the storage holds them yet: a storage that sorts by its indexes alone says a sort is
 * indexed ([QueryFieldBindingTemplate.indexed]) where its field leads one of them, after the tenant, or one of its own.
 */
@WowSpi
class LogicalQuerySchema @InternalWowApi constructor(
    val root: QueryValueSchema,
    val sensitivity: QuerySensitivityPolicy = QuerySensitivityPolicy.DEFAULT,
    val indexes: List<QueryIndexDeclaration> = emptyList(),
) {
    val values: Map<QueryPathTemplate, QueryValueSchema>

    /** Every masked value, by its logical path template. */
    internal val maskedValues: List<Pair<QueryPathTemplate, QueryValueSchema>>
    internal val staticMatches: Map<QueryField<*>, List<QueryValueMatch>>

    /** Each alias and the canonical logical field it names. */
    val aliases: Map<QueryField<*>, QueryField<*>>

    /** The deprecated logical fields. */
    val deprecations: Map<QueryField<*>, QueryDeprecation>

    init {
        root.requireSemanticTypes()
        root.requireTextValues()
        val paths = root.valuePaths()
        val hasUnions = paths.any { it.second.kind == QueryValueKind.UNION }
        maskedValues = paths.filter { it.second.maskRule != null }
        values = Collections.unmodifiableMap(
            linkedMapOf<QueryPathTemplate, QueryValueSchema>().apply {
                paths.forEach { (path, value) -> putIfAbsent(path, value) }
                // A path that a union's alternative removes resolves to nothing, and is no value (#7711).
                if (hasUnions) {
                    val merged = keys.associateWith { mergeQueryValues(root.lookup(it)) }
                    merged.forEach { (path, value) -> if (value == null) remove(path) else put(path, value) }
                }
            },
        )
        staticMatches = buildMap {
            this@LogicalQuerySchema.values.forEach { (path, value) ->
                if (path.keyCount != 0 || path.segments.none { it is QueryPathSegment.Property }) return@forEach
                val field = path.field(emptyList())
                if (containsKey(field)) return@forEach
                val matches = if (hasUnions) {
                    root.lookup(field.toPathTemplate())
                } else {
                    val ancestors = path.segments.mapIndexedNotNull { index, segment ->
                        if (segment == QueryPathSegment.Item) QueryPathTemplate(path.segments.subList(0, index)) else null
                    }
                    listOf(QueryValueMatch(value, emptyList(), ancestors, true, path))
                }
                put(field, matches)
            }
        }
        val named = paths.filter { (_, value) -> value.aliases.isNotEmpty() || value.deprecated != null }
        named.forEach { (path, _) ->
            if (path.keyCount != 0) {
                throw QuerySchemaConflictException("Aliases and deprecation cannot apply under a dynamic key.")
            }
        }
        deprecations = named.mapNotNull { (path, value) -> value.deprecated?.let { path.field(emptyList()) to it } }
            .toMap()
        aliases = buildMap {
            named.forEach { (path, value) ->
                val canonical = path.field(emptyList())
                value.aliases.forEach { alias ->
                    if (alias in staticMatches || putIfAbsent(alias, canonical)?.takeIf { it != canonical } != null) {
                        throw QuerySchemaConflictException(
                            "Query field alias [$alias] of [$canonical] names another field.",
                        )
                    }
                }
            }
        }
    }

    fun value(path: QueryPathTemplate): QueryValueSchema? = values[path] ?: mergeQueryValues(root.lookup(path))

    /** The canonical form of [field], which is relative to [parent] (an absolute canonical field) when given. */
    internal fun canonical(field: QueryField<*>, parent: QueryField<*>?): QueryField<*> {
        if (parent == null) return canonical(field)
        return canonical(parent.append(field)).relativeTo(parent) ?: field
    }

    /**
     * The canonical logical field [field] names: the field itself, or the canonical field of the alias it equals or
     * starts with (`state.oldName.city` → `state.newName.city`).
     */
    fun canonical(field: QueryField<*>): QueryField<*> {
        if (aliases.isEmpty()) return field
        aliases[field]?.let { return it }
        var end = field.path.lastIndexOf('.')
        while (end > 0) {
            val prefix = field.path.substring(0, end)
            aliases[QueryField(prefix)]?.let { return QueryField(it.path + field.path.substring(end)) }
            end = field.path.lastIndexOf('.', end - 1)
        }
        return field
    }
}

/** Published facts only: model values and operation-specific native locations. */
@InternalWowApi
class QueryModelSchema(
    val model: QueryModel,
    capabilities: Set<QueryCapability>,
    val definition: LogicalQuerySchema,
    bindings: Map<QueryPathTemplate, QueryValueBindings>,
    /** Whether native storage can deliver an unrestricted source projection. */
    val fullProjectionAvailable: Boolean = true,
    /**
     * The metric types (`DISTINCT_COUNT`, `PERCENTILE`) the backend estimates rather than computes exactly, published
     * so consumers can label their results.
     */
    approximateMetrics: Set<String> = emptySet(),
    /** How the storage pages and aggregates, as its adapter declares it. */
    val storage: StorageSupport = StorageSupport.NATIVE,
    /** Compiled from [QueryStorageFacts.provisional] facts: the storage does not exist yet. */
    val provisional: Boolean = false,
    /** The record layout of [model]: a built-in model's, a dataset's own, or `null` for another custom model. */
    val profile: QueryModelProfile? = QueryModelProfile.of(model),
    /** Compiled from [QueryStorageFacts.rebuilding] facts: cold-start table missing while the log holds commits. */
    val rebuilding: Boolean = false,
) {
    val approximateMetrics: Set<String> = Collections.unmodifiableSet(LinkedHashSet(approximateMetrics))
    val capabilities: Set<QueryCapability> = Collections.unmodifiableSet(LinkedHashSet(capabilities))
    val root: QueryValueSchema
        get() = definition.root
    val bindings: Map<QueryPathTemplate, QueryValueBindings> = Collections.unmodifiableMap(
        LinkedHashMap<QueryPathTemplate, QueryValueBindings>().apply {
            definition.values.keys.forEach { put(it, bindings[it] ?: EMPTY_VALUE_BINDINGS) }
            putAll(bindings)
        },
    )
    private val bindingIndex = QueryBindingIndex(this.bindings)
    private val dynamicFields = ConcurrentHashMap<QueryField<*>, QueryFieldSchema>()
    private val descriptors = ConcurrentHashMap<DescriptorKey, QueryModelDescriptor>()

    /** Which events declare each path of their bodies, for an `events` model ([EventBodyDeclarations]); else `null`. */
    internal val eventBodies: EventBodyDeclarations? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        (profile as? EventsQueryModelProfile)?.let { EventBodyDeclarations.of(root, it) }
    }

    private val staticFields: Map<QueryField<*>, QueryFieldSchema?> = definition.staticMatches.mapValues { (field, matches) ->
        resolveField(field, matches)
    }

    /**
     * The fields a `SEARCH` may name, by path, grouped by the element they live in (`null` for the record): those the
     * storage binds a full-text capability, comparable. An element's field is searched only inside `ELEMENT_MATCH` on
     * its element. The descriptor lists each group as its `search.fields`.
     */
    internal val searchFields: Map<String?, List<QueryFieldSchema>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        this.bindings.filterValues {
            FULL_TEXT.any(it.bindings::containsKey)
        }.keys.filter { it.keyCount == 0 && it.segments.isNotEmpty() }.map { it.logicalPath() }.distinct().sorted()
            .mapNotNull { path -> field(QueryField(path)) }
            .filter { it.comparable && it.elementAncestors != null && FULL_TEXT.any(it.bindings::containsKey) }
            .groupBy { it.elementAncestors?.lastOrNull()?.path }
    }

    /** The record's fields a `SEARCH` may name ([searchFields] outside every element): `record.search.fields`. */
    internal val recordSearchFields: List<QueryFieldSchema>
        get() = searchFields[null].orEmpty()

    internal val maskedValues = definition.maskedValues
    internal val hasMaskedFields: Boolean = maskedValues.isNotEmpty()

    /**
     * Whether some field's raw value must not be compared: a masked value its sensitivity keeps from a comparison, or
     * a write-only one, which a model removes by its name ([QueryValueSchema.removedNames], #7711). Model-wide search
     * then cannot be admitted: it matches the fields the store's own search covers, which no field of the model names
     * (MongoDB's text index, whatever fields its operator indexed, a stored write-only value among them; Elasticsearch's
     * search of the record's prose fields).
     */
    val hasIncomparableFields: Boolean = maskedValues.any {
        !definition.sensitivity.comparable(it.second.maskRule?.level)
    } || definition.root.removesAny()

    /**
     * Whether some field's raw value must not be compared inside an aggregation filter (root, element, or metric):
     * a masked value its sensitivity keeps from aggregation filtering, or a write-only one.
     */
    internal val hasAggregationIncomparableFields: Boolean = maskedValues.any {
        !definition.sensitivity.aggregationFilterable(it.second.maskRule?.level)
    } || definition.root.removesAny()

    /** Where each protected value is stored, projected and returned; read by every field's [QueryFieldSchema.protection]. */
    internal val protectedSources = QueryProtectedSources(this)

    /** How responses are masked, or `null` when the model masks nothing. */
    internal val maskDefinition = QueryMaskDefinition.create(this)

    /**
     * The walk that answers only what the model's schema describes of a response ([DeclaredOnly]), a read's and a
     * writer's alike (#7827): its write-only properties removed, every property of a closed object it does not declare,
     * and every value below its payload ([QueryModelProfile.payloadField]) of another JSON kind than it admits. `null`
     * when no value of it can hold what it leaves out. A model that masks no response through its schema (the `events`
     * model masks each event's body by its own event's schema) only removes. Compiled on first use, for the masker of
     * every mask ([maskDefinition]); [revealedDeclaredOnly] is the one of a query that reveals `DISPLAY` values.
     */
    internal val declaredOnly: DeclaredOnly? by lazy(LazyThreadSafetyMode.PUBLICATION) { declaredOnly(false) }

    /** [declaredOnly] for the masker of a query that reveals `DISPLAY` values ([revealedMaskDefinition]). */
    internal val revealedDeclaredOnly: DeclaredOnly? by lazy(LazyThreadSafetyMode.PUBLICATION) { declaredOnly(true) }

    /** What [declaredOnly] and [revealedDeclaredOnly] tell of, each path once between them. */
    private val told = DeclaredOnly.Told()

    private fun declaredOnly(revealsDisplay: Boolean): DeclaredOnly? = DeclaredOnly.of(
        root,
        prunes = profile?.masksResponses == true,
        payload = profile?.payloadField?.path,
        revealsDisplay = revealsDisplay,
        told = told,
    )

    /**
     * How the responses of a query that reveals `DISPLAY` values are masked ([QueryCaller.revealsDisplay][me.ahoo.wow.
     * query.QueryCaller.revealsDisplay]), or `null` when the model masks nothing else: compiled on the first such query.
     */
    internal val revealedMaskDefinition: QueryMaskDefinition? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        QueryMaskDefinition.create(this, revealsDisplay = true)
    }

    /** The logical paths of the masked fields a query that reveals `DISPLAY` values returns raw, in declaration order. */
    val displayFields: List<String> by lazy {
        maskedValues.filter { it.second.maskRule!!.level == SensitivityLevel.DISPLAY }
            .map { it.first.logicalPath() }.distinct()
    }

    /** The logical paths of the masked fields (`{key}` for a map key), in declaration order. */
    val maskedFields: List<String> by lazy { maskedValues.map { it.first.logicalPath() }.distinct() }

    init {
        require(APPROXIMABLE_METRICS.containsAll(approximateMetrics)) {
            "Only $APPROXIMABLE_METRICS can be approximate: $approximateMetrics."
        }
        // A removal below a union is undecided: refused where the model is compiled, before any value of it is
        // answered (#7711).
        DeclaredOnly.requireDecided(definition.root)
        bindings.forEach { (path, native) ->
            require(definition.value(path) != null) { "Native binding has no logical value: [${path.segments}]." }
            val keyCount = path.keyCount
            native.bindings.values.forEach { requireNativeKeyCount(it.physicalPath, keyCount) }
            native.projectionPath?.let { requireNativeKeyCount(it, keyCount) }
            native.responsePath?.let { requireNativeKeyCount(it, keyCount) }
        }
        // Compiles the capability record of every static field with the schema.
        staticFields.values.forEach { it?.effective }
    }

    private fun requireNativeKeyCount(path: QueryPathTemplate, keyCount: Int) {
        require(path.keyCount == keyCount) { "Native path must retain each logical map key." }
    }

    fun supports(capability: QueryCapability): Boolean = capability in capabilities

    /** The descriptor for [key], described once: a few keys per schema (one per entry budget and zone), bounded. */
    internal fun describedOnce(key: DescriptorKey, describe: () -> QueryModelDescriptor): QueryModelDescriptor =
        descriptors[key] ?: describe().also { if (descriptors.size < MAX_CACHED_DESCRIPTORS) descriptors[key] = it }

    /**
     * The content hash of what this schema states: its model, capabilities, storage support and every logical value
     * with its native bindings and sensitivity. It is budget-free; the capability descriptor of an entry
     * ([describe]) carries its own content hash, the `ETag` of the descriptor route.
     */
    val version: String by lazy { queryModelSchemaVersion(this) }

    /** Whether some field has an alias a query may use instead of its canonical path. */
    val hasAliases: Boolean
        get() = definition.aliases.isNotEmpty()

    @InternalWowApi
    fun field(field: QueryField<*>): QueryFieldSchema? =
        if (staticFields.containsKey(field)) staticFields[field] else dynamicField(field)

    /**
     * A field outside the static paths (a map key such as `access.<name>`, or an unknown path), resolved once and
     * kept with its compiled capability record. Every query naming such a field looks it up, so a lookup takes no
     * lock. Keys come from callers, so only fields that resolve are kept, and the cache starts over once it holds
     * [MAX_CACHED_DYNAMIC_FIELDS]: unknown paths cannot fill it, and no run of distinct keys can pin it.
     */
    private fun dynamicField(field: QueryField<*>): QueryFieldSchema? {
        dynamicFields[field]?.let { return it }
        val resolved = resolveField(field) ?: return null
        if (dynamicFields.size >= MAX_CACHED_DYNAMIC_FIELDS) dynamicFields.clear()
        return dynamicFields.putIfAbsent(field, resolved) ?: resolved
    }

    private fun resolveField(field: QueryField<*>): QueryFieldSchema? = resolveField(
        field,
        root.lookup(field.toPathTemplate())
    )

    private fun resolveField(field: QueryField<*>, matches: List<QueryValueMatch>): QueryFieldSchema? {
        // The stored bodies of an event past revision 1 that declares the path are not those a reader sees.
        val stored = eventBodies?.upgraded(field) != true
        if (matches.size == 1) return resolveSingleField(field, matches.single(), stored)
        val value = mergeQueryValues(matches) ?: return null
        val locations = matches.map { match ->
            if (!match.complete) return@map null
            bindingIndex.locate(match.path)
        }
        val fields = locations.map { located ->
            located?.let { (native, keys) ->
                native.bindings.mapValues { (_, binding) ->
                    QueryFieldBinding(
                        binding.physicalPath.field(keys),
                        binding.storageTypes,
                        binding.physicalScope,
                        binding.indexed,
                    )
                }
            }.orEmpty()
        }
        val common = fields.firstOrNull().orEmpty().takeIf { stored }.orEmpty().mapNotNull { (capability, first) ->
            val alternatives = fields.map { it[capability] ?: return@mapNotNull null }
            if (alternatives.any { it.physicalField != first.physicalField || it.physicalScope != first.physicalScope }) {
                return@mapNotNull null
            }
            val types = if (alternatives.any { it.storageTypes == null }) {
                null
            } else {
                alternatives.flatMapTo(linkedSetOf()) { checkNotNull(it.storageTypes) }
            }
            val indexed = alternatives.map { it.indexed }.distinct().singleOrNull()
            capability to QueryFieldBinding(first.physicalField, types, first.physicalScope, indexed)
        }.toMap()
        val scopes = matches.map { it.elementAncestors.map { ancestor -> ancestor.field(emptyList()) } }.distinct()
        val natives = locations.mapNotNull { it?.first }
        return QueryFieldSchema(
            schema = this,
            logicalField = field,
            value = value,
            elementAncestors = scopes.singleOrNull(),
            bindings = common,
            projectionField = locations.map { it?.let { (native, keys) -> native.projectionPath?.field(keys) } }
                .distinct().singleOrNull(),
            responseField = locations.map { it?.let { (native, keys) -> native.responsePath?.field(keys) } }
                .distinct().singleOrNull(),
            rounding = if (stored) mergeRounding(natives) else emptyMap(),
            floating = natives.any { it.floating },
            skipsOverlong = stored && natives.any { it.skipsOverlong },
        )
    }

    private fun resolveSingleField(field: QueryField<*>, match: QueryValueMatch, stored: Boolean): QueryFieldSchema? {
        if (!match.complete) return null
        val location = bindingIndex.locate(match.path)
        val native = location?.first
        val keys = location?.second.orEmpty()
        val shared = HashMap<QueryFieldBindingTemplate, QueryFieldBinding>()
        val bindings = native?.bindings?.takeIf { stored }?.mapValues { (_, template) ->
            shared.getOrPut(template) {
                QueryFieldBinding(
                    template.physicalPath.field(keys),
                    template.storageTypes,
                    template.physicalScope,
                    template.indexed,
                )
            }
        }.orEmpty()
        return QueryFieldSchema(
            this,
            field,
            match.value,
            match.elementAncestors.map { it.field(emptyList()) },
            bindings,
            native?.projectionPath?.field(keys),
            native?.responsePath?.field(keys),
            if (stored) native?.rounding.orEmpty() else emptyMap(),
            native?.floating == true,
            stored && native?.skipsOverlong == true,
        )
    }
}

private fun mergeRounding(natives: List<QueryValueBindings>): Map<AggregationFunction, NumericArithmetic> =
    buildMap {
        natives.forEach { native ->
            native.rounding.forEach { (fn, arithmetic) ->
                merge(fn, arithmetic, ::coarserArithmetic)
            }
        }
    }

/**
 * One resolved field of a [QueryModelSchema] with its capability facts. Facts that depend only on the field and its
 * schema are computed once per instance; static fields are resolved once per schema.
 */
@InternalWowApi
class QueryFieldSchema internal constructor(
    private val schema: QueryModelSchema,
    val logicalField: QueryField<*>,
    val value: QueryValueSchema,
    elementAncestors: List<QueryField<*>>?,
    bindings: Map<QueryCapability, QueryFieldBinding>,
    val projectionField: QueryField<*>?,
    val responseField: QueryField<*>?,
    rounding: Map<AggregationFunction, NumericArithmetic> = emptyMap(),
    val floating: Boolean = false,
    val skipsOverlong: Boolean = false,
) {
    val elementAncestors: List<QueryField<*>>? = elementAncestors?.let { java.util.List.copyOf(it) }
    val bindings: Map<QueryCapability, QueryFieldBinding> = Collections.unmodifiableMap(LinkedHashMap(bindings))
    val rounding: Map<AggregationFunction, NumericArithmetic> = Collections.unmodifiableMap(LinkedHashMap(rounding))
    val capabilities: Set<QueryCapability>
        get() = bindings.keys

    fun binding(capability: QueryCapability): QueryFieldBinding? = bindings[capability]

    /**
     * The strongest sensitivity level protecting any source of this field (its logical path, or any physical,
     * projection or response location it shares with a protected value), or `null` when none does. Protected fields
     * cannot be aggregated or cursor-sorted; the schema's [QuerySensitivityPolicy] decides whether they compare.
     */
    val protection: SensitivityLevel? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        fieldProtection(schema, logicalField, this)
    }

    /**
     * Whether an index backs this field's sort ([QueryFieldBinding.indexed] of its `SORT` binding): `null` when the
     * storage does not say or the field does not sort.
     */
    fun sortIndexed(): Boolean? = binding(QueryCapability.SORT)?.indexed

    /** Whether a sensitivity level protects any source of this field. */
    val protected: Boolean
        get() = protection != null

    /**
     * Whether every leaf under this field is protected, leaving no unprotected field inside it. A mixed container
     * (such as `events`, which carries public metadata beside sensitive event bodies) is [protected] without being
     * purely protected, so aggregations may still expand it.
     */
    val purelyProtected: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        isPurelyProtected(schema, logicalField, this)
    }

    /** Whether filters and paged sorts may compare this field's raw value. */
    val comparable: Boolean
        get() = schema.definition.sensitivity.comparable(protection)

    /** Whether aggregation filters (root, element, or metric) may compare this field's raw value. */
    internal val aggregationFilterable: Boolean
        get() = schema.definition.sensitivity.aggregationFilterable(protection)

    /**
     * The field's effective capabilities, the one record admission and entry gates read. A static field's record is
     * compiled with its schema; a dynamic key's when admission first resolves it.
     */
    val effective: QueryFieldCapabilities by lazy(LazyThreadSafetyMode.PUBLICATION) { capabilitiesFor(value) }

    /** The record of this field's capabilities as if it held [value]. */
    internal fun capabilitiesFor(value: QueryValueSchema): QueryFieldCapabilities = QueryFieldCapabilities(
        value = value,
        granted = capabilities,
        comparable = comparable,
        protected = protected,
        scopeGranted = elementAncestors.orEmpty().all { ancestor ->
            schema.field(ancestor)?.capabilities?.contains(QueryCapability.ELEMENT_SCOPE) == true
        },
        topLevel = elementAncestors?.isEmpty() == true,
        storage = schema.storage,
    )
}

/** The capabilities a `SEARCH` of a field asks one of. */
private val FULL_TEXT = listOf(QueryCapability.FULL_TEXT_TERMS, QueryCapability.FULL_TEXT_PHRASE)

/** Whether this value, or one it holds or one of its alternatives, removes a name its schema marks write-only. */
private fun QueryValueSchema.removesAny(): Boolean = removedNames.isNotEmpty() ||
    properties.values.any { it.removesAny() } || items?.removesAny() == true ||
    additionalProperties?.removesAny() == true || alternatives.any { it.removesAny() }

internal fun mergeQueryValues(matches: List<QueryValueMatch>): QueryValueSchema? {
    if (matches.none { it.complete }) return null
    val values = matches.map { it.value }.distinct()
    if (values.size == 1) return values.single()
    val complete = matches.filter { it.complete }.map { it.value }
    return QueryValueSchema(
        kind = QueryValueKind.UNION,
        title = complete.sharedText { it.title },
        description = complete.sharedText { it.description },
        alternatives = values,
    )
}

private fun List<QueryValueSchema>.sharedText(selector: (QueryValueSchema) -> String?): String? =
    mapNotNull { selector(it)?.takeIf(String::isNotBlank) }.distinct().singleOrNull()

/** The metric types whose results a backend may estimate. */
private val APPROXIMABLE_METRICS: Set<String> = setOf("DISTINCT_COUNT", "PERCENTILE")
private const val MAX_CACHED_DYNAMIC_FIELDS = 1024
private const val MAX_CACHED_DESCRIPTORS = 16
